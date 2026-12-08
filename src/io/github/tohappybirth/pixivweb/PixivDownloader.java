package io.github.tohappybirth.pixivweb;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.ImageOutputStream;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;

import java.awt.image.BufferedImage;

import org.w3c.dom.Node;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import org.jsoup.Connection;
import org.jsoup.Connection.Method;
import org.jsoup.Connection.Response;
import org.jsoup.HttpStatusException;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

/**
 * Pixiv 爬虫核心 (适配 2026 版 Next.js 页面)。
 *
 * 旧版依赖 CSS 选择器 (#wrapper / section.ranking-item / #meta-preload-data) 已全部失效,
 * 现改为解析页面内嵌的 <script id="__NEXT_DATA__"> JSON:
 *   - 排行榜: props.pageProps.assign.contents[]  (含 illust_id / illust_page_count)
 *             props.pageProps.assign.next        (下一页页码, 无则说明到底了)
 *   - 作品详情: 走官方 JSON 接口 /ajax/illust/{id} (含 urls.original / pageCount)
 *
 * 下载全程流式写盘, 不把图片读进堆内存。
 */
public class PixivDownloader {

	private final Map<String, String> cookies = new HashMap<>();
	private volatile Boolean ffmpegAvailable;   // null = 还没探测过
	private final AppConfig config;
	private final ArtworkDatabase db;
	private String jarpath;
	private String mode = "default";
	private CrawlObserver listener;
	private volatile boolean cancelled;

	private String proxyHost;
	private int proxyPort;

	/** 每下载一张图片后的间隔, 3 秒, 降低被 Pixiv 判定为异常流量的概率 */
	private static final long DOWNLOAD_INTERVAL_MS = 3000;

	private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
			+ "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";
	private static final String PIXIV = "https://www.pixiv.net";
	/** 起始页配置为空时使用的默认排行榜地址 */
	public static final String DEFAULT_START_URL = PIXIV + "/ranking.php?mode=male";
	private static final int TIMEOUT_MS = 20000;

	public PixivDownloader(AppConfig config, ArtworkDatabase db) {
		this.config = config;
		this.db = db;
	}

	public void setJarPath(String path) { this.jarpath = path; }
	public void setEventListener(CrawlObserver l) { this.listener = l; }

	/** 本轮的保存分类目录名 (mode), 图片存到 <storage.savePath>/<mode>/ */
	public void setMode(String mode) {
		this.mode = sanitizeMode(mode);
	}

	/** mode 只允许字母数字下划线中划线, 防止路径穿越 */
	public static String sanitizeMode(String mode) {
		if (mode == null) return "default";
		String m = mode.trim().replaceAll("[^A-Za-z0-9_-]", "");
		return m.isEmpty() ? "default" : m;
	}

	/** 从排行榜 URL 的 mode 参数推断分类目录名, 如 ranking.php?mode=daily → daily */
	public static String modeFromUrl(String url) {
		java.util.regex.Matcher m = java.util.regex.Pattern
				.compile("[?&]mode=([A-Za-z0-9_-]+)").matcher(url == null ? "" : url);
		return m.find() ? sanitizeMode(m.group(1)) : "default";
	}

	public void setProxy(String host, int port) {
		// 容器内 127.0.0.1/localhost 指向容器自身, 归一化为宿主机别名
		this.proxyHost = PixivAccountClient.normalizeProxyHost(host);
		this.proxyPort = port;
	}

	public void addCookie(String key, String value) {
		synchronized (cookies) {
			cookies.put(key, value);
		}
	}

	public void cancel() {
		this.cancelled = true;
		log("info", "收到取消信号, 当前任务将在下一个检查点退出.");
	}

	// ================= 主循环 =================

	public void run(String startpage) {
		String url = startpage;
		while (!cancelled) {
			String next;
			try {
				next = resolveListPage(url);
			} catch (CrawlFinishedException e) {
				fireFinished(e.getMessage());
				return;
			} catch (Exception e) {
				fireError("list-page", "列表页处理异常: " + e.getMessage(), e);
				return;
			}
			if (next == null || next.isBlank()) {
				// 取消时 resolveListPage 也返回 null, 不能误报成"已爬完"
				fireFinished(cancelled ? "用户取消" : "已到达最后一页, 榜单爬取完毕");
				return;
			}
			if (next.equals(url)) {
				// 某些页面会忽略分页参数, 此时 next 恒等于当前页, 必须停下来避免死循环
				fireFinished("下一页地址没有变化, 为避免死循环已停止");
				return;
			}
			url = next;
			log("info", "进入下一页: " + url);
		}
		fireFinished("用户取消");
	}

	// ================= 请求基础设施 =================

	private Connection connect(String url) {
		Connection c = Jsoup.connect(url)
				.cookies(snapshotCookies())
				.timeout(TIMEOUT_MS)
				// Pixiv 所有接口 (含 ajax) 都校验 Referer, 缺少会被 404/403
				.referrer(PIXIV + "/")
				.header("Accept-Language", "zh-CN,zh;q=0.9")
				.userAgent(UA);
		if (proxyHost != null && !proxyHost.isBlank() && proxyPort > 0) {
			c.proxy(proxyHost, proxyPort);
		}
		return c;
	}

	private Map<String, String> snapshotCookies() {
		Map<String, String> copy = new HashMap<>();
		synchronized (cookies) { copy.putAll(cookies); }
		return copy;
	}

	/** 带取消检查的重试循环。返回最终结果，或在取消后返回 null。 */
	private Response getWithRetry(String url) throws IOException {
		int attempts = 0;
		while (!cancelled) {
			attempts++;
			try {
				return connect(url).method(Method.GET)
						.ignoreHttpErrors(true)
						.ignoreContentType(true)   // ajax 接口返回 application/json
						.execute();
			} catch (SocketTimeoutException e) {
				log("warn", "请求超时, 重试 (" + attempts + ") - " + url);
			} catch (SSLHandshakeException e) {
				log("warn", "SSL 握手失败, 重试 (" + attempts + ")");
			} catch (SSLException e) {
				log("warn", "SSL 连接关闭, 重试 (" + attempts + ")");
			} catch (ConnectException e) {
				log("error", "连接被拒绝, 检查代理是否可用 - " + url);
				throw e;
			} catch (SocketException e) {
				log("warn", "Socket 异常, 重试 (" + attempts + ")");
			}
			if (attempts >= 3) {
				throw new IOException("重试 " + attempts + " 次仍失败: " + url);
			}
		}
		return null;
	}

	// ================= 列表页 =================

	public String resolveListPage(String url) throws IOException {
		fireListPageStart(url);
		Response res = getWithRetry(url);
		if (res == null) return null; // 被取消

		int status = res.statusCode();
		if (status != 200) {
			String hint = (status == 502 || status == 503 || status == 504)
					? " —— 代理网关错误, 代理节点连不上 Pixiv, 请更换节点 (可在设置里点『网络自检』)"
					: "";
			// 不消费 body 就必须显式关闭响应流, 否则 HttpURLConnection 的 socket 会一直挂到 GC
			closeResponseQuietly(res);
			throw new CrawlFinishedException("排行榜页返回 HTTP " + status + hint);
		}

		Document doc;
		try {
			doc = res.parse();
		} catch (IOException e) {
			throw new CrawlFinishedException("解析排行榜页失败: " + e.getMessage());
		}

		JSONObject pp = extractPageProps(doc);
		if (pp == null) {
			throw new CrawlFinishedException(
					"页面不是 Pixiv 新版结构 (缺少 __NEXT_DATA__), 可能被代理返回了非 Pixiv 内容。");
		}
		if (!pp.getBooleanValue("isLoggedIn")) {
			throw new CrawlFinishedException(
					"Pixiv 返回未登录状态 (isLoggedIn=false) —— PHPSESSID 无效或已过期, 请重新登录后复制。");
		}

		JSONObject assign = pp.getJSONObject("assign");
		if (assign == null) {
			throw new CrawlFinishedException(
					"排行榜页缺少 assign 数据, 可能不是排行榜页面 (当前起始页配置有误)。");
		}

		JSONArray contents = assign.getJSONArray("contents");
		if (contents == null || contents.isEmpty()) {
			throw new CrawlFinishedException("排行榜 contents 为空, 榜单可能已全部爬完。");
		}

		int count = 0;
		for (int i = 0; i < contents.size(); i++) {
			if (cancelled) break;
			JSONObject item = contents.getJSONObject(i);
			String dataid = item.getString("illust_id");
			if (dataid == null || dataid.isBlank()) continue;
			count++;
			resolveImagePage(PIXIV + "/artworks/" + dataid, dataid);
		}

		// 下一页: assign.next 是页码 (int), 不是 URL
		Integer nextPage = assign.getInteger("next");
		String nextUrl = null;
		if (nextPage != null && nextPage > 0) {
			nextUrl = withPageParam(url, nextPage);
		}

		fireListPageEnd(url, count, nextUrl);
		return nextUrl;
	}

	/** 把 URL 里的 p 参数替换成指定页码 */
	private static String withPageParam(String url, int page) {
		String base = url.split("#")[0];
		String[] parts = base.split("\\?", 2);
		String path = parts[0];
		String query = parts.length > 1 ? parts[1] : "";
		StringBuilder sb = new StringBuilder();
		if (!query.isEmpty()) {
			for (String kv : query.split("&")) {
				if (kv.isEmpty()) continue;
				int eq = kv.indexOf('=');
				String k = eq > 0 ? kv.substring(0, eq) : kv;
				if ("p".equals(k)) continue; // 丢弃旧的分页参数
				if (sb.length() > 0) sb.append('&');
				sb.append(kv);
			}
		}
		if (sb.length() > 0) sb.append('&');
		sb.append("p=").append(page);
		return path + "?" + sb;
	}

	/** 从页面中取出 props.pageProps, 取不到返回 null */
	private static JSONObject extractPageProps(Document doc) {
		Element script = doc.selectFirst("script#__NEXT_DATA__");
		if (script == null) return null;
		String json = script.data();
		if (json == null || json.isBlank()) return null;
		try {
			JSONObject root = JSON.parseObject(json);
			if (root == null) return null;
			JSONObject props = root.getJSONObject("props");
			if (props == null) return null;
			return props.getJSONObject("pageProps");
		} catch (Exception e) {
			return null;
		}
	}

	// ================= 作品详情 & 下载 =================

	public void resolveImagePage(String pageUrl, String dataid) {
		try {
			int amount = db.getPageCount(Integer.parseInt(dataid));
			if (amount != 0) {
				log("info", "artwork " + dataid + " 已下载过 (" + amount + " 页), 跳过");
				return;
			}
		} catch (Exception e) {
			fireError("db", "数据库查询失败: " + e.getMessage(), e);
			return;
		}

		fireArtworkStart(dataid, pageUrl);

		// 官方 JSON 接口, 比解析详情页 HTML 稳定
		Response res;
		try {
			res = getWithRetry(PIXIV + "/ajax/illust/" + dataid);
		} catch (IOException e) {
			fireError("artwork", "详情接口请求失败: " + dataid + " - " + e.getMessage(), e);
			return;
		}
		if (res == null) return;

		if (res.statusCode() != 200) {
			int status = res.statusCode();
			closeResponseQuietly(res);
			fireError("artwork", "详情接口 HTTP " + status + " - " + dataid, null);
			return;
		}

		JSONObject obj;
		try {
			obj = JSON.parseObject(res.body());
		} catch (Exception e) {
			fireError("artwork", "详情接口返回非 JSON - " + dataid, e);
			return;
		}
		if (obj == null || obj.getBooleanValue("error")) {
			String msg = obj == null ? "空响应" : obj.getString("message");
			fireError("artwork", "详情接口返回错误: " + dataid + " - " + msg, null);
			return;
		}

		JSONObject body = obj.getJSONObject("body");
		if (body == null) {
			fireError("artwork", "详情接口缺少 body - " + dataid, null);
			return;
		}

		// illustType=2 是动图 (うごイラ): 原图地址只是封面, 真正的帧序列在 ugoira_meta 的 zip 里
		if (body.getIntValue("illustType") == 2) {
			handleUgoira(dataid);
			return;
		}

		int pagecount = body.getIntValue("pageCount");
		JSONObject urls = body.getJSONObject("urls");
		String p0url = urls == null ? null : urls.getString("original");
		if (p0url == null || p0url.isBlank()) {
			fireError("artwork", "未取到原图地址 - " + dataid, null);
			return;
		}

		int downloaded = 0;
		for (int i = 0; i < pagecount; i++) {
			if (cancelled) break;
			String imgurl = (i == 0) ? p0url : p0url.replace("_p0.", "_p" + i + ".");
			String filename = imgurl.substring(imgurl.lastIndexOf('/') + 1);
			Path saved = downloadOneImage(imgurl, filename, dataid);
			if (saved != null) downloaded++;
			// 每张图之间固定间隔 3s, 降低被风控的概率
			sleepInterruptible(DOWNLOAD_INTERVAL_MS);
		}

		// 只有整份作品全部落盘才写入去重库, 否则缺失的页以后不会再补
		if (!cancelled && downloaded == pagecount) {
			try {
				db.save(Integer.parseInt(dataid), pagecount);
			} catch (Exception e) {
				log("warn", "写入数据库失败: " + dataid);
			}
		}
		fireArtworkEnd(dataid, pagecount);
		log("info", "artwork " + dataid + (downloaded == pagecount ? " 完成" : " 未完成 (取消或有页下载失败)")
				+ ", 已下载 " + downloaded + "/" + pagecount + " 页");
	}

	/**
	 * 处理动图 (うごイラ)。
	 *
	 * pixiv 的动图不是视频, 而是把逐帧图片按 delay 打进一个 zip;
	 * 这里下载 zip → 按 ugoira_meta 里的帧顺序合成动图 GIF, 以 {dataid}_ugoira.gif 落盘,
	 * 之后 web 端就能像普通 GIF 一样列表预览/弹窗播放。
	 */
	private void handleUgoira(String dataid) {
		log("info", "检测到动图 (ugoira) " + dataid + ", 转码保存");

		Response res;
		try {
			res = getWithRetry(PIXIV + "/ajax/illust/" + dataid + "/ugoira_meta");
		} catch (IOException e) {
			fireError("ugoira", "动图信息请求失败: " + dataid + " - " + e.getMessage(), e);
			return;
		}
		if (res == null) return;
		if (res.statusCode() != 200) {
			int status = res.statusCode();
			closeResponseQuietly(res);
			fireError("ugoira", "动图信息 HTTP " + status + " - " + dataid, null);
			return;
		}

		JSONObject obj;
		try {
			obj = JSON.parseObject(res.body());
		} catch (Exception e) {
			fireError("ugoira", "动图信息返回非 JSON - " + dataid, e);
			return;
		}
		JSONObject body = obj == null ? null : obj.getJSONObject("body");
		JSONArray frames = body == null ? null : body.getJSONArray("frames");
		String zipUrl = body == null ? null : body.getString("src");
		if (zipUrl == null || zipUrl.isEmpty()) {
			zipUrl = body == null ? null : body.getString("originalSrc");
		}
		if (zipUrl == null || zipUrl.isEmpty() || frames == null || frames.isEmpty()) {
			fireError("ugoira", "动图信息缺少帧数据 - " + dataid, null);
			return;
		}

		// 帧包 (600x600) 通常几 MB, 直接读进内存比落临时文件再解压简单。
		// 代理慢时整体读完可能要几十秒, 单独放宽超时并重试
		byte[] zip = null;
		for (int attempt = 1; attempt <= 3 && !cancelled; attempt++) {
			try {
				Response zr = connect(zipUrl)
						.method(Method.GET)
						.ignoreContentType(true)
						.ignoreHttpErrors(true)
						.maxBodySize(64 * 1024 * 1024)
						.timeout(120000)
						.referrer(PIXIV + "/artworks/" + dataid)
						.execute();
				if (zr.statusCode() != 200) {
					int status = zr.statusCode();
					closeResponseQuietly(zr);
					fireError("ugoira", "帧包 HTTP " + status + " - " + dataid, null);
					return;
				}
				zip = zr.bodyAsBytes();
				break;
			} catch (IOException e) {
				log("warn", "帧包下载失败 (" + attempt + "/3) " + dataid + ": " + e.getMessage());
				sleepInterruptible(2000);
			}
		}
		if (zip == null) {
			fireError("ugoira", "帧包下载失败 - " + dataid, null);
			return;
		}
		if (zip.length == 0) {
			fireError("ugoira", "帧包为空 - " + dataid, null);
			return;
		}

		Map<String, byte[]> entries = new HashMap<>();
		try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(zip))) {
			ZipEntry ze;
			byte[] buf = new byte[8192];
			while ((ze = zin.getNextEntry()) != null) {
				if (cancelled) return;
				if (ze.isDirectory()) continue;
				ByteArrayOutputStream bo = new ByteArrayOutputStream();
				int n;
				while ((n = zin.read(buf)) != -1) bo.write(buf, 0, n);
				// zip 里可能是子目录, 帧表里只写文件名
				entries.put(new File(ze.getName()).getName(), bo.toByteArray());
			}
		} catch (IOException e) {
			fireError("ugoira", "帧包解压失败: " + dataid + " - " + e.getMessage(), e);
			return;
		}

		File dir;
		try {
			String saveDir = config.getString("storage.savePath").replace("%HERE%",
					jarpath.endsWith("/") ? jarpath.substring(0, jarpath.length() - 1) : jarpath);
			dir = FileTools.ensureDirectory(new File(saveDir, mode).getPath());
		} catch (Exception e) {
			fireError("fs", "创建目录失败: " + dataid, e);
			return;
		}

		// 优先用 ffmpeg 转 webm (体积/画质都远好于 GIF), 没有 ffmpeg 或失败时回退 GIF
		File target;
		long bytes;
		if (hasFfmpeg()) {
			File webm = new File(dir, dataid + "_ugoira.webm");
			try {
				bytes = writeUgoiraWebm(entries, frames, webm);
				target = webm;
			} catch (Exception e) {
				log("warn", "ffmpeg 转 webm 失败, 回退 GIF: " + dataid + " - " + e.getMessage());
				File gif = new File(dir, dataid + "_ugoira.gif");
				try {
					bytes = writeAnimatedGif(entries, frames, gif);
					target = gif;
				} catch (Exception e2) {
					fireError("ugoira", "动图转码失败: " + dataid + " - " + e2.getMessage(), e2);
					return;
				}
			}
		} else {
			File gif = new File(dir, dataid + "_ugoira.gif");
			try {
				bytes = writeAnimatedGif(entries, frames, gif);
				target = gif;
			} catch (Exception e) {
				fireError("ugoira", "动图转 GIF 失败: " + dataid + " - " + e.getMessage(), e);
				return;
			}
		}
		if (cancelled) return;

		fireFileDownloaded(dataid, target.getName(), mode, target.toPath(), bytes);
		log("info", "动图转码完成 " + target.getName() + " (" + frames.size() + " 帧, " + bytes + " bytes)");
		try {
			db.save(Integer.parseInt(dataid), 1);
		} catch (Exception e) {
			log("warn", "写入数据库失败: " + dataid);
		}
		fireArtworkEnd(dataid, 1);
	}

	/**
	 * 按帧表顺序把 zip 里的图片逐帧写成动图 GIF。
	 * 逐帧 writeToSequence, 不把全部帧解码后的位图同时留在内存里。
	 *
	 * @return 生成的 GIF 字节数
	 */
	private long writeAnimatedGif(Map<String, byte[]> entries, JSONArray frames, File target) throws IOException {
		Iterator<ImageWriter> it = ImageIO.getImageWritersByFormatName("gif");
		if (!it.hasNext()) throw new IOException("当前 JRE 不支持 GIF 编码");

		ImageWriter writer = it.next();
		File tmp = new File(target.getParentFile(), target.getName() + ".part");
		int written = 0;
		try (ImageOutputStream out = ImageIO.createImageOutputStream(tmp)) {
			writer.setOutput(out);
			ImageWriteParam param = writer.getDefaultWriteParam();
			writer.prepareWriteSequence(null);
			for (int i = 0; i < frames.size(); i++) {
				if (cancelled) break;
				JSONObject frame = frames.getJSONObject(i);
				if (frame == null) continue;
				byte[] data = entries.get(frame.getString("file"));
				if (data == null) continue;

				BufferedImage img = ImageIO.read(new ByteArrayInputStream(data));
				if (img == null) continue;

				// delay 单位是毫秒, GIF 是 1/100 秒; 小于 2 会被浏览器当成 10
				int delay = Math.max(2, Math.round(frame.getIntValue("delay") / 10f));
				IIOMetadata meta = writer.getDefaultImageMetadata(new ImageTypeSpecifier(img), param);
				String format = meta.getNativeMetadataFormatName();
				IIOMetadataNode root = (IIOMetadataNode) meta.getAsTree(format);
				IIOMetadataNode gce = findNode(root, "GraphicControlExtension");
				if (gce != null) {
					gce.setAttribute("disposalMethod", "none");
					gce.setAttribute("userInputFlag", "FALSE");
					gce.setAttribute("transparentColorFlag", "FALSE");
					gce.setAttribute("delayTime", String.valueOf(delay));
					gce.setAttribute("transparentColorIndex", "0");
					meta.setFromTree(format, root);
				}
				writer.writeToSequence(new IIOImage(img, null, meta), param);
				written++;
			}
			writer.endWriteSequence();
		} finally {
			writer.dispose();
		}

		if (written == 0) {
			Files.deleteIfExists(tmp.toPath());
			throw new IOException("没有可用的帧");
		}
		Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
		return target.length();
	}

	/** ffmpeg 是否可用 (只探测一次) */
	private boolean hasFfmpeg() {
		Boolean cached = ffmpegAvailable;
		if (cached != null) return cached;
		synchronized (this) {
			if (ffmpegAvailable == null) {
				boolean ok = false;
				try {
					Process p = new ProcessBuilder("ffmpeg", "-version")
							.redirectErrorStream(true)
							.redirectOutput(new File("/dev/null"))
							.start();
					ok = p.waitFor() == 0;
				} catch (Exception e) {
					ok = false;
				}
				ffmpegAvailable = ok;
				log("info", ok ? "检测到 ffmpeg, 动图将转成 webm" : "未检测到 ffmpeg, 动图回退为 GIF");
			}
			return ffmpegAvailable;
		}
	}

	/**
	 * 用 ffmpeg 把帧序列编码成 webm (VP9)。
	 *
	 * 帧之间有各自的延时, 所以走 concat 分离器 + 每帧 duration, 而不是固定帧率;
	 * 编码参数偏向速度 (realtime/cpu-used 8), 600x600 的几十帧通常十几秒内结束。
	 *
	 * @return 生成的 webm 字节数
	 */
	private long writeUgoiraWebm(Map<String, byte[]> entries, JSONArray frames, File target)
			throws IOException, InterruptedException {
		Path tmpDir = Files.createTempDirectory("ugoira-");
		try {
			List<String> lines = new ArrayList<>();
			String lastEntry = null;
			for (int i = 0; i < frames.size(); i++) {
				if (cancelled) throw new IOException("已取消");
				JSONObject frame = frames.getJSONObject(i);
				if (frame == null) continue;
				String name = frame.getString("file");
				byte[] data = entries.get(name);
				if (data == null) continue;

				String ext = name.lastIndexOf('.') > 0 ? name.substring(name.lastIndexOf('.')) : ".jpg";
				File frameFile = tmpDir.resolve(String.format("%06d%s", i, ext)).toFile();
				Files.write(frameFile.toPath(), data);

				String entry = "file '" + frameFile.getAbsolutePath() + "'";
				lines.add(entry);
				// delay 是毫秒
				double seconds = Math.max(0.02, frame.getIntValue("delay") / 1000.0);
				lines.add("duration " + String.format(Locale.ROOT, "%.3f", seconds));
				lastEntry = entry;
			}
			if (lastEntry == null) throw new IOException("没有可用的帧");
			// concat 需要再写一次最后一帧, 否则最后一帧的 duration 不生效
			lines.add(lastEntry);

			File list = tmpDir.resolve("list.txt").toFile();
			Files.write(list.toPath(), lines, StandardCharsets.UTF_8);

			File tmpOut = new File(target.getParentFile(), target.getName() + ".part");
			List<String> cmd = Arrays.asList(
					"ffmpeg", "-y",
					"-f", "concat", "-safe", "0", "-i", list.getAbsolutePath(),
					"-c:v", "libvpx-vp9", "-crf", "32", "-b:v", "0",
					"-deadline", "realtime", "-cpu-used", "8", "-row-mt", "1",
					"-pix_fmt", "yuv420p", "-an",
					// 临时文件名是 *.part, 必须显式指定容器格式, 否则 ffmpeg 无法判断输出格式
					"-f", "webm",
					tmpOut.getAbsolutePath());

			String logTail = runProcess(cmd, 300_000L);
			if (!tmpOut.exists() || tmpOut.length() == 0) {
				Files.deleteIfExists(tmpOut.toPath());
				throw new IOException("ffmpeg 未生成文件: " + logTail);
			}
			Files.move(tmpOut.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
			return target.length();
		} finally {
			deleteRecursively(tmpDir);
		}
	}

	/** 运行外部命令, 返回输出末尾若干字符用于报错 */
	private String runProcess(List<String> cmd, long timeoutMs) throws IOException, InterruptedException {
		Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
		StringBuilder tailBuf = new StringBuilder();
		long deadline = System.currentTimeMillis() + timeoutMs;
		try (BufferedReader reader = new BufferedReader(
				new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
			String line;
			while ((line = reader.readLine()) != null) {
				tailBuf.append(line).append('\n');
				if (tailBuf.length() > 4000) tailBuf.delete(0, tailBuf.length() - 4000);
				if (cancelled || System.currentTimeMillis() > deadline) {
					p.destroy();
					break;
				}
			}
		}
		int code = p.waitFor();
		if (cancelled) throw new IOException("已取消");
		if (System.currentTimeMillis() > deadline) throw new IOException("ffmpeg 超时");
		if (code != 0) throw new IOException("ffmpeg 退出码 " + code + ": " + tailBuf);
		return tailBuf.toString();
	}

	private static void deleteRecursively(Path dir) {
		try (Stream<Path> walk = Files.walk(dir)) {
			walk.sorted(Comparator.reverseOrder()).forEach(p -> {
				try { Files.deleteIfExists(p); } catch (IOException ignore) {}
			});
		} catch (Exception ignore) {
			// 临时目录清理失败不影响结果
		}
	}

	private static IIOMetadataNode findNode(IIOMetadataNode root, String name) {
		for (int i = 0; i < root.getLength(); i++) {
			Node node = root.item(i);
			if (!(node instanceof IIOMetadataNode)) continue;
			IIOMetadataNode el = (IIOMetadataNode) node;
			if (name.equalsIgnoreCase(el.getNodeName())) return el;
			IIOMetadataNode found = findNode(el, name);
			if (found != null) return found;
		}
		return null;
	}

	/**
	 * 流式下载单张图片, 失败时尝试 jpg→png→gif 后缀. 失败返回 null.
	 *
	 * 先写 <文件名>.part 再原子改名, 避免半张图以正式文件名留在目录里被列表/缩略图当成正常图片;
	 * 也不再预先删除已存在的好图。
	 */
	private Path downloadOneImage(String imgurl, String filename, String dataid) {
		File target;
		try {
			String saveDir = config.getString("storage.savePath").replace("%HERE%",
					jarpath.endsWith("/") ? jarpath.substring(0, jarpath.length() - 1) : jarpath);
			// 按 mode 分类存放: Crawled/<mode>/xxx.jpg
			target = new File(FileTools.ensureDirectory(new File(saveDir, mode).getPath()), filename);
		} catch (Exception e) {
			fireError("fs", "创建目录失败: " + filename, e);
			return null;
		}
		File tmp = new File(target.getParentFile(), filename + ".part");

		String currentUrl = imgurl;
		String[] exts = {".jpg", ".png", ".gif"};
		int tryExt = 0;
		int attempts = 0;

		while (!cancelled && attempts < 6) {
			attempts++;
			BufferedInputStream in = null;
			BufferedOutputStream out = null;
			boolean success = false;
			try {
				Connection c = connect(currentUrl)
						.method(Method.GET)
						.ignoreContentType(true)
						.ignoreHttpErrors(true)
						.maxBodySize(Integer.MAX_VALUE)
						.referrer(PIXIV + "/artworks/" + dataid);
				Response resimg = c.execute();

				if (resimg.statusCode() != 200) {
					// 不关闭 bodyStream 会泄漏连接, 长时间运行后请求无故超时
					closeQuietly(resimg.bodyStream());
					// 换后缀重试 (jpg → png → gif)
					if (tryExt < exts.length - 1) {
						String nextExt = exts[++tryExt];
						currentUrl = imgurl.replaceAll("\\.[A-Za-z0-9]+$", nextExt);
						log("warn", "HTTP " + resimg.statusCode() + ", 换后缀重试: " + nextExt);
						continue;
					}
					fireError("download", "HTTP " + resimg.statusCode() + " - " + currentUrl, null);
					return null;
				}

				in = new BufferedInputStream(resimg.bodyStream());
				out = new BufferedOutputStream(new FileOutputStream(tmp));
				byte[] buf = new byte[8192];
				long total = 0;
				int n;
				while ((n = in.read(buf)) != -1) {
					if (cancelled) break;   // 下载中途也能响应停止
					out.write(buf, 0, n);
					total += n;
				}
				if (cancelled) return null;

				out.flush();
				closeQuietly(out); out = null;
				closeQuietly(in); in = null;

				// 落盘完成后再原子改名, 目录内移动是原子的
				Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
				success = true;
				fireFileDownloaded(dataid, filename, mode, target.toPath(), total);
				log("info", "下载完成 " + filename + " (" + total + " bytes)");
				return target.toPath();
			} catch (IOException e) {
				log("warn", "下载异常重试 " + filename + ": " + e.getMessage() + " (" + attempts + ")");
			} finally {
				closeQuietly(in);
				closeQuietly(out);
				if (!success && tmp.exists()) {
					if (!tmp.delete()) tmp.deleteOnExit();
				}
			}
		}
		return null;
	}

	private static void closeQuietly(Closeable c) {
		if (c == null) return;
		try { c.close(); } catch (Exception ignore) {}
	}

	/** 没读 body 的响应必须显式关闭响应流, 否则连接会泄漏到 GC */
	private static void closeResponseQuietly(Response res) {
		if (res == null) return;
		try {
			closeQuietly(res.bodyStream());
		} catch (Exception ignore) {
			// bodyStream 已被消费/关闭时可能抛异常, 忽略
		}
	}

	/** 可被 cancel() 立刻打断的 sleep */
	private void sleepInterruptible(long ms) {
		long deadline = System.currentTimeMillis() + ms;
		while (!cancelled && System.currentTimeMillis() < deadline) {
			try {
				Thread.sleep(Math.min(100, Math.max(1, deadline - System.currentTimeMillis())));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return;
			}
		}
	}

	// ================= 事件转发 =================

	private void log(String level, String msg) {
		System.out.println("[" + level.toUpperCase() + "] " + msg);
		if (listener != null) listener.onLog(level, msg);
	}

	private void fireListPageStart(String url) { if (listener != null) listener.onListPageStart(url); }
	private void fireListPageEnd(String url, int n, String next) { if (listener != null) listener.onListPageEnd(url, n, next); }
	private void fireArtworkStart(String id, String u) { if (listener != null) listener.onArtworkStart(id, u); }
	private void fireFileDownloaded(String id, String fn, String mode, Path saved, long bytes) {
		if (listener != null) listener.onFileDownloaded(id, fn, mode, saved, bytes);
	}
	private void fireArtworkEnd(String id, int pages) { if (listener != null) listener.onArtworkEnd(id, pages); }
	private void fireError(String stage, String msg, Throwable t) {
		System.err.println("[ERROR][" + stage + "] " + msg);
		if (t != null) t.printStackTrace(System.err);
		if (listener != null) listener.onError(stage, msg, t);
	}
	private void fireFinished(String reason) {
		log("info", "爬取结束: " + reason);
		if (listener != null) listener.onFinished(reason);
	}

	/** 业务性终止 (结构不符/未登录/爬完), 由 CrawlManager 捕获后转 finished 事件 */
	public static class CrawlFinishedException extends RuntimeException {
		public CrawlFinishedException(String msg) { super(msg); }
	}
}
