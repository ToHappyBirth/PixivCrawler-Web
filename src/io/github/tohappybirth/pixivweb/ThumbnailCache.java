package io.github.tohappybirth.pixivweb;

import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Iterator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * 缩略图生成 + 磁盘缓存。
 *
 * 列表页直接用原图会让浏览器同时解码上百张大图, 内存和绘制都会爆掉 (滚动卡顿的主因),
 * 因此列表用缩略图, 只有预览弹窗才加载原图。
 *
 * 读取时按"总像素"计算采样步长, 避免细长图 (如 1200x9000) 退化成全尺寸解码。
 * 同一张图并发请求时按文件加锁, 只解码一次。
 * 缓存位置: <saveDir>/.thumbs/<mode>/<文件名>.jpg
 */
public class ThumbnailCache {

	private final Path saveRoot;
	private final Path cacheRoot;
	private final int maxWidth;
	private final int maxHeight;
	/** 限制全局同时生成缩略图的数量, 避免首屏 100 张把 CPU/内存打满 */
	private final Semaphore slots = new Semaphore(2);
	/** 每个缓存文件一把锁, 防止同一张图被并发重复解码 */
	private final ConcurrentHashMap<String, Object> fileLocks = new ConcurrentHashMap<>();
	/** 锁对象数量上限: 锁只是避免重复解码的优化, 超过后清空即可 (最坏让个别图多生成一次) */
	private static final int MAX_FILE_LOCKS = 2048;

	public ThumbnailCache(String saveDir, int maxWidth) {
		this.saveRoot = new File(saveDir).toPath().toAbsolutePath().normalize();
		this.cacheRoot = saveRoot.resolve(".thumbs");
		this.maxWidth = maxWidth;
		this.maxHeight = maxWidth * 2;
		// 清理上次进程被强制终止时留下的 .tmp 缩略图半成品
		cleanupLeftoverTemps();
	}

	/** 启动时清理缓存目录里的 .tmp 半成品 (写缩略图过程中被 kill 会残留) */
	private void cleanupLeftoverTemps() {
		if (!Files.isDirectory(cacheRoot)) return;
		int removed = 0;
		try (java.util.stream.Stream<Path> walk = Files.walk(cacheRoot)) {
			java.util.Iterator<Path> it = walk.iterator();
			while (it.hasNext()) {
				Path p = it.next();
				if (!Files.isRegularFile(p) || !p.getFileName().toString().endsWith(".tmp")) continue;
				try {
					Files.deleteIfExists(p);
					removed++;
				} catch (IOException ignore) {
					// 个别文件删不掉不影响启动
				}
			}
		} catch (Exception e) {
			// Files.walk 遇到无权限目录会抛 UncheckedIOException, 不能让它影响启动
			System.err.println("[ThumbnailCache] 扫描残留缩略图临时文件失败: " + e.getMessage());
		}
		if (removed > 0) {
			System.out.println("[ThumbnailCache] 已清理残留缩略图临时文件 " + removed + " 个");
		}
	}

	/** 返回缩略图文件 (必要时生成); 无法解码时返回 null */
	public File get(File src) throws IOException {
		Path abs = src.toPath().toAbsolutePath().normalize();
		Path rel = saveRoot.relativize(abs);
		// 去掉原扩展名再统一存成 .jpg, 避免出现 xxx.jpg.jpg
		String relName = rel.toString();
		int dot = relName.lastIndexOf('.');
		Path cached = cacheRoot.resolve((dot > 0 ? relName.substring(0, dot) : relName) + ".jpg");

		Object lock = fileLocks.computeIfAbsent(cached.toString(), k -> new Object());
		try {
			synchronized (lock) {
				if (Files.isRegularFile(cached)
						&& Files.getLastModifiedTime(cached).toMillis() >= src.lastModified()) {
					return cached.toFile();
				}
				return generate(src, cached);
			}
		} finally {
			// 条目只增不减会随图库一直长大, 超过上限整体清空即可
			if (fileLocks.size() > MAX_FILE_LOCKS) fileLocks.clear();
		}
	}

	private File generate(File src, Path cached) throws IOException {
		BufferedImage raw;
		BufferedImage out;
		boolean acquired;
		try {
			// 必须带超时: 这里跑在 HTTP 请求线程上, 无限等待会把线程池拖死;
			// 拿不到许可就返回 null, 由调用方回退到原图
			acquired = slots.tryAcquire(3, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return null;
		}
		if (!acquired) return null;
		try {
			raw = readSubsampled(src);
			if (raw == null) return null;
			out = scale(raw);
		} finally {
			slots.release();
		}

		Files.createDirectories(cached.getParent());
		Path tmp = cached.resolveSibling(cached.getFileName() + "." + System.nanoTime() + ".tmp");
		try {
			ImageIO.write(out, "jpg", tmp.toFile());
			Files.move(tmp, cached, StandardCopyOption.REPLACE_EXISTING);
		} finally {
			try { Files.deleteIfExists(tmp); } catch (IOException ignore) {}
		}
		return cached.toFile();
	}

	private BufferedImage readSubsampled(File src) throws IOException {
		try (ImageInputStream iis = ImageIO.createImageInputStream(src)) {
			if (iis == null) return null;
			Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
			if (!readers.hasNext()) return null;
			ImageReader reader = readers.next();
			try {
				reader.setInput(iis, true, true);
				int w = reader.getWidth(0);
				int h = reader.getHeight(0);
				// 以总像素为准算采样步长: 目标解码像素上限 = (maxWidth*4)^2
				long pixels = (long) w * h;
				long maxPixels = (long) maxWidth * 4 * maxWidth * 4;
				int sub = (int) Math.max(1, Math.ceil(Math.sqrt(pixels / (double) maxPixels)));
				ImageReadParam param = reader.getDefaultReadParam();
				if (sub > 1) param.setSourceSubsampling(sub, sub, 0, 0);
				return reader.read(0, param);
			} finally {
				reader.dispose();
			}
		}
	}

	private BufferedImage scale(BufferedImage raw) {
		int w = raw.getWidth();
		int h = raw.getHeight();
		// 同时限制宽高, 超长图不会被缩放成几百 x 几万的巨大缩略图
		double ratio = Math.min(maxWidth / (double) w, maxHeight / (double) h);
		ratio = Math.min(1.0, ratio);
		int tw = Math.max(1, (int) Math.round(w * ratio));
		int th = Math.max(1, (int) Math.round(h * ratio));

		BufferedImage out = new BufferedImage(tw, th, BufferedImage.TYPE_INT_RGB);
		Graphics2D g = out.createGraphics();
		g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
		g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
		g.setColor(Color.WHITE);
		g.fillRect(0, 0, tw, th);
		g.drawImage(raw, 0, 0, tw, th, null);
		g.dispose();
		raw.flush();
		return out;
	}
}
