package io.github.tohappybirth.pixivweb;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import org.jsoup.Connection;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.io.File;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.HashMap;
import java.util.Map;

/**
 * Pixiv 登录态校验 + 网络自检。
 *
 * Pixiv 官方已关闭第三方账号密码登录, 因此只支持 PHPSESSID cookie 方式。
 *
 * 另外提供 diagnose(), 用于回答"到底卡在哪一层":
 *   1. 代理 TCP 是否可达
 *   2. 直连 pixiv 是否可达
 *   3. 经代理访问 pixiv 是否可达 (并区分 502 / 超时 / 隧道失败)
 */
public class PixivAccountClient {

    public static final int TIMEOUT_MS = 15000;
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
          + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    public static class UserProfile {
        public String userId;
        public String name;
        public String account;
        public String avatarUrl;
        public boolean loggedIn;
    }

    /** 头像图片内容 + MIME; 由后端代取, 避免浏览器直连 pximg 被防盗链拒绝 */
    public static class Avatar {
        public final byte[] data;
        public final String contentType;

        public Avatar(byte[] data, String contentType) {
            this.data = data;
            this.contentType = contentType;
        }
    }

    // ================= 代理 host 归一化 =================

    /** 容器内 127.0.0.1 指向容器自己, 需要改写成宿主机别名。 */
    public static String normalizeProxyHost(String host) {
        if (host == null) return null;
        String h = host.trim();
        if (h.isEmpty()) return h;
        boolean loopback = h.equals("127.0.0.1") || h.equalsIgnoreCase("localhost") || h.equals("::1");
        if (loopback && inContainer()) {
            return "host.docker.internal";
        }
        return h;
    }

    private static boolean inContainer() {
        try {
            return new File("/.dockerenv").exists();
        } catch (Exception e) {
            return false;
        }
    }

    private static int parsePort(String port) {
        try {
            return Integer.parseInt(port == null ? "" : port.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    // ================= cookie 校验 =================

    public UserProfile verifyCookie(String phpsessid, String proxyHost, String proxyPort)
            throws AuthenticationException {
        if (phpsessid == null || phpsessid.isBlank()) {
            throw new AuthenticationException("PHPSESSID 为空");
        }

        Map<String, String> cookies = new HashMap<>();
        cookies.put("PHPSESSID", phpsessid.trim());

        String proxyDesc = describeProxy(proxyHost, proxyPort);

        // 用首页校验: 首页 HTML 里的 #meta-preload-data 含 userData,
        // 未登录时 userData 为 null。比 /ajax/user/me 稳定 (该端点未登录会返回 404)。
        Connection conn = Jsoup.connect("https://www.pixiv.net/")
                .method(Connection.Method.GET)
                .header("Referer", "https://www.pixiv.net/")
                .header("Accept", "text/html,application/xhtml+xml")
                .userAgent(UA)
                .cookies(cookies)
                .ignoreContentType(true)
                .ignoreHttpErrors(true)
                .timeout(TIMEOUT_MS);
        applyProxy(conn, proxyHost, proxyPort);

        Connection.Response res;
        try {
            res = conn.execute();
        } catch (SocketTimeoutException e) {
            throw new AuthenticationException(
                    "请求 Pixiv 超时 " + (TIMEOUT_MS / 1000) + "s (" + proxyDesc + ")。"
                    + "若已配置代理, 说明代理连不上 Pixiv; 若未配置, 说明当前网络无法直连 Pixiv。");
        } catch (ConnectException e) {
            throw new AuthenticationException(
                    "无法连接到 Pixiv (" + proxyDesc + "): " + e.getMessage()
                    + "。请确认代理地址/端口正确, 且代理允许局域网访问。");
        } catch (IOException e) {
            throw new AuthenticationException("网络错误 (" + proxyDesc + "): " + e.getMessage());
        }

        int status = res.statusCode();
        if (status != 200) {
            // 不读 body 时必须显式关闭, 否则连接会泄漏到 GC
            closeResponseQuietly(res);
            throw new AuthenticationException(
                    "Pixiv 返回 HTTP " + status + " (" + proxyDesc + ")" + hintForStatus(status));
        }

        Document doc;
        try {
            doc = res.parse();
        } catch (IOException e) {
            throw new AuthenticationException("解析 Pixiv 首页失败: " + e.getMessage());
        }

        Element script = doc.selectFirst("script#__NEXT_DATA__");
        if (script == null) {
            throw new AuthenticationException(
                    "Pixiv 首页结构异常 (缺少 __NEXT_DATA__), 可能被代理返回了非 Pixiv 内容。");
        }

        JSONObject pageProps;
        try {
            JSONObject root = JSON.parseObject(script.data());
            pageProps = root == null ? null
                    : root.getJSONObject("props") == null ? null
                    : root.getJSONObject("props").getJSONObject("pageProps");
        } catch (Exception e) {
            throw new AuthenticationException("首页 __NEXT_DATA__ 不是合法 JSON, 可能被代理篡改。");
        }
        if (pageProps == null) {
            throw new AuthenticationException("首页缺少 pageProps, 无法判定登录状态。");
        }

        if (!pageProps.getBooleanValue("isLoggedIn")) {
            throw new AuthenticationException(
                    "PHPSESSID 无效或已过期 (Pixiv 返回 isLoggedIn=false)。"
                    + "请在浏览器重新登录 www.pixiv.net 后, 重新复制 PHPSESSID。");
        }

        JSONObject gaUserData = pageProps.getJSONObject("gaUserData");
        String userId = gaUserData == null ? null : gaUserData.getString("userId");
        if (userId == null || userId.isBlank()) {
            throw new AuthenticationException(
                    "Pixiv 报告已登录但未返回 userId, cookie 可能不完整, 请重新复制完整 PHPSESSID。");
        }

        UserProfile p = new UserProfile();
        p.loggedIn = true;
        p.userId = userId;
        p.account = userId;
        p.name = "userId " + userId;

        // 再取一次用户资料拿昵称/头像 (失败不影响登录结果)
        try {
            Connection profConn = Jsoup.connect("https://www.pixiv.net/ajax/user/" + userId + "?full=1")
                    .method(Connection.Method.GET)
                    .header("Referer", "https://www.pixiv.net/")
                    .header("Accept", "application/json")
                    .userAgent(UA)
                    .cookies(cookies)
                    .ignoreContentType(true)
                    .ignoreHttpErrors(true)
                    .timeout(TIMEOUT_MS);
            applyProxy(profConn, proxyHost, proxyPort);
            Connection.Response pr = profConn.execute();
            if (pr.statusCode() == 200) {
                JSONObject pj = JSON.parseObject(pr.body());
                JSONObject pb = pj == null ? null : pj.getJSONObject("body");
                if (pb != null) {
                    String n = pb.getString("name");
                    if (n != null && !n.isBlank()) p.name = n;
                    String img = pb.getString("imageBig");
                    if (img == null || img.isBlank()) img = pb.getString("image");
                    p.avatarUrl = img;
                }
            } else {
                // 非 200 时不会调用 body(), 需要手动关闭响应流
                closeResponseQuietly(pr);
            }
        } catch (Exception ignore) {
            // 昵称只是展示用, 失败就退回 userId
        }
        return p;
    }

    // ================= 头像 =================

    /**
     * 抓取头像图片。i.pximg.net 有盗链保护, 浏览器直接加载会返回 403,
     * 因此由后端带上 Pixiv 的 Referer (并复用同一个代理) 代取。
     */
    public Avatar fetchAvatar(String url, String proxyHost, String proxyPort) throws IOException {
        Connection conn = Jsoup.connect(url)
                .method(Connection.Method.GET)
                .referrer("https://www.pixiv.net/")
                .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
                .userAgent(UA)
                .ignoreContentType(true)
                .ignoreHttpErrors(true)
                .maxBodySize(2 * 1024 * 1024)
                .timeout(TIMEOUT_MS);
        applyProxy(conn, proxyHost, proxyPort);
        Connection.Response res = conn.execute();
        int status = res.statusCode();
        // bodyAsBytes() 会读完并关闭响应流, 不会留下连接
        byte[] bytes = res.bodyAsBytes();
        if (status != 200 || bytes.length == 0) {
            throw new IOException("头像下载失败: HTTP " + status);
        }
        String type = res.contentType();
        return new Avatar(bytes, type == null || type.trim().isEmpty() ? "image/jpeg" : type);
    }

    // ================= 网络自检 =================

    /**
     * 逐层探测, 结果直接给前端展示。
     * 每一步都独立 try/catch, 保证一定能返回完整报告。
     */
    public JSONObject diagnose(String proxyHostRaw, String proxyPortRaw) {
        String proxyHost = normalizeProxyHost(proxyHostRaw);
        int proxyPort = parsePort(proxyPortRaw);
        boolean hasProxy = proxyHost != null && !proxyHost.isBlank() && proxyPort > 0;

        JSONObject out = new JSONObject();
        out.put("proxyHost", proxyHost == null ? "" : proxyHost);
        out.put("proxyPort", proxyPort == 0 ? "" : String.valueOf(proxyPort));
        out.put("hasProxy", hasProxy);
        out.put("inContainer", inContainer());

        // 1. 代理 TCP
        if (hasProxy) {
            JSONObject step = new JSONObject();
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(proxyHost, proxyPort), 5000);
                step.put("ok", true);
                step.put("detail", "TCP 连接成功");
            } catch (Exception e) {
                step.put("ok", false);
                step.put("detail", "TCP 连接失败: " + e.getClass().getSimpleName() + " " + e.getMessage());
            }
            out.put("proxyTcp", step);
        }

        // 2. 直连 pixiv
        out.put("direct", probe("https://www.pixiv.net/", null, 0));

        // 3. 经代理访问 pixiv
        if (hasProxy) {
            out.put("viaProxy", probe("https://www.pixiv.net/", proxyHost, proxyPort));
        }

        return out;
    }

    /** 单次探测, 返回 {ok, status, detail} */
    private JSONObject probe(String url, String proxyHost, int proxyPort) {
        JSONObject step = new JSONObject();
        long t0 = System.currentTimeMillis();
        Connection.Response res = null;
        try {
            Connection c = Jsoup.connect(url)
                    .method(Connection.Method.GET)
                    .userAgent(UA)
                    .ignoreContentType(true)
                    .ignoreHttpErrors(true)
                    .timeout(TIMEOUT_MS);
            if (proxyHost != null && proxyPort > 0) {
                c.proxy(proxyHost, proxyPort);
            }
            res = c.execute();
            long cost = System.currentTimeMillis() - t0;
            int code = res.statusCode();
            step.put("ok", code >= 200 && code < 400);
            step.put("status", code);
            step.put("costMs", cost);
            step.put("detail", code == 200
                    ? "HTTP 200, 耗时 " + cost + "ms"
                    : "HTTP " + code + hintForStatus(code) + ", 耗时 " + cost + "ms");
        } catch (SocketTimeoutException e) {
            step.put("ok", false);
            step.put("detail", "超时 " + (TIMEOUT_MS / 1000) + "s 无响应");
        } catch (ConnectException e) {
            step.put("ok", false);
            step.put("detail", "连接被拒绝: " + e.getMessage());
        } catch (IOException e) {
            step.put("ok", false);
            step.put("detail", e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            // 自检只看状态码, 不读 body; 不关闭会泄漏连接
            closeResponseQuietly(res);
        }
        return step;
    }

    // ================= 工具 =================

    /** 没读 body 的响应必须显式关闭响应流, 否则连接会泄漏到 GC */
    private static void closeResponseQuietly(Connection.Response res) {
        if (res == null) return;
        try {
            java.io.InputStream in = res.bodyStream();
            if (in != null) in.close();
        } catch (Exception ignore) {
            // bodyStream 已被消费/关闭时可能抛异常, 忽略
        }
    }

    private static void applyProxy(Connection conn, String proxyHost, String proxyPort) {
        String h = normalizeProxyHost(proxyHost);
        int p = parsePort(proxyPort);
        if (h != null && !h.isBlank() && p > 0) {
            conn.proxy(h, p);
        }
    }

    public static String describeProxy(String host, String port) {
        String h = normalizeProxyHost(host);
        int p = parsePort(port);
        if (h == null || h.isBlank() || p <= 0) return "未使用代理";
        return "代理 " + h + ":" + p;
    }

    private static String hintForStatus(int code) {
        if (code == 502 || code == 503 || code == 504) {
            return " —— 这是代理网关错误, 说明代理本身连不上 Pixiv (常见原因: 代理节点失效/订阅过期/规则拦截), 请更换节点后重试。";
        }
        if (code == 403) {
            return " —— 被 Pixiv 拒绝, 可能是 cookie 无效或触发风控。";
        }
        if (code == 401) {
            return " —— 未授权, cookie 已失效, 请重新登录 Pixiv 并复制 PHPSESSID。";
        }
        if (code == 407) {
            return " —— 代理需要认证 (407)。";
        }
        return "";
    }

    public static class AuthenticationException extends Exception {
        public AuthenticationException(String msg) { super(msg); }
        public AuthenticationException(String msg, Throwable cause) { super(msg, cause); }
    }
}
