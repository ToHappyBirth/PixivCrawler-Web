# ============================================================================
# PixivCrawler Web Dockerfile
# 多阶段: builder (Maven + JDK17) → runtime (Alpine JRE17, 约 290MB)
#
# 构建时 build context 必须是项目根:
#   docker build -f docker/Dockerfile -t pixiv-crawler:latest .
# ============================================================================

# ----- Stage 1: 构建 -----
FROM maven:3.9-eclipse-temurin-17-alpine AS builder
WORKDIR /src

# 可选: Maven 镜像源 (如 https://maven.aliyun.com/repository/public), 留空用官方源
ARG MAVEN_MIRROR=
RUN if [ -n "$MAVEN_MIRROR" ]; then \
        mkdir -p /root/.m2 && \
        printf '<settings><mirrors><mirror><id>mirror</id><mirrorOf>*</mirrorOf><url>%s</url></mirror></mirrors></settings>' \
            "$MAVEN_MIRROR" > /root/.m2/settings.xml; \
    fi

# 先只 COPY pom.xml 预拉依赖: 源码改动时这一层仍命中缓存, 不必每次重下全部 Maven 依赖
COPY pom.xml .
RUN mvn --batch-mode -q -DskipTests dependency:go-offline || true

COPY src src/
COPY resources resources/

RUN mvn --batch-mode -DskipTests clean package

# ----- Stage 2: 运行 -----
# 登录用的浏览器在独立的 pixiv-browser 容器里 (headless-shell),
# 应用镜像只留 JRE + 前端资源, 体积回到 ~290MB。
FROM eclipse-temurin:17-jre-alpine AS runtime

# 时区 (中文用户); wget 用 busybox 自带的
RUN apk add --no-cache tzdata \
    && cp /usr/share/zoneinfo/Asia/Shanghai /etc/localtime \
    && echo "Asia/Shanghai" > /etc/timezone \
    && apk del --purge tzdata

# ffmpeg: 动图 (うごイラ) 帧序列转 webm; 没有它时程序会自动回退为 GIF
# ffmpeg 依赖约 100 个包, 走阿里云 apk 镜像比官方源快很多
RUN sed -i 's|https\?://dl-cdn.alpinelinux.org|https://mirrors.aliyun.com|g' /etc/apk/repositories \
    && apk add --no-cache ffmpeg

WORKDIR /app

# 从 builder 阶段拷贝 fat jar
COPY --from=builder /src/target/pixivcrawler-web-1.0.0.jar .

# 静态资源 (web 前端) 和默认配置 - 放在磁盘上, 确保 jarpath=/app 时能当 File 用
COPY resources/public/      public/
COPY resources/config.yml   config.yml

# 图片保存目录
RUN mkdir -p /app/Crawled

# --- 运行时配置 ---
# PORT:      监听端口, 默认 8080
# JAVA_OPTS: JVM 额外参数
# 登录浏览器地址 (LOGIN_BROWSER_URL) 由 docker-compose 注入, 单独 docker run 时用 -e 指定
ENV PORT=8080 \
    JAVA_OPTS="-Xms256m -Xmx512m" \
    TZ=Asia/Shanghai

EXPOSE 8080

# --- 健康检查: /api/health 返回 status=ok 即 healthy ---
HEALTHCHECK --interval=30s --timeout=5s --start-period=15s --retries=3 \
  CMD wget -qO- "http://127.0.0.1:${PORT}/api/health" | grep -q '"status":"ok"' || exit 1

ENTRYPOINT ["sh", "-c", \
  "echo '[PixivCrawler Web] 容器已就绪, 访问地址: http://0.0.0.0:'${PORT}'/'; \
   exec java ${JAVA_OPTS} -jar pixivcrawler-web-1.0.0.jar"]
