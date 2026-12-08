package io.github.tohappybirth.pixivweb;

import java.nio.file.Path;

/**
 * 爬虫事件回调接口。所有事件均由 PixivDownloader 在业务线程内发出，
 * 调用方在自己的线程处理（例如推 SSE），不要在此做阻塞 I/O。
 */
public interface CrawlObserver {

    /** 任意日志输出（等价于原来的 System.out.println / System.err.println）。 */
    default void onLog(String level, String message) {}

    /** 开始解析一个排行榜列表页。 */
    default void onListPageStart(String url) {}

    /** 一个排行榜列表页解析完毕。 */
    default void onListPageEnd(String url, int artworksCount, String nextPageUrl) {}

    /** 开始下载某个 artwork 的详情页。 */
    default void onArtworkStart(String artworkId, String pageUrl) {}

    /** 单张文件下载完成。mode 为分类目录名。 */
    default void onFileDownloaded(String artworkId, String filename, String mode, Path saved, long bytes) {}

    /** 一张 artwork（可能含多页）下载完成。 */
    default void onArtworkEnd(String artworkId, int pages) {}

    /** 遇到错误但不退出，继续运行。 */
    default void onError(String stage, String message, Throwable t) {}

    /** 爬虫因业务条件终止（例如榜单全部爬完）。 */
    default void onFinished(String reason) {}
}
