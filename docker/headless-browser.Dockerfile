# 登录用浏览器 (旁车容器): Chromium headless-shell + CDP 9222
#
# 只负责渲染 pixiv 官网登录页, 由 pixiv-crawler 应用通过 CDP 驱动。
# 比把 Chromium 打进应用镜像小得多, 也可单独重启/限内存。
FROM chromedp/headless-shell:stable

# headless-shell 默认不带 CJK 字体, 不装的话中文/日文会显示成方块
# curl 供健康检查使用 (镜像内没有 wget/nc)
RUN apt-get update \
    && apt-get install -y --no-install-recommends fonts-wqy-zenhei fonts-wqy-microhei curl \
    && rm -rf /var/lib/apt/lists/*

# 镜像自带 run.sh: socat 监听 0.0.0.0:9222 -> 127.0.0.1:9223, headless-shell 跑在 9223
EXPOSE 9222

# 健康检查: CDP 端口返回 webSocketDebuggerUrl 即正常 (同时覆盖 socat 与 headless-shell)
HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
  CMD curl -fsS --max-time 4 http://127.0.0.1:9222/json/version | grep -q webSocketDebuggerUrl || exit 1
