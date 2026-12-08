package io.github.tohappybirth.pixivweb;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 通过 CDP 驱动独立的 headless-shell 容器 (pixiv-browser), 在服务端打开 pixiv 官网:
 * 截图给前端展示, 前端的鼠标/键盘操作转发回页面, 登录后读取 PHPSESSID。
 *
 * 浏览器不再是 JVM 内的库, 而是一个旁车容器:
 *   - 好处: 应用镜像回到 ~290MB, 浏览器可单独重启/限内存, 升级浏览器不用重建应用镜像
 *   - 代理: 通过 Target.createBrowserContext{proxyServer} 按会话设置, 改代理无需重启浏览器
 *
 * 只用到 CDP 的少量命令, 因此不引第三方依赖, 直接用 JDK17 自带的 java.net.http.WebSocket。
 */
public class PixivLoginBrowser {

	private static final String LOGIN_URL = "https://www.pixiv.net/";
	// 桌面宽度: pixiv 的官网登录卡片只在桌面布局下完整显示
	private static final int VIEW_WIDTH = 1000;
	private static final int VIEW_HEIGHT = 780;
	private static final long IDLE_TIMEOUT_MS = 5 * 60 * 1000L;
	private static final int JPEG_QUALITY = 70;
	private static final String UA =
			"Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
			+ "(KHTML, like Gecko) Chrome/119.0.0.0 Safari/537.36";

	private final String endpoint;
	private final Object lock = new Object();
	private final Object sendLock = new Object();
	private final AtomicLong seq = new AtomicLong();
	private final Map<Long, CompletableFuture<JSONObject>> pending = new ConcurrentHashMap<>();
	private final StringBuilder rx = new StringBuilder();

	private WebSocket ws;
	private String browserContextId;
	private String sessionId;
	private String targetId;
	private String initialCookie;
	private volatile String currentUrl;
	private volatile long lastActiveAt;
	private int lastMouseX = VIEW_WIDTH / 2;
	private int lastMouseY = VIEW_HEIGHT / 2;

	public PixivLoginBrowser() {
		String env = System.getenv("LOGIN_BROWSER_URL");
		this.endpoint = (env == null || env.trim().isEmpty()) ? "http://127.0.0.1:9222" : env.trim();
		ScheduledExecutorService idle = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "login-browser-idle");
			t.setDaemon(true);
			return t;
		});
		idle.scheduleWithFixedDelay(this::closeIfIdle, 30, 30, TimeUnit.SECONDS);
		Runtime.getRuntime().addShutdownHook(new Thread(this::close, "login-browser-shutdown"));
	}

	// ================= 生命周期 =================

	/** 新建一个带代理的浏览器上下文并打开 pixiv 官网。 */
	public void start(String proxyHost, String proxyPort) throws Exception {
		synchronized (lock) {
			if (runningLocked()) {
				lastActiveAt = System.currentTimeMillis();
				return;
			}
			closeLocked();
			try {
				long t0 = System.currentTimeMillis();
				String wsUrl = resolveWebSocketUrl();
				ws = HttpClient.newHttpClient().newWebSocketBuilder()
						.connectTimeout(java.time.Duration.ofSeconds(10))
						.buildAsync(URI.create(wsUrl), new Listener())
						.get(15, TimeUnit.SECONDS);

				// 浏览器是常驻的: 应用异常退出后可能残留上次的上下文, 这里先统一清掉
				disposeStaleContexts();

				JSONObject ctxParams = new JSONObject();
				String proxy = buildProxy(proxyHost, proxyPort);
				if (proxy != null) ctxParams.put("proxyServer", proxy);
				JSONObject ctx = call("Target.createBrowserContext", ctxParams, null, 15000);
				browserContextId = ctx.getString("browserContextId");

				JSONObject target = call("Target.createTarget", new JSONObject()
						.fluentPut("url", "about:blank")
						.fluentPut("browserContextId", browserContextId)
						.fluentPut("width", VIEW_WIDTH)
						.fluentPut("height", VIEW_HEIGHT), null, 15000);
				targetId = target.getString("targetId");

				JSONObject attached = call("Target.attachToTarget", new JSONObject()
						.fluentPut("targetId", targetId)
						.fluentPut("flatten", true), null, 15000);
				sessionId = attached.getString("sessionId");

				call("Page.enable", new JSONObject(), sessionId, 10000);
				call("Network.enable", new JSONObject(), sessionId, 10000);
				call("Emulation.setDeviceMetricsOverride", new JSONObject()
						.fluentPut("width", VIEW_WIDTH)
						.fluentPut("height", VIEW_HEIGHT)
						.fluentPut("deviceScaleFactor", 1)
						.fluentPut("mobile", false), sessionId, 10000);
				call("Emulation.setUserAgentOverride", new JSONObject()
						.fluentPut("userAgent", UA)
						.fluentPut("acceptLanguage", "zh-CN"), sessionId, 10000);

				JSONObject nav = call("Page.navigate", new JSONObject().fluentPut("url", LOGIN_URL), sessionId, 45000);
				if (nav.containsKey("errorText")) {
					throw new Exception("打开 pixiv 失败: " + nav.getString("errorText"));
				}
				currentUrl = LOGIN_URL;
				waitPageReady(20000);
				initialCookie = readCookieLocked();
				lastActiveAt = System.currentTimeMillis();
				System.out.println("[PixivCrawler-Web] 登录浏览器已启动: " + LOGIN_URL
						+ " (耗时 " + (System.currentTimeMillis() - t0) + "ms, 代理 " + (proxy == null ? "无" : proxy) + ")");
			} catch (Exception e) {
				closeLocked();
				throw e;
			}
		}
	}

	/** 当前页面截图 (JPEG)。 */
	public byte[] screenshot() {
		synchronized (lock) {
			requireRunning();
			JSONObject r = call("Page.captureScreenshot", new JSONObject()
					.fluentPut("format", "jpeg")
					.fluentPut("quality", JPEG_QUALITY)
					.fluentPut("fromSurface", true), sessionId, 15000);
			lastActiveAt = System.currentTimeMillis();
			return Base64.getDecoder().decode(r.getString("data"));
		}
	}

	/** 转发前端的鼠标/键盘操作。 */
	public void input(JSONObject in) {
		synchronized (lock) {
			requireRunning();
			lastActiveAt = System.currentTimeMillis();
			String type = in.getString("type");
			if ("click".equals(type)) {
				int x = (int) Math.round(in.getDoubleValue("x"));
				int y = (int) Math.round(in.getDoubleValue("y"));
				lastMouseX = x;
				lastMouseY = y;
				mouse("mouseMoved", x, y);
				mouse("mousePressed", x, y);
				mouse("mouseReleased", x, y);
			} else if ("wheel".equals(type)) {
				int dx = (int) Math.round(in.getDoubleValue("dx"));
				int dy = (int) Math.round(in.getDoubleValue("dy"));
				JSONObject p = new JSONObject()
						.fluentPut("type", "mouseWheel")
						.fluentPut("x", lastMouseX)
						.fluentPut("y", lastMouseY)
						.fluentPut("deltaX", dx)
						.fluentPut("deltaY", dy);
				call("Input.dispatchMouseEvent", p, sessionId, 8000);
			} else if ("key".equals(type)) {
				String key = in.getString("key");
				if (key == null || key.isEmpty()) return;
				pressKey(key);
			} else if ("text".equals(type)) {
				String text = in.getString("text");
				if (text == null || text.isEmpty()) return;
				call("Input.insertText", new JSONObject().fluentPut("text", text), sessionId, 8000);
			}
		}
	}

	/** 从页面 cookie 里取 PHPSESSID, 没登录时返回 null。 */
	public String phpsessid() {
		synchronized (lock) {
			return runningLocked() ? readCookieLocked() : null;
		}
	}

	/** 该 cookie 是否就是刚打开页面时的匿名 cookie (可能尚未登录)。 */
	public boolean isInitialCookie(String cookie) {
		synchronized (lock) {
			return initialCookie != null && initialCookie.equals(cookie);
		}
	}

	public String currentUrl() {
		synchronized (lock) {
			return runningLocked() ? currentUrl : null;
		}
	}

	public boolean isRunning() {
		synchronized (lock) {
			return runningLocked();
		}
	}

	/** 释放上下文 (浏览器进程保留, 由容器常驻)。 */
	public void close() {
		synchronized (lock) {
			closeLocked();
		}
	}

	private boolean runningLocked() {
		return ws != null && browserContextId != null && targetId != null;
	}

	private void closeLocked() {
		if (ws != null && browserContextId != null) {
			try {
				call("Target.disposeBrowserContext",
						new JSONObject().fluentPut("browserContextId", browserContextId), null, 5000);
			} catch (Exception ignore) {
				// 连接已断时关闭无可厚非
			}
		}
		try {
			if (ws != null) ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get(3, TimeUnit.SECONDS);
		} catch (Exception ignore) {
			// 忽略
		}
		try {
			if (ws != null) ws.abort();
		} catch (Exception ignore) {
			// 忽略
		}
		ws = null;
		sessionId = null;
		browserContextId = null;
		targetId = null;
		initialCookie = null;
		currentUrl = null;
		failAll(new RuntimeException("登录浏览器已关闭"));
	}

	private void closeIfIdle() {
		synchronized (lock) {
			if (!runningLocked()) return;
			if (System.currentTimeMillis() - lastActiveAt < IDLE_TIMEOUT_MS) return;
			System.out.println("[PixivCrawler-Web] 登录浏览器空闲超时, 已释放");
			closeLocked();
		}
	}

	// ================= 页面操作 =================

	private void mouse(String type, int x, int y) {
		JSONObject p = new JSONObject()
				.fluentPut("type", type)
				.fluentPut("x", x)
				.fluentPut("y", y)
				.fluentPut("button", "left")
				.fluentPut("clickCount", 1);
		call("Input.dispatchMouseEvent", p, sessionId, 8000);
	}

	private void pressKey(String key) {
		int vk;
		String code;
		String text = null;
		switch (key) {
			case "Enter": vk = 13; code = "Enter"; text = "\r"; break;
			case "Backspace": vk = 8; code = "Backspace"; break;
			case "Tab": vk = 9; code = "Tab"; break;
			case "Delete": vk = 46; code = "Delete"; break;
			case "Escape": vk = 27; code = "Escape"; break;
			default: vk = 0; code = key; break;
		}
		JSONObject down = new JSONObject()
				.fluentPut("type", text != null ? "keyDown" : "rawKeyDown")
				.fluentPut("key", key)
				.fluentPut("code", code)
				.fluentPut("windowsVirtualKeyCode", vk)
				.fluentPut("nativeVirtualKeyCode", vk);
		if (text != null) down.put("text", text);
		call("Input.dispatchKeyEvent", down, sessionId, 8000);
		call("Input.dispatchKeyEvent", new JSONObject()
				.fluentPut("type", "keyUp")
				.fluentPut("key", key)
				.fluentPut("code", code)
				.fluentPut("windowsVirtualKeyCode", vk)
				.fluentPut("nativeVirtualKeyCode", vk), sessionId, 8000);
	}

	/** 释放上次应用进程遗留的浏览器上下文 (浏览器常驻, 上下文不会随 JVM 退出)。 */
	private void disposeStaleContexts() {
		try {
			JSONObject list = call("Target.getBrowserContexts", new JSONObject(), null, 5000);
			JSONArray ids = list.getJSONArray("browserContextIds");
			if (ids == null) return;
			for (int i = 0; i < ids.size(); i++) {
				String id = ids.getString(i);
				try {
					call("Target.disposeBrowserContext",
							new JSONObject().fluentPut("browserContextId", id), null, 5000);
				} catch (Exception ignore) {
					// 单个上下文清理失败不影响本次登录
				}
			}
		} catch (Exception ignore) {
			// 老版本 CDP 没有该命令时忽略
		}
	}

	private String readCookieLocked() {
		try {
			JSONObject r = call("Network.getCookies", new JSONObject().fluentPut("urls",
					Arrays.asList("https://www.pixiv.net/", "https://accounts.pixiv.net/")), sessionId, 8000);
			JSONArray cookies = r.getJSONArray("cookies");
			if (cookies == null) return null;
			String fallback = null;
			for (int i = 0; i < cookies.size(); i++) {
				JSONObject c = cookies.getJSONObject(i);
				if (!"PHPSESSID".equals(c.getString("name"))) continue;
				String value = c.getString("value");
				if (value == null || value.isEmpty()) continue;
				String domain = c.getString("domain");
				if (domain != null && domain.contains("pixiv.net")) return value;
				fallback = value;
			}
			return fallback;
		} catch (Exception e) {
			return null;
		}
	}

	private void waitPageReady(long timeoutMs) {
		long deadline = System.currentTimeMillis() + timeoutMs;
		while (System.currentTimeMillis() < deadline) {
			try {
				JSONObject r = call("Runtime.evaluate", new JSONObject()
						.fluentPut("expression", "document.readyState")
						.fluentPut("returnByValue", true), sessionId, 5000);
				JSONObject result = r.getJSONObject("result");
				String state = result == null ? null : result.getString("value");
				if ("interactive".equals(state) || "complete".equals(state)) return;
			} catch (Exception ignore) {
				// 重定向过程中 frame 可能短暂不可用, 继续等
			}
			try {
				Thread.sleep(300);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return;
			}
		}
	}

	private void requireRunning() {
		if (!runningLocked()) throw new IllegalStateException("登录浏览器未启动");
	}

	// ================= CDP 传输 =================

	/** 取浏览器端点: /json/version 里的 ws 地址是容器内的 127.0.0.1, 需要换成实际 IP。 */
	private String resolveWebSocketUrl() throws Exception {
		URI base = URI.create(endpoint);
		String host = base.getHost();
		int port = base.getPort() > 0 ? base.getPort() : 9222;
		String ip;
		try {
			ip = InetAddress.getByName(host).getHostAddress();
		} catch (Exception e) {
			throw new Exception("无法解析登录浏览器地址 " + host + ": " + e.getMessage());
		}

		HttpURLConnection conn = null;
		try {
			URL url = new URL("http://" + ip + ":" + port + "/json/version");
			conn = (HttpURLConnection) url.openConnection();
			conn.setConnectTimeout(4000);
			conn.setReadTimeout(5000);
			StringBuilder body = new StringBuilder();
			try (InputStream in = conn.getInputStream()) {
				byte[] buf = new byte[4096];
				int n;
				while ((n = in.read(buf)) > 0) body.append(new String(buf, 0, n, StandardCharsets.UTF_8));
			}
			JSONObject v = JSON.parseObject(body.toString());
			String advertised = v == null ? null : v.getString("webSocketDebuggerUrl");
			if (advertised == null) throw new Exception("/json/version 缺少 webSocketDebuggerUrl");
			URI ws = URI.create(advertised);
			return new URI("ws", null, ip, port, ws.getPath(), null, null).toString();
		} catch (Exception e) {
			throw new Exception("登录浏览器服务不可用 (" + endpoint + "): " + brief(e)
					+ "。请确认 pixiv-browser 容器已启动");
		} finally {
			if (conn != null) conn.disconnect();
		}
	}

	private JSONObject call(String method, JSONObject params, String sid, long timeoutMs) {
		if (ws == null) throw new IllegalStateException("登录浏览器未连接");
		long id = seq.incrementAndGet();
		JSONObject msg = new JSONObject();
		msg.put("id", id);
		msg.put("method", method);
		msg.put("params", params == null ? new JSONObject() : params);
		if (sid != null) msg.put("sessionId", sid);

		CompletableFuture<JSONObject> future = new CompletableFuture<>();
		pending.put(id, future);
		try {
			synchronized (sendLock) {
				ws.sendText(msg.toJSONString(), true).get(10, TimeUnit.SECONDS);
			}
			JSONObject resp = future.get(timeoutMs, TimeUnit.MILLISECONDS);
			if (resp.containsKey("error")) {
				JSONObject err = resp.getJSONObject("error");
				throw new RuntimeException(method + " 失败: " + (err == null ? resp : err.getString("message")));
			}
			JSONObject result = resp.getJSONObject("result");
			return result == null ? new JSONObject() : result;
		} catch (TimeoutException e) {
			throw new RuntimeException(method + " 超时");
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new RuntimeException(method + " 被中断");
		} catch (Exception e) {
			throw e instanceof RuntimeException ? (RuntimeException) e : new RuntimeException(e);
		} finally {
			pending.remove(id);
		}
	}

	private void handleMessage(String text) {
		JSONObject msg;
		try {
			msg = JSON.parseObject(text);
		} catch (Exception e) {
			return;
		}
		if (msg == null) return;
		Long id = msg.getLong("id");
		if (id != null) {
			CompletableFuture<JSONObject> f = pending.remove(id);
			if (f != null) f.complete(msg);
			return;
		}
		String method = msg.getString("method");
		if ("Page.frameNavigated".equals(method)) {
			JSONObject params = msg.getJSONObject("params");
			JSONObject frame = params == null ? null : params.getJSONObject("frame");
			if (frame != null && frame.getString("parentId") == null) {
				currentUrl = frame.getString("url");
			}
		}
	}

	private void failAll(Throwable t) {
		for (Long id : pending.keySet().toArray(new Long[0])) {
			CompletableFuture<JSONObject> f = pending.remove(id);
			if (f != null) f.completeExceptionally(t);
		}
	}

	private class Listener implements WebSocket.Listener {
		@Override
		public void onOpen(WebSocket webSocket) {
			webSocket.request(1);
		}

		@Override
		public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
			rx.append(data);
			if (last) {
				String text = rx.toString();
				rx.setLength(0);
				handleMessage(text);
			}
			webSocket.request(1);
			return null;
		}

		@Override
		public void onError(WebSocket webSocket, Throwable error) {
			failAll(error);
		}

		@Override
		public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
			failAll(new RuntimeException("登录浏览器连接已关闭 (" + statusCode + ")"));
			return null;
		}
	}

	// ================= 工具 =================

	private static String buildProxy(String proxyHost, String proxyPort) {
		String host = PixivAccountClient.normalizeProxyHost(proxyHost);
		int port = parsePort(proxyPort);
		if (host == null || host.trim().isEmpty() || port <= 0) return null;
		return "http://" + host.trim() + ":" + port;
	}

	private static int parsePort(String port) {
		try {
			return Integer.parseInt(port == null ? "" : port.trim());
		} catch (Exception e) {
			return 0;
		}
	}

	private static String brief(Throwable e) {
		String msg = e.getMessage();
		if (msg == null || msg.trim().isEmpty()) msg = e.getClass().getSimpleName();
		msg = msg.trim();
		return msg.length() > 200 ? msg.substring(0, 200) + "…" : msg;
	}
}
