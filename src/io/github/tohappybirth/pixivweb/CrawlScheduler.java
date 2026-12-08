package io.github.tohappybirth.pixivweb;

import com.alibaba.fastjson.JSONObject;

import java.io.Closeable;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 定时任务: 按 Cron 计划自动用"当前保存的设置"(默认起始页 / 代理 / 登录 cookie)启动一轮爬取。
 * 只负责到点触发, 爬取生命周期仍由 CrawlManager 管理, 因此开始/停止按钮和手动启动完全一致
 * (SSE 的 runStart / runEnd 会驱动前端按钮状态)。
 */
public class CrawlScheduler implements Closeable {

	private static final String DEFAULT_CRON = "0 3 * * *";
	private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

	private final AppConfig config;
	private final CrawlManager crawlService;
	private final ScheduledExecutorService executor =
			Executors.newSingleThreadScheduledExecutor(r -> {
				Thread t = new Thread(r, "crawl-scheduler");
				t.setDaemon(true);
				return t;
			});
	private final Object lock = new Object();

	private volatile boolean enabled;
	private volatile String cron = DEFAULT_CRON;
	private volatile CronPlan expression;
	private volatile ScheduledFuture<?> pending;
	private volatile long nextRunAt = -1;
	private volatile long lastRunAt = -1;
	private volatile String lastResult = "";

	public CrawlScheduler(AppConfig config, CrawlManager crawlService) {
		this.config = config;
		this.crawlService = crawlService;
		this.enabled = config.getBoolean("schedule.enabled");
		String saved = config.getString("schedule.cron");
		if (saved != null && !saved.trim().isEmpty()) this.cron = saved.trim();
		try {
			this.expression = CronPlan.parse(cron);
		} catch (IllegalArgumentException e) {
			// 配置被手改坏时不要让进程起不来: 回退到默认计划并禁用
			System.err.println("[PixivCrawler-Web] 配置里的定时计划无效 (" + cron + "): "
					+ e.getMessage() + ", 已禁用定时任务并改用默认 " + DEFAULT_CRON);
			this.cron = DEFAULT_CRON;
			this.expression = CronPlan.parse(DEFAULT_CRON);
			this.enabled = false;
		}
	}

	/** 进程启动后调用: 若上次是启用状态, 继续按计划执行 */
	public void start() {
		synchronized (lock) {
			scheduleNextLocked();
			if (enabled && nextRunAt > 0) {
				System.out.println("[PixivCrawler-Web] 定时任务已启用: " + cron
						+ ", 下次执行 " + format(nextRunAt));
			}
		}
	}

	public JSONObject status() {
		long next = nextRunAt;
		long last = lastRunAt;
		return new JSONObject()
				.fluentPut("enabled", enabled)
				.fluentPut("cron", cron)
				.fluentPut("nextRunAt", next > 0 ? next : null)
				.fluentPut("nextRunText", next > 0 ? format(next) : "")
				.fluentPut("lastRunAt", last > 0 ? last : null)
				.fluentPut("lastRunText", last > 0 ? format(last) : "")
				.fluentPut("lastResult", lastResult)
				.fluentPut("crawlerState", crawlService.getState().name());
	}

	/**
	 * 保存并立即生效。cron 非法时抛 IllegalArgumentException, 原有计划保持不变。
	 */
	public JSONObject update(boolean enabled, String cronText) {
		String newCron = cronText == null || cronText.trim().isEmpty() ? DEFAULT_CRON : cronText.trim();
		CronPlan parsed = CronPlan.parse(newCron);   // 先校验再改状态
		if (enabled && parsed.nextAfter(System.currentTimeMillis()) < 0) {
			throw new IllegalArgumentException("该定时计划一年内不会触发, 请检查日 / 月 / 周字段");
		}
		synchronized (lock) {
			this.enabled = enabled;
			this.cron = newCron;
			this.expression = parsed;
			if (enabled) this.lastResult = "";
			config.setValue("schedule.enabled", enabled);
			config.setValue("schedule.cron", newCron);
			config.Save();
			scheduleNextLocked();
			System.out.println("[PixivCrawler-Web] 定时任务" + (enabled ? "已启用: " + newCron
					+ ", 下次执行 " + format(nextRunAt) : "已禁用"));
		}
		crawlService.broadcastEvent("schedule", status());
		return status();
	}

	private void fireScheduled() {
		synchronized (lock) {
			pending = null;
			nextRunAt = -1;
		}
		lastRunAt = System.currentTimeMillis();
		String result;
		try {
			CrawlManager.State state = crawlService.getState();
			if (state == CrawlManager.State.RUNNING || state == CrawlManager.State.STOPPING) {
				result = "爬虫正在运行, 已跳过本次定时任务";
				log("warn", "⏱ " + result);
			} else {
				String cookie = config.getString("pixiv.phpsessid").trim();
				if (cookie.isEmpty() || cookie.contains("YOUR-PHPSESSID-HERE")) {
					result = "未登录 Pixiv, 定时任务未执行";
					log("error", "⏱ " + result);
				} else {
					boolean started = crawlService.start(cookie,
							config.getString("proxy.host"), config.getString("proxy.port"));
					result = started ? "已按定时任务启动爬取"
							: "启动失败 (爬虫状态: " + crawlService.getState().name() + ")";
					log(started ? "info" : "warn", "⏱ 定时任务触发: " + result);
				}
			}
		} catch (Exception e) {
			result = "定时任务执行异常: " + e.getMessage();
			log("error", "⏱ " + result);
		}
		lastResult = result;
		synchronized (lock) {
			scheduleNextLocked();
		}
		crawlService.broadcastEvent("schedule", status());
	}

	/** 调用方必须持有 lock */
	private void scheduleNextLocked() {
		if (pending != null) {
			pending.cancel(false);
			pending = null;
		}
		nextRunAt = -1;
		if (!enabled || expression == null) return;
		long next = expression.nextAfter(System.currentTimeMillis());
		if (next < 0) return;
		nextRunAt = next;
		long delay = Math.max(0, next - System.currentTimeMillis());
		pending = executor.schedule(this::fireScheduled, delay, TimeUnit.MILLISECONDS);
	}

	private void log(String level, String message) {
		crawlService.broadcastEvent("log", new JSONObject()
				.fluentPut("level", level)
				.fluentPut("message", message));
	}

	private static String format(long millis) {
		return TIME_FMT.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()));
	}

	@Override
	public void close() {
		synchronized (lock) {
			if (pending != null) {
				pending.cancel(false);
				pending = null;
			}
			nextRunAt = -1;
		}
		executor.shutdownNow();
	}
}
