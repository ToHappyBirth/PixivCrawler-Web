package io.github.tohappybirth.pixivweb;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * 所有 REST + SSE + 静态文件路由的 handler。
 * 单 handler 里自己做 URI 分发, 保持一个文件即可, 避免为 10 条路由拆 10 个类。
 */
public class WebApiHandler implements HttpHandler {

	private final AppConfig config;
	private final String jarpath;
	private final CrawlManager crawlService;
	private final CrawlScheduler scheduleService;
	private final String publicDir;  // 前端静态资源目录 (public/) 绝对路径
	private final String saveDir;   // 图片最终落盘目录的绝对路径, 用于 /api/images 路径校验 + 流式返回
	private final ThumbnailCache thumbnails;
	private volatile String cachedPhpsessid;
	private volatile PixivAccountClient.UserProfile cachedProfile;
	// 内嵌无头浏览器登录 (弹窗里操作 pixiv 官网)
	private final PixivLoginBrowser loginBrowser = new PixivLoginBrowser();
	// 浏览器里一出现 PHPSESSID 就异步校验一次; 单线程串行, 避免并发打爆外网请求
	private final java.util.concurrent.ExecutorService loginVerifyPool =
			java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
				Thread t = new Thread(r, "login-verify");
				t.setDaemon(true);
				return t;
			});
	private final Object loginVerifyLock = new Object();
	private volatile String verifyingCookie;      // 正在校验的 cookie
	private volatile String verifiedCookie;       // 校验通过的 cookie
	private volatile JSONObject verifiedProfile;  // 校验通过后的资料
	private volatile String verifyError;          // 最近一次校验失败原因
	// 同一个 cookie 校验失败后冷却 15s 再试, 避免轮询时反复请求 pixiv
	private final java.util.Map<String, Long> verifyFailedAt = new HashMap<>();
	private static final long VERIFY_RETRY_MS = 30_000;
	private final Object loginPersistLock = new Object();
	// /api/images 快照缓存, 避免每次翻页都全盘扫描 + 排序
	private volatile java.util.List<ImageEntry> imageSnapshot;
	private volatile long imageSnapshotAt;
	private static final long IMAGE_SNAPSHOT_TTL_MS = 3_000;
	// 每个目录一份清单, 目录 mtime 未变化时直接复用, 不再逐文件 stat
	private final java.util.concurrent.ConcurrentHashMap<String, DirSnapshot> dirSnapshotCache =
			new java.util.concurrent.ConcurrentHashMap<>();
	// 目录清单缓存条目上限: 正常只有根目录 + 各 mode 子目录, 这里兜底防止异常路径下无限增长
	private static final int MAX_DIR_SNAPSHOTS = 64;
	// 图片/缩略图响应的并发上限: socket 写没有超时, 慢客户端会一直占着请求线程,
	// 限流后宁可让个别图片 503, 也不要把 64 个线程全卡死在写上
	private final java.util.concurrent.Semaphore fileSlots = new java.util.concurrent.Semaphore(16);
	// 登录/自检是同步阻塞的外网调用 (单次最长 15s), 不限并发时少量请求就能占满 HTTP 线程池,
	// 超限直接 503, 保证其余接口仍能被处理
	private final java.util.concurrent.Semaphore networkSlots = new java.util.concurrent.Semaphore(2);
	// JDK HttpServer 没有 socket 写超时: 客户端不读数据时 write 会一直阻塞, 永久占住请求线程和 fileSlots。
	// 用单线程看门狗在超过预期传输时间后强制关闭 exchange, 让阻塞的写操作抛异常退出。
	private final java.util.concurrent.ScheduledThreadPoolExecutor writeWatchdog =
			new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
				Thread t = new Thread(r, "img-write-watchdog");
				t.setDaemon(true);
				return t;
			});
	// 正常传输的基础时限 + 按 128KB/s 估算的传输时间; 低于该速率视为客户端已停止读取。
	// 再加一个绝对上限, 避免超大文件/极慢客户端长期占住名额
	private static final long WRITE_BASE_TIMEOUT_MS = 15_000;
	private static final long MIN_WRITE_BYTES_PER_SEC = 128 * 1024;
	private static final long WRITE_MAX_TIMEOUT_MS = 180_000;

	public WebApiHandler(AppConfig config, String jarpath, CrawlManager crawlService,
			CrawlScheduler scheduleService) {
		this.config = config;
		this.jarpath = jarpath;
		this.crawlService = crawlService;
		this.scheduleService = scheduleService;
		this.publicDir = jarpath.endsWith("/") ? jarpath + "public" : jarpath + "/public";
		// storage.savePath 默认占位 %HERE%, 解析成绝对路径
		String rawSave = config.getString("storage.savePath");
		this.saveDir = rawSave.replace("%HERE%", jarpath.endsWith("/") ? jarpath.substring(0, jarpath.length() - 1) : jarpath);
		this.thumbnails = new ThumbnailCache(saveDir, 480);
		// 取消的看门狗任务要立即从队列移除, 否则大量图片请求会堆积已取消的定时任务
		this.writeWatchdog.setRemoveOnCancelPolicy(true);
		// 启动时清理上次被强制终止留下的 .part 半成品, 避免它们占用磁盘或被当成正常文件
		cleanupLeftoverParts();
		// 容器重启后从 config.yml 恢复上次的 cookie, 避免每次都要重新登录
		String saved = config.getString("pixiv.phpsessid");
		if (saved != null && !saved.isBlank() && !saved.contains("YOUR-PHPSESSID-HERE")) {
			this.cachedPhpsessid = saved.trim();
			// 连同昵称/头像一起恢复, 否则重启后 /api/me 显示未登录但实际能爬
			String savedName = config.getString("pixiv.profile.name");
			if (!savedName.isBlank()) {
				PixivAccountClient.UserProfile p = new PixivAccountClient.UserProfile();
				p.name = savedName;
				p.userId = config.getString("pixiv.profile.userId");
				p.account = config.getString("pixiv.profile.account");
				p.avatarUrl = config.getString("pixiv.profile.avatarUrl");
				this.cachedProfile = p;
			}
		}
	}

	/**
	 * 清理上次进程被强制终止时遗留的 .part 半成品。
	 * 只在构造阶段 (尚未启动任何爬取) 执行, 因此不会误删正在下载的文件。
	 */
	private void cleanupLeftoverParts() {
		Path root = Paths.get(saveDir);
		if (!Files.isDirectory(root)) return;
		int removed = 0;
		try (Stream<Path> walk = Files.walk(root)) {
			Iterator<Path> it = walk.iterator();
			while (it.hasNext()) {
				Path p = it.next();
				if (!Files.isRegularFile(p) || !p.getFileName().toString().endsWith(".part")) continue;
				try {
					Files.deleteIfExists(p);
					removed++;
				} catch (IOException ignore) {
					// 个别文件删不掉不影响启动
				}
			}
		} catch (Exception e) {
			// Files.walk 遇到无权限目录会抛 UncheckedIOException, 不能让它影响启动
			System.err.println("[PixivCrawler-Web] 扫描残留 .part 文件失败: " + e.getMessage());
		}
		if (removed > 0) {
			System.out.println("[PixivCrawler-Web] 已清理残留 .part 文件 " + removed + " 个");
		}
	}

	@Override
	public void handle(HttpExchange ex) throws IOException {
		URI uri = ex.getRequestURI();
		String path = uri.getPath();
		String method = ex.getRequestMethod().toUpperCase();

		// --- 静态文件 ---
		if (path.equals("/") || path.isEmpty()) {
			sendStatic(ex, "index.html");
			return;
		}
		if (path.startsWith("/static/")) {
			String file = path.substring("/static/".length());
			sendStatic(ex, file);
			return;
		}

		// --- 健康检查, 免鉴权 ---
		if ("GET".equals(method) && path.equals("/api/health")) {
			handleHealth(ex);
			return;
		}

		// --- 路由分发 ---
		try {
			switch (method + " " + path) {
				case "GET /api/config":
					handleGetConfig(ex); break;
				case "POST /api/config":
					handleSetConfig(ex); break;
				case "POST /api/login":
					handleLogin(ex); break;
				case "POST /api/login/browser/start":
					handleLoginBrowserStart(ex); break;
				case "GET /api/login/browser/shot":
					handleLoginBrowserShot(ex); break;
				case "POST /api/login/browser/input":
					handleLoginBrowserInput(ex); break;
				case "GET /api/login/browser/status":
					handleLoginBrowserStatus(ex); break;
				case "POST /api/login/browser/close":
					handleLoginBrowserClose(ex); break;
				case "GET /api/me":
					handleMe(ex); break;
				case "GET /api/avatar":
					handleAvatar(ex); break;
				case "GET /api/diagnose":
					handleDiagnose(ex); break;
				case "GET /api/startpages":
					handleGetStartPages(ex); break;
				case "POST /api/startpages":
					handleEditStartPages(ex); break;
				case "POST /api/crawl/start":
					handleCrawlStart(ex); break;
				case "POST /api/crawl/stop":
					handleCrawlStop(ex); break;
				case "GET /api/crawl/status":
					handleCrawlStatus(ex); break;
				case "GET /api/schedule":
					handleGetSchedule(ex); break;
				case "POST /api/schedule":
					handleSetSchedule(ex); break;
				case "GET /api/images":
					handleImageList(ex); break;
				case "GET /api/events":
					handleEvents(ex); break;
				default:
					if ("GET".equals(method) && path.startsWith("/api/images/")) {
						handleImage(ex, path.substring("/api/images/".length()), false);
					} else if ("GET".equals(method) && path.startsWith("/api/thumb/")) {
						handleImage(ex, path.substring("/api/thumb/".length()), true);
					} else {
						writeJson(ex, 404, err("not_found", path));
					}
			}
		} catch (ApiException e) {
			writeJson(ex, e.code, err(e.code == 400 ? "bad_request" : "internal", e.getMessage()));
		} catch (Exception e) {
			e.printStackTrace();
			writeJson(ex, 500, err("internal", e.getMessage()));
		} finally {
			ex.close();
		}
	}

	// ================= 静态文件 =================

	private void sendStatic(HttpExchange ex, String rel) throws IOException {
		Path p = Paths.get(publicDir, rel).normalize();
		// 必须在 publicDir 里, 防 ../ 穿越
		if (!p.startsWith(Paths.get(publicDir).normalize())) {
			writeJson(ex, 403, err("forbidden", "path escape"));
			return;
		}
		if (!Files.isRegularFile(p)) {
			writeJson(ex, 404, err("not_found", rel));
			return;
		}
		String mime = guessMime(rel);
		byte[] body = Files.readAllBytes(p);
		ex.getResponseHeaders().set("Content-Type", mime);
		// 前端资源不缓存, 避免改完 CSS/JS 后浏览器仍用旧版本
		ex.getResponseHeaders().set("Cache-Control", "no-cache, no-store, must-revalidate");
		ex.sendResponseHeaders(200, body.length);
		try (OutputStream os = ex.getResponseBody()) {
			os.write(body);
		}
	}

	private static String guessMime(String name) {
		if (name.endsWith(".html")) return "text/html; charset=UTF-8";
		if (name.endsWith(".js"))   return "application/javascript; charset=UTF-8";
		if (name.endsWith(".css"))  return "text/css; charset=UTF-8";
		if (name.endsWith(".ico"))  return "image/x-icon";
		if (name.endsWith(".png"))  return "image/png";
		if (name.endsWith(".jpg") || name.endsWith(".jpeg")) return "image/jpeg";
		if (name.endsWith(".gif"))  return "image/gif";
		if (name.endsWith(".webp")) return "image/webp";
		if (name.endsWith(".avif")) return "image/avif";
		if (name.endsWith(".woff2")) return "font/woff2";
		if (name.endsWith(".woff"))  return "font/woff";
		if (name.endsWith(".ttf"))   return "font/ttf";
		if (name.endsWith(".otf"))   return "font/otf";
		if (name.endsWith(".mp4"))  return "video/mp4";
		if (name.endsWith(".webm")) return "video/webm";
		if (name.endsWith(".mov"))  return "video/quicktime";
		if (name.endsWith(".m4v"))  return "video/x-m4v";
		if (name.endsWith(".svg"))  return "image/svg+xml";
		return "application/octet-stream";
	}

	// ================= Handler 实现 =================

	private void handleHealth(HttpExchange ex) throws IOException {
		Runtime rt = Runtime.getRuntime();
		JSONObject body = new JSONObject();
		body.put("status", "ok");
		body.put("version", "1.0.0");
		body.put("crawlState", crawlService.getState().name());
		JSONObject mem = new JSONObject();
		mem.put("usedMB", (rt.totalMemory() - rt.freeMemory()) / 1024 / 1024);
		mem.put("maxMB", rt.maxMemory() / 1024 / 1024);
		body.put("memory", mem);
		writeJson(ex, 200, body);
	}

	private void handleGetConfig(HttpExchange ex) throws IOException {
		JSONObject body = new JSONObject();
		JSONObject proxy = new JSONObject();
		proxy.put("host", config.getString("proxy.host"));
		proxy.put("port", config.getString("proxy.port"));
		body.put("proxy", proxy);
		body.put("savePath", saveDir);
		// cookie 不回显到日志, 但需要在设置里显示/复制, 因此随配置返回 (本服务无鉴权, 仅限本机部署)
		body.put("cookiePresent", cachedPhpsessid != null && !cachedPhpsessid.isBlank());
		body.put("phpsessid", cachedPhpsessid == null ? "" : cachedPhpsessid);
		writeJson(ex, 200, body);
	}

	private void handleSetConfig(HttpExchange ex) throws IOException, ApiException {
		JSONObject in = readJsonBody(ex);
		if (in.containsKey("proxy")) {
			JSONObject proxy = in.getJSONObject("proxy");
			if (proxy.containsKey("host")) config.setValue("proxy.host", proxy.getString("host"));
			if (proxy.containsKey("port")) config.setValue("proxy.port", proxy.getString("port"));
		}
		config.Save();
		writeJson(ex, 200, ok("config saved"));
	}

	private void handleLogin(HttpExchange ex) throws IOException, ApiException {
		JSONObject in = readJsonBody(ex);
		String phpsessid = in.getString("phpsessid");
		if (phpsessid == null || phpsessid.isBlank()) {
			throw new ApiException(400, "phpsessid required");
		}
		// 校验要访问外网 (单次最长 15s), 并发超限直接 503, 避免把请求线程全部占住
		if (!networkSlots.tryAcquire()) {
			ex.getResponseHeaders().set("Retry-After", "2");
			writeJson(ex, 503, err("busy", "登录校验繁忙, 请稍后重试"));
			return;
		}
		try {
			String proxyHost = config.getString("proxy.host");
			String proxyPort = config.getString("proxy.port");
			PixivAccountClient s = new PixivAccountClient();
			PixivAccountClient.UserProfile p;
			try {
				p = s.verifyCookie(phpsessid, proxyHost, proxyPort);
			} catch (PixivAccountClient.AuthenticationException e) {
				// 把真实原因透传给前端 (含"代理 502 / 超时 / cookie 失效"等具体信息)
				throw new ApiException(400, e.getMessage());
			}
			persistLogin(phpsessid, p);
			writeJson(ex, 200, loggedInPayload(phpsessid, p));
		} finally {
			networkSlots.release();
		}
	}

	/** 登录成功后统一落库: 内存缓存 + config.yml (重启后自动恢复)。 */
	private void persistLogin(String phpsessid, PixivAccountClient.UserProfile p) {
		synchronized (loginPersistLock) {
			cachedPhpsessid = phpsessid;
			cachedProfile = p;
			config.setValue("pixiv.phpsessid", phpsessid);
			config.setValue("pixiv.profile.name", p.name);
			config.setValue("pixiv.profile.userId", p.userId);
			config.setValue("pixiv.profile.account", p.account);
			config.setValue("pixiv.profile.avatarUrl", p.avatarUrl);
			config.Save();
		}
	}

	private static JSONObject loggedInPayload(String phpsessid, PixivAccountClient.UserProfile p) {
		JSONObject out = new JSONObject();
		out.put("loggedIn", true);
		out.put("userId", p.userId);
		out.put("name", p.name);
		out.put("account", p.account);
		out.put("avatarUrl", p.avatarUrl);
		if (phpsessid != null) out.put("phpsessid", phpsessid);
		return out;
	}

	// ================= 内嵌浏览器登录 =================

	/** 启动无头浏览器并打开 pixiv 官网登录页 (启动失败会返回具体原因)。 */
	private void handleLoginBrowserStart(HttpExchange ex) throws IOException, ApiException {
		JSONObject in = readJsonBody(ex);
		String proxyHost = in.containsKey("proxyHost") ? in.getString("proxyHost") : config.getString("proxy.host");
		String proxyPort = in.containsKey("proxyPort") ? in.getString("proxyPort") : config.getString("proxy.port");
		try {
			loginBrowser.start(proxyHost, proxyPort);
		} catch (Exception e) {
			throw new ApiException(500, "启动登录浏览器失败: " + briefMessage(e));
		}
		writeJson(ex, 200, new JSONObject().fluentPut("ok", true).fluentPut("running", true));
	}

	/** 当前页面截图 (JPEG), 前端轮询刷新弹窗画面。 */
	private void handleLoginBrowserShot(HttpExchange ex) throws IOException {
		byte[] jpg;
		try {
			jpg = loginBrowser.screenshot();
		} catch (Exception e) {
			writeJson(ex, 503, err("browser_unavailable", briefMessage(e)));
			return;
		}
		ex.getResponseHeaders().set("Content-Type", "image/jpeg");
		ex.getResponseHeaders().set("Cache-Control", "no-store");
		ex.sendResponseHeaders(200, jpg.length);
		try (OutputStream os = ex.getResponseBody()) {
			os.write(jpg);
		}
	}

	/** 转发前端在截图上的点击/滚轮/键盘操作。 */
	private void handleLoginBrowserInput(HttpExchange ex) throws IOException, ApiException {
		JSONObject in = readJsonBody(ex);
		try {
			loginBrowser.input(in);
		} catch (Exception e) {
			throw new ApiException(409, briefMessage(e));
		}
		writeJson(ex, 200, ok("ok"));
	}

	/**
	 * 轮询登录状态。发现 PHPSESSID 后异步校验 (不阻塞轮询),
	 * 校验成功则自动落库并把 cookie 返回给前端填入设置。
	 */
	private void handleLoginBrowserStatus(HttpExchange ex) throws IOException {
		JSONObject out = new JSONObject();
		boolean running = loginBrowser.isRunning();
		out.put("running", running);
		out.put("loggedIn", false);

		if (running) out.put("url", loginBrowser.currentUrl());
		String cookie = running ? loginBrowser.phpsessid() : null;
		boolean hasCookie = cookie != null && !cookie.isEmpty();
		out.put("hasCookie", hasCookie);

		if (hasCookie) {
			maybeVerifyBrowserCookie(cookie);
			JSONObject profile;
			boolean verifying;
			String error;
			synchronized (loginVerifyLock) {
				boolean done = cookie.equals(verifiedCookie);
				profile = done ? verifiedProfile : null;
				verifying = cookie.equals(verifyingCookie);
				error = done ? null : verifyError;
			}
			if (profile != null) {
				out.put("loggedIn", true);
				out.put("phpsessid", cookie);
				out.putAll(profile);
			} else {
				out.put("verifying", verifying);
				// 刚打开页面时 pixiv 下发的匿名 cookie 校验失败属正常, 不当作错误展示
				if (error != null && !loginBrowser.isInitialCookie(cookie)) out.put("error", error);
			}
		}
		writeJson(ex, 200, out);
	}

	/** 关闭弹窗时释放浏览器内存; 已完成的登录信息保留。 */
	private void handleLoginBrowserClose(HttpExchange ex) throws IOException {
		loginBrowser.close();
		resetVerifyState();
		writeJson(ex, 200, ok("closed"));
	}

	private void resetVerifyState() {
		synchronized (loginVerifyLock) {
			verifyingCookie = null;
			verifiedCookie = null;
			verifiedProfile = null;
			verifyError = null;
			verifyFailedAt.clear();
		}
	}

	/** 同一个 cookie 只校验一次; 失败后冷却一段时间再试。 */
	private void maybeVerifyBrowserCookie(String cookie) {
		long now = System.currentTimeMillis();
		synchronized (loginVerifyLock) {
			if (cookie.equals(verifiedCookie) || cookie.equals(verifyingCookie)) return;
			Long failedAt = verifyFailedAt.get(cookie);
			if (failedAt != null && now - failedAt < VERIFY_RETRY_MS) return;
			verifyingCookie = cookie;
			verifyError = null;
		}
		loginVerifyPool.submit(() -> verifyBrowserCookie(cookie));
	}

	private void verifyBrowserCookie(String cookie) {
		boolean acquired = false;
		try {
			acquired = networkSlots.tryAcquire(30, java.util.concurrent.TimeUnit.SECONDS);
			if (!acquired) throw new PixivAccountClient.AuthenticationException("登录校验繁忙, 请稍后重试");
			PixivAccountClient.UserProfile p = new PixivAccountClient().verifyCookie(
					cookie, config.getString("proxy.host"), config.getString("proxy.port"));
			persistLogin(cookie, p);
			JSONObject payload = loggedInPayload(null, p);
			synchronized (loginVerifyLock) {
				verifiedCookie = cookie;
				verifiedProfile = payload;
				verifyingCookie = null;
				verifyError = null;
				verifyFailedAt.clear();
			}
			System.out.println("[PixivCrawler-Web] 浏览器登录成功: " + p.name + " (userId " + p.userId + ")");
		} catch (Exception e) {
			String msg = briefMessage(e);
			System.out.println("[PixivCrawler-Web] 浏览器登录校验失败: " + msg);
			synchronized (loginVerifyLock) {
				verifyingCookie = null;
				verifyError = msg;
				verifyFailedAt.put(cookie, System.currentTimeMillis());
				if (verifyFailedAt.size() > 32) verifyFailedAt.clear();
			}
		} finally {
			if (acquired) networkSlots.release();
		}
	}

	/** Playwright 的异常 message 很长, 截断后返回给前端即可。 */
	private static String briefMessage(Throwable e) {
		String msg = e.getMessage();
		if (msg == null || msg.trim().isEmpty()) msg = e.getClass().getSimpleName();
		msg = msg.trim();
		return msg.length() > 300 ? msg.substring(0, 300) + "…" : msg;
	}

	private void handleMe(HttpExchange ex) throws IOException {
		if (cachedProfile == null) {
			writeJson(ex, 200, new JSONObject().fluentPut("loggedIn", false));
			return;
		}
		JSONObject out = new JSONObject();
		out.put("loggedIn", true);
		out.put("userId", cachedProfile.userId);
		out.put("name", cachedProfile.name);
		out.put("account", cachedProfile.account);
		out.put("avatarUrl", cachedProfile.avatarUrl);
		writeJson(ex, 200, out);
	}

	/**
	 * GET /api/avatar?url=... —— 头像代取。
	 * pximg 有防盗链, 浏览器直连会 403, 这里带 Referer 并复用配置的代理转发。
	 */
	private void handleAvatar(HttpExchange ex) throws IOException {
		String raw = ex.getRequestURI().getRawQuery();
		String url = null;
		if (raw != null) {
			for (String kv : raw.split("&")) {
				int i = kv.indexOf('=');
				if (i <= 0 || !"url".equals(kv.substring(0, i))) continue;
				try {
					url = java.net.URLDecoder.decode(kv.substring(i + 1), "UTF-8");
				} catch (Exception ignore) {
					url = kv.substring(i + 1);
				}
			}
		}
		if (!isPximgUrl(url)) {
			writeJson(ex, 400, err("bad_request", "invalid avatar url"));
			return;
		}
		PixivAccountClient.Avatar avatar;
		try {
			avatar = new PixivAccountClient().fetchAvatar(url,
					config.getString("proxy.host"), config.getString("proxy.port"));
		} catch (Exception e) {
			// 头像只是展示用, 取不到就让前端隐藏, 不影响页面其余部分
			writeJson(ex, 404, err("avatar_failed", e.getMessage()));
			return;
		}
		ex.getResponseHeaders().set("Content-Type", avatar.contentType);
		// 头像很少变, 允许浏览器缓存一天, 避免每次刷新都经代理取一次
		ex.getResponseHeaders().set("Cache-Control", "public, max-age=86400");
		ex.sendResponseHeaders(200, avatar.data.length);
		try (OutputStream os = ex.getResponseBody()) {
			os.write(avatar.data);
		}
	}

	/** 只允许转发 pximg 头像直链, 避免这个接口被当成任意 URL 代理 */
	private static boolean isPximgUrl(String url) {
		if (url == null) return false;
		try {
			java.net.URI u = java.net.URI.create(url);
			String host = u.getHost();
			return "https".equalsIgnoreCase(u.getScheme())
					&& host != null && (host.equals("i.pximg.net") || host.endsWith(".pximg.net"));
		} catch (Exception e) {
			return false;
		}
	}

	/** 网络自检: 逐层探测 代理TCP / 直连pixiv / 经代理访问pixiv */	private void handleDiagnose(HttpExchange ex) throws IOException {
		String proxyHost = config.getString("proxy.host");
		String proxyPort = config.getString("proxy.port");
		// 允许用设置弹窗里的临时输入自检, 不写入配置 (点"保存"才持久化)
		String q = ex.getRequestURI().getRawQuery();
		if (q != null) {
			for (String kv : q.split("&")) {
				int i = kv.indexOf('=');
				if (i <= 0) continue;
				String k = kv.substring(0, i);
				String v;
				try {
					v = java.net.URLDecoder.decode(kv.substring(i + 1), "UTF-8");
				} catch (Exception e) {
					v = kv.substring(i + 1);
				}
				if ("host".equals(k)) proxyHost = v;
				else if ("port".equals(k)) proxyPort = v;
			}
		}
		// 自检最多连续探测 3 次 (每次 15s 超时), 并发超限直接 503, 避免少数请求占满线程池
		if (!networkSlots.tryAcquire()) {
			ex.getResponseHeaders().set("Retry-After", "2");
			writeJson(ex, 503, err("busy", "网络自检繁忙, 请稍后重试"));
			return;
		}
		try {
			JSONObject out = new PixivAccountClient().diagnose(proxyHost, proxyPort);
			writeJson(ex, 200, out);
		} finally {
			networkSlots.release();
		}
	}

	// ================= 起始页管理 (多地址) =================

	/** GET /api/startpages */
	private void handleGetStartPages(HttpExchange ex) throws IOException {
		writeJson(ex, 200, startPagesPayload());
	}

	/**
	 * POST /api/startpages
	 * body: {action:"add"|"update"|"delete"|"setDefault", index, url, mode, isDefault}
	 */
	private void handleEditStartPages(HttpExchange ex) throws IOException, ApiException {
		JSONObject in = readJsonBody(ex);
		String action = in.getString("action");
		if (action == null || action.isBlank()) action = "add";
		List<Map<String, Object>> list = startPageList();
		int index = in.containsKey("index") ? in.getIntValue("index") : -1;

		switch (action) {
			case "add": {
				String url = normalizeStartUrl(in.getString("url"));
				String mode = resolveMode(in.getString("mode"), url);
				boolean isDefault = in.getBooleanValue("isDefault") || list.isEmpty();
				list.add(startPage(url, mode, isDefault));
				if (isDefault) setOnlyDefault(list, list.size() - 1);
				break;
			}
			case "update": {
				checkIndex(list, index);
				String url = normalizeStartUrl(in.getString("url"));
				String mode = resolveMode(in.getString("mode"), url);
				boolean isDefault = in.getBooleanValue("isDefault");
				// 编辑后如果原来就是默认地址, 保持默认
				boolean keepDefault = Boolean.TRUE.equals(list.get(index).get("default"));
				list.set(index, startPage(url, mode, isDefault || keepDefault));
				if (isDefault) setOnlyDefault(list, index);
				break;
			}
			case "delete": {
				checkIndex(list, index);
				boolean wasDefault = Boolean.TRUE.equals(list.get(index).get("default"));
				list.remove(index);
				if (list.isEmpty()) {
					list.add(startPage("https://www.pixiv.net/ranking.php?mode=male", "male", true));
				} else if (wasDefault || !hasDefault(list)) {
					setOnlyDefault(list, 0);
				}
				break;
			}
			case "setDefault": {
				checkIndex(list, index);
				setOnlyDefault(list, index);
				break;
			}
			default:
				throw new ApiException(400, "unknown action: " + action);
		}

		persistStartPages(list);
		writeJson(ex, 200, startPagesPayload());
	}

	@SuppressWarnings("unchecked")
	private List<Map<String, Object>> startPageList() {
		Object raw = config.getValue("crawl.startPages");
		List<Map<String, Object>> out = new ArrayList<>();
		if (raw instanceof List) {
			for (Object o : (List<Object>) raw) {
				if (!(o instanceof Map)) continue;
				Map<String, Object> m = (Map<String, Object>) o;
				String url = str(m.get("url"));
				if (url.isEmpty()) continue;
				out.add(startPage(url, resolveMode(str(m.get("mode")), url),
						Boolean.TRUE.equals(m.get("default"))));
			}
		}
		if (out.isEmpty()) {
			String fallback = PixivDownloader.DEFAULT_START_URL;
			out.add(startPage(fallback, PixivDownloader.modeFromUrl(fallback), true));
			persistStartPages(out);
		} else if (!hasDefault(out)) {
			setOnlyDefault(out, 0);
			persistStartPages(out);
		}
		return out;
	}

	private JSONObject startPagesPayload() {
		List<Map<String, Object>> list = startPageList();
		com.alibaba.fastjson.JSONArray items = new com.alibaba.fastjson.JSONArray();
		String defaultUrl = "";
		for (int i = 0; i < list.size(); i++) {
			Map<String, Object> m = list.get(i);
			boolean def = Boolean.TRUE.equals(m.get("default"));
			if (def) defaultUrl = String.valueOf(m.get("url"));
			items.add(new JSONObject()
					.fluentPut("index", i)
					.fluentPut("url", m.get("url"))
					.fluentPut("mode", m.get("mode"))
					.fluentPut("default", def));
		}
		return new JSONObject()
				.fluentPut("ok", true)
				.fluentPut("items", items)
				.fluentPut("defaultUrl", defaultUrl);
	}

	private void persistStartPages(List<Map<String, Object>> list) {
		config.setValue("crawl.startPages", new ArrayList<Object>(list));
		for (Map<String, Object> m : list) {
			if (Boolean.TRUE.equals(m.get("default"))) {
				config.setValue("crawl.defaultUrl", m.get("url"));
				config.setValue("crawl.defaultMode", m.get("mode"));
				break;
			}
		}
		config.Save();
	}

	private static Map<String, Object> startPage(String url, String mode, boolean isDefault) {
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("url", url);
		m.put("mode", mode);
		m.put("default", isDefault);
		return m;
	}

	private static boolean hasDefault(List<Map<String, Object>> list) {
		for (Map<String, Object> m : list) {
			if (Boolean.TRUE.equals(m.get("default"))) return true;
		}
		return false;
	}

	private static void setOnlyDefault(List<Map<String, Object>> list, int index) {
		for (int i = 0; i < list.size(); i++) list.get(i).put("default", i == index);
	}

	private static void checkIndex(List<Map<String, Object>> list, int index) throws ApiException {
		if (index < 0 || index >= list.size()) {
			throw new ApiException(400, "index 超出范围: " + index);
		}
	}

	private static String str(Object o) {
		return o == null ? "" : String.valueOf(o).trim();
	}

	private static String resolveMode(String mode, String url) {
		return (mode == null || mode.isBlank())
				? PixivDownloader.modeFromUrl(url)
				: PixivDownloader.sanitizeMode(mode);
	}

	/** 只接受 pixiv 站内地址 */
	private static String normalizeStartUrl(String raw) throws ApiException {
		String url = str(raw);
		if (url.isEmpty()) throw new ApiException(400, "请输入起始页地址");
		if (!url.startsWith("http://") && !url.startsWith("https://")) url = "https://" + url;
		if (!url.startsWith("https://www.pixiv.net/") && !url.startsWith("http://www.pixiv.net/")) {
			throw new ApiException(400, "只支持 https://www.pixiv.net/ 下的地址");
		}
		return url;
	}

	private void handleCrawlStart(HttpExchange ex) throws IOException, ApiException {
		JSONObject in = readJsonBody(ex);
		String phpsessid = in.getString("phpsessid");
		String proxyHost = in.getString("proxyHost");
		String proxyPort = in.getString("proxyPort");
		if (proxyHost != null) config.setValue("proxy.host", proxyHost);
		if (proxyPort != null) config.setValue("proxy.port", proxyPort);
		if (phpsessid != null && !phpsessid.isBlank()) {
			cachedPhpsessid = phpsessid;
			config.setValue("pixiv.phpsessid", phpsessid);
		}
		config.Save();
		if (cachedPhpsessid == null || cachedPhpsessid.isBlank()) {
			throw new ApiException(400, "请先登录或提供 phpsessid");
		}
		boolean ok = crawlService.start(cachedPhpsessid,
				config.getString("proxy.host"), config.getString("proxy.port"));
		JSONObject out = new JSONObject();
		out.put("started", ok);
		out.put("state", crawlService.getState().name());
		writeJson(ex, 200, out);
	}

	private void handleCrawlStop(HttpExchange ex) throws IOException {
		boolean ok = crawlService.stop();
		JSONObject out = new JSONObject();
		out.put("stopped", ok);
		out.put("state", crawlService.getState().name());
		writeJson(ex, 200, out);
	}

	private void handleCrawlStatus(HttpExchange ex) throws IOException {
		JSONObject out = new JSONObject();
		out.put("state", crawlService.getState().name());
		out.put("lastError", crawlService.getLastError());
		writeJson(ex, 200, out);
	}

	// ================= 定时任务 =================

	private void handleGetSchedule(HttpExchange ex) throws IOException {
		writeJson(ex, 200, scheduleService.status());
	}

	/** body: {enabled:boolean, cron:"分 时 日 月 周"} */
	private void handleSetSchedule(HttpExchange ex) throws IOException, ApiException {
		JSONObject in = readJsonBody(ex);
		boolean enabled = in.getBooleanValue("enabled");
		try {
			writeJson(ex, 200, scheduleService.update(enabled, in.getString("cron")));
		} catch (IllegalArgumentException e) {
			throw new ApiException(400, e.getMessage());
		}
	}

	// ================= SSE =================

	private void handleEvents(HttpExchange ex) throws IOException {
		// 先占订阅名额: 超限直接 503, 不能先发 200 再拒绝
		LinkedBlockingQueue<String> queue = crawlService.subscribe();
		if (queue == null) {
			writeJson(ex, 503, err("too_many_sse", "实时连接数已达上限, 请关闭多余的页面后重试"));
			return;
		}
		// 名额一旦拿到就必须在 finally 里释放: 客户端已断开时 sendResponseHeaders 会抛 IOException,
		// 若把 finally 写在它之后, 每失败一次就会永久漏掉一个订阅名额 (上限 8, 漏满后 SSE 永久 503)
		try {
			ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=UTF-8");
			ex.getResponseHeaders().set("Cache-Control", "no-cache, no-transform");
			ex.getResponseHeaders().set("X-Accel-Buffering", "no");
			// JDK HttpServer: responseLength == 0 表示 chunked 流式; -1 表示"无响应体"
			ex.sendResponseHeaders(200, 0);

			try (OutputStream os = ex.getResponseBody()) {
				while (!Thread.currentThread().isInterrupted()) {
					String msg = queue.poll(30, TimeUnit.SECONDS);
					if (msg == null) {
						// 心跳 (SSE 注释帧, 客户端忽略, 但保持连接)
						os.write(": heartbeat\n\n".getBytes(StandardCharsets.UTF_8));
						os.flush();
						continue;
					}
					os.write(msg.getBytes(StandardCharsets.UTF_8));
					os.flush();
				}
			}
		} catch (IOException ioe) {
			// 客户端断开, 静默退出
		} catch (InterruptedException ie) {
			Thread.currentThread().interrupt();
		} finally {
			crawlService.unsubscribe(queue);
		}
	}

	// ================= 图片 / 缩略图 =================

	/**
	 * GET /api/images/[mode/]file  原图
	 * GET /api/thumb/[mode/]file   列表用缩略图 (480px, 磁盘缓存)
	 */
	private void handleImage(HttpExchange ex, String rest, boolean thumb) throws IOException {
		String decoded;
		try {
			decoded = java.net.URLDecoder.decode(rest, StandardCharsets.UTF_8.name());
		} catch (Exception e) {
			writeJson(ex, 400, err("bad_request", "bad url"));
			return;
		}
		String[] parts = decoded.split("/");
		String mode;
		String filename;
		if (parts.length == 1) {
			mode = "";
			filename = parts[0];
		} else if (parts.length == 2) {
			mode = parts[0];
			filename = parts[1];
		} else {
			writeJson(ex, 403, err("forbidden", "invalid path"));
			return;
		}
		if (!isSafeSegment(filename) || (!mode.isEmpty() && !isSafeSegment(mode))) {
			writeJson(ex, 403, err("forbidden", "invalid path"));
			return;
		}

		File root = new File(saveDir);
		File target = mode.isEmpty() ? new File(root, filename) : new File(new File(root, mode), filename);
		if (!isUnder(root, target) || !target.isFile()) {
			writeJson(ex, 404, err("not_found", filename));
			return;
		}

		File toSend = target;
		String mime = guessMime(filename);
		if (thumb) {
			// 视频没有可生成的缩略图, 直接 404, 前端会显示播放按钮占位
			if (isVideoFile(filename)) {
				writeJson(ex, 404, err("not_found", "video has no thumbnail"));
				return;
			}
			try {
				File t = thumbnails.get(target);
				if (t != null) {
					toSend = t;
					mime = "image/jpeg";
				}
			} catch (Exception ignore) {
				// 缩略图生成失败就退回原图, 不影响功能
			}
		}
		sendFile(ex, toSend, mime);
	}

	private static boolean isSafeSegment(String s) {
		return s != null && !s.isEmpty() && !s.startsWith(".")
				&& !s.contains("..") && !s.contains("/") && !s.contains("\\");
	}

	private static boolean isUnder(File root, File f) {
		try {
			return f.getCanonicalPath().startsWith(root.getCanonicalPath() + File.separator);
		} catch (IOException e) {
			return false;
		}
	}

	private void sendFile(HttpExchange ex, File file, String mime) throws IOException {
		// 立即尝试, 不等待: 让等待发生在"客户端重试", 而不是把请求线程堆在这里
		if (!fileSlots.tryAcquire()) {
			ex.getResponseHeaders().set("Retry-After", "2");
			ex.getResponseHeaders().set("Cache-Control", "no-store");   // 别让浏览器把 503 缓存下来
			writeJson(ex, 503, err("busy", "图片传输并发已满, 请稍后重试"));
			return;
		}
		try {
			long size = file.length();

			// Range 支持: <video> 需要按段拉取, 否则要整段下载完才能开始播放/拖动进度条
			long start = 0;
			long end = size - 1;
			boolean partial = false;
			String range = ex.getRequestHeaders().getFirst("Range");
			if (range != null && range.startsWith("bytes=") && size > 0) {
				String spec = range.substring("bytes=".length()).trim();
				int dash = spec.indexOf('-');
				if (dash >= 0) {
					try {
						String from = spec.substring(0, dash).trim();
						String to = spec.substring(dash + 1).trim();
						if (from.isEmpty()) {
							// bytes=-N: 末尾 N 字节
							long n = Long.parseLong(to);
							start = Math.max(0, size - n);
						} else {
							start = Long.parseLong(from);
							if (!to.isEmpty()) end = Math.min(size - 1, Long.parseLong(to));
						}
						if (start > end || start >= size) {
							ex.getResponseHeaders().set("Content-Range", "bytes */" + size);
							ex.sendResponseHeaders(416, -1);
							return;
						}
						partial = true;
					} catch (NumberFormatException ignore) {
						start = 0;
						end = size - 1;
						partial = false;
					}
				}
			}
			long sendLen = size == 0 ? 0 : end - start + 1;

			// 看门狗: 超过预期传输时间仍未写完, 就强制关闭 exchange 打断阻塞的 write
			java.util.concurrent.atomic.AtomicBoolean finished = new java.util.concurrent.atomic.AtomicBoolean(false);
			long timeoutMs = Math.min(
					WRITE_BASE_TIMEOUT_MS + sendLen * 1000 / MIN_WRITE_BYTES_PER_SEC,
					WRITE_MAX_TIMEOUT_MS);
			java.util.concurrent.ScheduledFuture<?> watchdog = writeWatchdog.schedule(() -> {
				if (finished.compareAndSet(false, true)) {
					try { ex.close(); } catch (Exception ignore) {}
				}
			}, timeoutMs, TimeUnit.MILLISECONDS);
			try {
				ex.getResponseHeaders().set("Content-Type", mime);
				ex.getResponseHeaders().set("Accept-Ranges", "bytes");
				ex.getResponseHeaders().set("Content-Length", String.valueOf(sendLen));
				if (partial) {
					ex.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + size);
				}
				// 文件名即内容标识, 允许浏览器长缓存, 滚动时不会重复请求
				ex.getResponseHeaders().set("Cache-Control", "public, max-age=604800");
				ex.sendResponseHeaders(partial ? 206 : 200, sendLen > 0 ? sendLen : -1);
				if (sendLen > 0) {
					try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(file, "r");
						 OutputStream out = ex.getResponseBody()) {
						raf.seek(start);
						byte[] buf = new byte[65536];
						long remain = sendLen;
						while (remain > 0) {
							int n = raf.read(buf, 0, (int) Math.min(buf.length, remain));
							if (n <= 0) break;
							out.write(buf, 0, n);
							remain -= n;
						}
					}
				}
			} catch (IOException e) {
				// 客户端提前断开或触发写超时: 响应头已发出, 无法再回写错误码, 静默结束
				if (finished.get()) {
					System.out.println("[WARN] 图片传输超过时限已中止: " + file.getName());
				}
			} finally {
				finished.set(true);
				watchdog.cancel(false);
			}
		} finally {
			fileSlots.release();
		}
	}

	// ================= 图片列表 (分页) =================

	/** GET /api/images?page=1&size=100&kind=all|image|gif|video —— 列出已下载文件, 按修改时间倒序 */
	private void handleImageList(HttpExchange ex) throws IOException {
		int page = 1;
		int size = 100;
		String kind = "all";
		String q = ex.getRequestURI().getQuery();
		if (q != null) {
			for (String kv : q.split("&")) {
				int i = kv.indexOf('=');
				if (i <= 0) continue;
				String k = kv.substring(0, i);
				try {
					if ("page".equals(k)) page = Integer.parseInt(kv.substring(i + 1));
					else if ("size".equals(k)) size = Integer.parseInt(kv.substring(i + 1));
					else if ("kind".equals(k)) kind = kv.substring(i + 1);
				} catch (NumberFormatException ignore) {}
			}
		}
		size = Math.max(1, Math.min(size, 500)); // 防止被刷爆

		java.util.List<ImageEntry> all = snapshotImages();
		// 数量统计始终是全集: 切换筛选时右侧数字不会跟着变少
		int cntImage = 0, cntGif = 0, cntVideo = 0;
		for (ImageEntry e : all) {
			String k = kindOf(e.filename);
			if ("video".equals(k)) cntVideo++;
			else if ("gif".equals(k)) cntGif++;
			else cntImage++;
		}

		java.util.List<ImageEntry> files = all;
		if ("image".equals(kind) || "gif".equals(kind) || "video".equals(kind)) {
			files = new java.util.ArrayList<>();
			for (ImageEntry e : all) {
				if (kind.equals(kindOf(e.filename))) files.add(e);
			}
		}

		int total = files.size();
		int totalPages = Math.max(1, (total + size - 1) / size);
		page = Math.max(1, Math.min(page, totalPages));
		int from = (page - 1) * size;
		int to = Math.min(from + size, total);

		com.alibaba.fastjson.JSONArray items = new com.alibaba.fastjson.JSONArray();
		for (int i = from; i < to; i++) {
			ImageEntry e = files.get(i);
			items.add(new JSONObject()
					.fluentPut("filename", e.filename)
					.fluentPut("mode", e.mode)
					.fluentPut("kind", kindOf(e.filename))
					.fluentPut("url", imageUrl(e.mode, e.filename))
					.fluentPut("thumbUrl", thumbUrl(e.mode, e.filename))
					.fluentPut("bytes", e.bytes)
					.fluentPut("mtime", e.mtime));
		}

		JSONObject out = new JSONObject()
				.fluentPut("total", total)
				.fluentPut("page", page)
				.fluentPut("size", size)
				.fluentPut("totalPages", totalPages)
				.fluentPut("counts", new JSONObject()
						.fluentPut("all", all.size())
						.fluentPut("image", cntImage)
						.fluentPut("gif", cntGif)
						.fluentPut("video", cntVideo))
				.fluentPut("items", items);
		writeJson(ex, 200, out);
	}

	/**
	 * 列表项所需的全部信息, 扫描时一次 stat 完, 分页时不再访问磁盘。
	 */
	private static final class ImageEntry {
		final String mode;
		final String filename;
		final long bytes;
		final long mtime;

		ImageEntry(String mode, String filename, long bytes, long mtime) {
			this.mode = mode;
			this.filename = filename;
			this.bytes = bytes;
			this.mtime = mtime;
		}
	}

	/** 单个目录的清单: 目录 mtime 不变就复用 (增删文件会更新目录 mtime) */
	private static final class DirSnapshot {
		final long dirMtime;
		final java.util.List<ImageEntry> entries;

		DirSnapshot(long dirMtime, java.util.List<ImageEntry> entries) {
			this.dirMtime = dirMtime;
			this.entries = entries;
		}
	}

	private java.util.List<ImageEntry> scanDir(File dir, String mode) {
		long mtime = dir.lastModified();
		String key = dir.getAbsolutePath();
		DirSnapshot cached = dirSnapshotCache.get(key);
		if (cached != null && cached.dirMtime == mtime) {
			return cached.entries;
		}

		java.util.List<ImageEntry> entries = new java.util.ArrayList<>();
		File[] files = dir.listFiles();
		if (files != null) {
			for (File f : files) {
				if (f.isFile() && isMediaFile(f.getName())) {
					entries.add(new ImageEntry(mode, f.getName(), f.length(), f.lastModified()));
				}
			}
		}
		dirSnapshotCache.put(key, new DirSnapshot(mtime, entries));
		// 超过上限时整体清空: 缓存只是性能优化, 最坏丢一次命中, 不会影响正确性
		if (dirSnapshotCache.size() > MAX_DIR_SNAPSHOTS) dirSnapshotCache.clear();
		return entries;
	}

	/**
	 * 已下载图片的快照 (根目录 + 一级 mode 子目录), 最新在前。
	 * 两级缓存: 快照本身缓存 3 秒; 每个目录按目录 mtime 判断是否需要重扫,
	 * 因而翻页时既不全盘扫描, 也不逐个文件 stat。
	 */
	private java.util.List<ImageEntry> snapshotImages() {
		long now = System.currentTimeMillis();
		java.util.List<ImageEntry> cached = imageSnapshot;
		if (cached != null && now - imageSnapshotAt < IMAGE_SNAPSHOT_TTL_MS) {
			return cached;
		}

		File root = new File(saveDir);
		// 老版本直接放在 Crawled/ 根目录的图片
		java.util.List<ImageEntry> all = new java.util.ArrayList<>(scanDir(root, ""));
		File[] children = root.listFiles();
		if (children != null) {
			for (File d : children) {
				if (d.isDirectory() && !d.getName().startsWith(".")) {
					all.addAll(scanDir(d, d.getName()));
				}
			}
		}
		all.sort((a, b) -> Long.compare(b.mtime, a.mtime));
		imageSnapshot = all;
		imageSnapshotAt = now;
		return all;
	}

	private static String imageUrl(String mode, String filename) {
		String enc = encode(filename);
		return mode.isEmpty() ? "/api/images/" + enc : "/api/images/" + mode + "/" + enc;
	}

	private static String thumbUrl(String mode, String filename) {
		String enc = encode(filename);
		return mode.isEmpty() ? "/api/thumb/" + enc : "/api/thumb/" + mode + "/" + enc;
	}

	private static String encode(String s) {
		try {
			// URLEncoder 会把空格编成 '+', 但路径里的 '+' 是字面量, 服务端不会再还原成空格,
			// 文件名带空格时就会 404, 这里统一改成 %20
			return java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20");
		} catch (Exception e) { return s; }
	}

	private static boolean isImageFile(String name) {
		String n = name.toLowerCase();
		return n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png")
				|| n.endsWith(".gif") || n.endsWith(".webp") || n.endsWith(".avif");
	}

	private static boolean isVideoFile(String name) {
		String n = name.toLowerCase();
		return n.endsWith(".mp4") || n.endsWith(".webm") || n.endsWith(".mov") || n.endsWith(".m4v");
	}

	/** 列表/预览能处理的全部格式 */
	private static boolean isMediaFile(String name) {
		return isImageFile(name) || isVideoFile(name);
	}

	/** 给前端区分展示方式: video 显示播放按钮, gif 标记动态图 */
	private static String kindOf(String name) {
		String n = name.toLowerCase();
		if (isVideoFile(n)) return "video";
		if (n.endsWith(".gif")) return "gif";
		return "image";
	}

	// ================= 通用工具 =================

	private JSONObject readJsonBody(HttpExchange ex) throws IOException, ApiException {
		long len = ex.getRequestHeaders().getFirst("Content-Length") != null
				? Long.parseLong(ex.getRequestHeaders().getFirst("Content-Length")) : 0;
		if (len <= 0) return new JSONObject();
		if (len > 1_048_576) throw new ApiException(400, "request body too large");
		byte[] body = new byte[(int) len];
		try (InputStream in = ex.getRequestBody()) {
			int off = 0;
			while (off < len) {
				int n = in.read(body, off, (int) (len - off));
				if (n < 0) break;
				off += n;
			}
		}
		String raw = new String(body, StandardCharsets.UTF_8).trim();
		if (raw.isEmpty()) return new JSONObject();
		try {
			return JSON.parseObject(raw);
		} catch (Exception e) {
			throw new ApiException(400, "invalid json: " + raw);
		}
	}

	private void writeJson(HttpExchange ex, int status, JSONObject body) throws IOException {
		byte[] data = (body == null ? "{}" : body.toJSONString()).getBytes(StandardCharsets.UTF_8);
		ex.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
		ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
		ex.sendResponseHeaders(status, data.length);
		try (OutputStream os = ex.getResponseBody()) {
			os.write(data);
		}
	}

	private JSONObject ok(String msg) { return new JSONObject().fluentPut("ok", true).fluentPut("message", msg); }
	private JSONObject err(String code, String msg) {
		return new JSONObject().fluentPut("ok", false).fluentPut("code", code).fluentPut("message", msg);
	}

	public static class ApiException extends Exception {
		public final int code;
		public ApiException(int code, String msg) { super(msg); this.code = code; }
	}
}
