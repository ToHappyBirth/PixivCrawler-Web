package io.github.tohappybirth.pixivweb;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 爬虫生命周期管理器 + SSE 事件广播中枢。
 *
 * - 启动：新起一个 worker 线程跑 PixivDownloader.run()
 * - 停止：调用 PixivDownloader.cancel() 并等待 worker 线程 join
 * - 事件：PixivDownloader 的所有回调都会被封装成 JSON 推给每一个订阅者队列；
 *         队列容量 500，满则丢旧，防止慢客户端拖垮整个进程
 * - SSE 订阅者在自己的连接线程里消费队列，读不到 block 最多 30s 就发一个心跳保持连接
 */
public class CrawlManager implements Closeable {

	public enum State { IDLE, RUNNING, STOPPING, ERROR }

	private final AppConfig config;
	private final ArtworkDatabase db;
	private final String jarpath;
	private final List<LinkedBlockingQueue<String>> subscribers = new CopyOnWriteArrayList<>();
	private final AtomicBoolean workerAlive = new AtomicBoolean(false);
	private volatile Thread worker;
	private volatile PixivDownloader crawler;
	private volatile State state = State.IDLE;
	private volatile String lastError;

	public CrawlManager(AppConfig config, ArtworkDatabase db, String jarpath) {
		this.config = config;
		this.db = db;
		this.jarpath = jarpath;
	}

	public State getState() { return state; }
	public String getLastError() { return lastError; }

	public synchronized boolean start(String phpsessid, String proxyHost, String proxyPort) {
		if (state == State.RUNNING || state == State.STOPPING) return false;
		String[] page = resolveStartPage();   // [url, mode]
		String startpage = page[0];
		String mode = page[1];

		crawler = new PixivDownloader(config, db);
		crawler.setJarPath(jarpath);
		crawler.setMode(mode);
		crawler.setEventListener(buildEventListener());
		crawler.addCookie("PHPSESSID", phpsessid);
		if (proxyHost != null && !proxyHost.isBlank()) {
			try { crawler.setProxy(proxyHost, Integer.parseInt(proxyPort)); }
			catch (NumberFormatException ignore) { crawler.setProxy(proxyHost, 10809); }
		}

		final String finalStartpage = startpage;
		// 先同步置为 RUNNING, 避免 start() 返回时状态还是 IDLE (前端会显示"空闲")
		state = State.RUNNING;
		lastError = null;
		Thread self = new Thread(() -> {
			workerAlive.set(true);
			try {
				broadcast("runStart", new JSONObject()
						.fluentPut("startpage", finalStartpage)
						.fluentPut("mode", mode));
				crawler.run(finalStartpage);
			} catch (Exception e) {
				lastError = e.getMessage();
				state = State.ERROR;
				broadcast("fatalError", new JSONObject().fluentPut("message", e.getMessage()));
			} finally {
				workerAlive.set(false);
				// 只有"当前这一轮"的 worker 才能改状态, 避免旧线程把新任务覆盖成 IDLE
				if (worker == Thread.currentThread()) {
					if (state != State.ERROR) state = State.IDLE;
					broadcast("runEnd", new JSONObject().fluentPut("state", state));
				}
			}
		}, "pixiv-crawler-worker");
		self.setDaemon(true);
		worker = self;
		self.start();
		return true;
	}

	/**
	 * 取出默认起始页: crawl.startPages 中 default=true 的那条, 没有则取第一条,
	 * 列表为空时退回内置默认榜单. 返回 {url, mode}.
	 */
	@SuppressWarnings("unchecked")
	private String[] resolveStartPage() {
		Object raw = config.getValue("crawl.startPages");
		if (raw instanceof List) {
			List<Object> list = (List<Object>) raw;
			Map<String, Object> first = null;
			for (Object o : list) {
				if (!(o instanceof Map)) continue;
				Map<String, Object> m = (Map<String, Object>) o;
				String url = str(m.get("url"));
				if (url.isEmpty()) continue;
				if (first == null) first = m;
				if (Boolean.TRUE.equals(m.get("default"))) {
					return new String[]{url, resolveMode(str(m.get("mode")), url)};
				}
			}
			if (first != null) {
				String url = str(first.get("url"));
				return new String[]{url, resolveMode(str(first.get("mode")), url)};
			}
		}
		String fallback = PixivDownloader.DEFAULT_START_URL;
		return new String[]{fallback, resolveMode("", fallback)};
	}

	private static String str(Object o) { return o == null ? "" : String.valueOf(o).trim(); }

	/** mode 为空时从 URL 的 mode 参数推断 */
	private static String resolveMode(String mode, String url) {
		return (mode == null || mode.isBlank())
				? PixivDownloader.modeFromUrl(url)
				: PixivDownloader.sanitizeMode(mode);
	}

	public boolean stop() {
		Thread w;
		synchronized (this) {
			if (state != State.RUNNING) return false;
			state = State.STOPPING;
			if (crawler != null) crawler.cancel();
			w = worker;
		}
		// join 放到锁外: 否则这 3 秒内 /api/crawl/start 也会被一起挡住
		if (w != null) {
			try { w.join(3_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
		}
		synchronized (this) {
			// worker 还活着就保持 STOPPING, 由它的 finally 改成 IDLE, 防止新任务与旧任务并发
			if (w == null || !w.isAlive()) state = State.IDLE;
		}
		return true;
	}

	// ================= SSE 订阅管理 =================

	/** 每条 SSE 长连接独占一个 HTTP 线程, 必须限制总数, 否则会占满线程池 */
	private static final int MAX_SUBSCRIBERS = 8;

	/** 订阅; 超过上限返回 null */
	public LinkedBlockingQueue<String> subscribe() {
		LinkedBlockingQueue<String> q = new LinkedBlockingQueue<>(500);
		synchronized (subscribers) {
			if (subscribers.size() >= MAX_SUBSCRIBERS) return null;
			subscribers.add(q);
		}
		// 立即推一条订阅成功事件, 让前端知道连接通了
		broadcast("sseConnected", new JSONObject().fluentPut("ts", System.currentTimeMillis()));
		return q;
	}

	public void unsubscribe(LinkedBlockingQueue<String> q) {
		subscribers.remove(q);
	}

	/** 供定时任务等外部模块向所有 SSE 客户端推送事件 */
	public void broadcastEvent(String type, JSONObject payload) {
		broadcast(type, payload);
	}

	/** 封装成 SSE 协议帧: "data: <json>\n\n" */
	private void broadcast(String type, JSONObject payload) {
		JSONObject envelope = new JSONObject();
		envelope.put("type", type);
		envelope.put("ts", System.currentTimeMillis());
		envelope.put("payload", payload == null ? new JSONObject() : payload);
		String data = "data: " + envelope.toJSONString() + "\n\n";
		for (LinkedBlockingQueue<String> q : subscribers) {
			// 非阻塞 offer, 满则丢弃 (防止慢客户端让整个 crawler 暂停)
			q.offer(data);
		}
	}

	// ================= 事件桥接: PixivDownloader 事件 → SSE =================

	private static String urlEncode(String s) {
		try { return java.net.URLEncoder.encode(s, "UTF-8"); }
		catch (Exception e) { return s; }
	}

	private CrawlObserver buildEventListener() {
		return new CrawlObserver() {

			@Override
			public void onLog(String level, String message) {
				broadcast("log", new JSONObject()
						.fluentPut("level", level)
						.fluentPut("message", message));
			}

			@Override
			public void onListPageStart(String url) {
				broadcast("listPageStart", new JSONObject().fluentPut("url", url));
			}

			@Override
			public void onListPageEnd(String url, int artworksCount, String nextPageUrl) {
				broadcast("listPageEnd", new JSONObject()
						.fluentPut("url", url)
						.fluentPut("artworks", artworksCount)
						.fluentPut("nextPage", nextPageUrl));
			}

			@Override
			public void onArtworkStart(String artworkId, String pageUrl) {
				broadcast("artworkStart", new JSONObject()
						.fluentPut("artworkId", artworkId)
						.fluentPut("url", pageUrl));
			}

			@Override
			public void onFileDownloaded(String artworkId, String filename, String mode, Path saved, long bytes) {
				String m = PixivDownloader.sanitizeMode(mode);
				String encName = urlEncode(filename);
				String imgPath = "/api/images/" + m + "/" + encName;
				broadcast("fileDownloaded", new JSONObject()
						.fluentPut("artworkId", artworkId)
						.fluentPut("filename", filename)
						.fluentPut("mode", m)
						.fluentPut("path", saved != null ? saved.toString() : null)
						.fluentPut("bytes", bytes)
						.fluentPut("imageUrl", imgPath)
						// 列表/缩略图用压缩图, 原图只给预览弹窗用
						.fluentPut("thumbUrl", "/api/thumb/" + m + "/" + encName));
			}

			@Override
			public void onArtworkEnd(String artworkId, int pages) {
				broadcast("artworkEnd", new JSONObject()
						.fluentPut("artworkId", artworkId)
						.fluentPut("pages", pages));
			}

			@Override
			public void onError(String stage, String message, Throwable t) {
				broadcast("error", new JSONObject()
						.fluentPut("stage", stage)
						.fluentPut("message", message)
						.fluentPut("trace", t != null ? t.getMessage() : null));
			}

			@Override
			public void onFinished(String reason) {
				broadcast("finished", new JSONObject().fluentPut("reason", reason));
			}
		};
	}

	@Override
	public void close() throws IOException {
		stop();
		subscribers.clear();
	}
}
