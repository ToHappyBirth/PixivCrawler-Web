package io.github.tohappybirth.pixivweb;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 应用启动入口: 初始化 jarpath / 配置 / 去重库, 再启动 JDK HttpServer
 * 作为前端页面 + REST + SSE 的统一出口。
 *
 * 注: Web 端不做鉴权。Pixiv 账号登录使用 PHPSESSID cookie (POST /api/login),
 * 与 Web 层无涉。Docker 部署建议用端口映射 + 主机防火墙隔离。
 */
public class WebServerLauncher {

	private static String jarpathRaw() {
		// 优先级: ENV JAR_PATH > user.dir (Docker 里就是 /app) > 类加载器路径
		String env = System.getenv("JAR_PATH");
		if (env != null && !env.isBlank()) return ensureTrailing(env);
		String userDir = System.getProperty("user.dir");
		if (userDir != null && !userDir.isBlank()) return ensureTrailing(userDir);
		String cp = WebServerLauncher.class.getClassLoader().getResource("").getPath();
		return ensureTrailing(cp);
	}

	private static String ensureTrailing(String p) {
		return p.endsWith("/") || p.endsWith("\\") ? p : p + "/";
	}

	public static void main(String[] args) throws IOException {
		// 缩略图生成用到 java.awt (ImageIO), 容器内无图形环境, 必须显式 headless
		System.setProperty("java.awt.headless", "true");

		String jarpath = jarpathRaw();
		System.out.println("[PixivCrawler-Web] jarpath = " + jarpath);

		// --- 配置 (保留旧逻辑) ---
		AppConfig config = new AppConfig("config.yml");
		config.setJarPath(jarpath);
		config.saveDefaultConfig("config.yml");
		config.load("config.yml");

		// --- SQLite ---
		ArtworkDatabase db = new ArtworkDatabase();
		db.setJarPath(jarpath);
		db.load();

		// --- 爬虫服务 ---
		CrawlManager crawlService = new CrawlManager(config, db, jarpath);

		// --- 定时任务: 按 Cron 计划自动开始一轮爬取 ---
		CrawlScheduler scheduleService = new CrawlScheduler(config, crawlService);

		// --- 端口: ENV PORT 或默认 8080 ---
		int port;
		try { port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080")); }
		catch (NumberFormatException e) { port = 8080; }

		// --- 启动 HttpServer ---
		WebApiHandler handler = new WebApiHandler(config, jarpath, crawlService, scheduleService);
		HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
		// 有界队列 + CallerRunsPolicy: 过载时由 acceptor 线程自己执行(反压), 不会无限排队把内存吃光;
		// 线程设为 daemon, 即使漏掉 shutdown 也不会阻止 JVM 退出 (docker stop 无需等 SIGKILL)
		ThreadPoolExecutor pool = new ThreadPoolExecutor(
				32, 64, 60, TimeUnit.SECONDS,
				new ArrayBlockingQueue<>(256),
				r -> {
					Thread t = new Thread(r, "http-worker");
					t.setDaemon(true);
					return t;
				},
				new ThreadPoolExecutor.CallerRunsPolicy());
		pool.allowCoreThreadTimeOut(true);
		server.setExecutor(pool); // SSE 长连接需要足够多的线程
		server.createContext("/", handler);
		server.start();

		// 配置里上次是启用状态时, 继续按计划执行
		scheduleService.start();

		System.out.println("[PixivCrawler-Web] Listening on http://0.0.0.0:" + port);
		System.out.println("[PixivCrawler-Web] 健康检查: http://127.0.0.1:" + port + "/api/health");
		System.out.println("[PixivCrawler-Web] 前端页面: http://127.0.0.1:" + port + "/");

		// JVM 退出时清理
		Runtime.getRuntime().addShutdownHook(new Thread(() -> {
			System.out.println("[PixivCrawler-Web] shutting down...");
			try { scheduleService.close(); } catch (Exception ignored) {}
			try { crawlService.close(); } catch (Exception ignored) {}
			server.stop(1);
			pool.shutdownNow();
		}));
	}
}
