# PixivCrawler Web

采集 [pixiv](https://www.pixiv.net/) 排行榜作品的 Java 应用。单个进程内提供 Web 界面、REST 接口与 SSE 实时事件流：在浏览器里配置代理与登录、维护多个排行榜起始页、实时查看下载进度与已保存图片，并可用 Cron 定时自动采集。附带 Docker Compose 部署方案。

## 功能

- **实时进度**：下载完成立即通过 SSE 推送到前端，新图自动插入图墙
- **多起始页**：增删改多个排行榜地址，指定其中一个为默认地址
- **分类存档**：图片按 mode 存到 `Crawled/<mode>/`，例如 `Crawled/daily/`
- **缩略图缓存**：480px 缩略图按需生成并落盘缓存，原图仅在预览时加载
- **图片预览**：滚轮缩放、拖动平移、方向键切换同页图片、点击图外或 Esc 关闭
- **分页浏览**：每页 100 张，分页条固定在面板底部
- **下载限速**：默认每张间隔 3 秒，降低被判定为异常流量的概率
- **去重**：SQLite 记录作品 ID 与已保存页数，重启不会重复下载
- **定时任务**：5 段 Cron 表达式，到点自动按默认起始页开始一轮采集
- **登录方式**：支持粘贴 `PHPSESSID`，也支持在内置无头浏览器里完成网页登录并自动读取 cookie
- **网络自检**：检测代理端口连通性与经代理访问 pixiv 的可用性
- **健康检查**：镜像内 HEALTHCHECK 探测 `/api/health`

## 运行环境

| 组件 | 版本 / 说明 |
| --- | --- |
| JDK | 17（Docker 镜像 `eclipse-temurin:17-jre-alpine`），代码使用 Java 11+ API |
| 构建 | Maven 3.9（`build.sh` 在容器内执行，宿主机只需 Docker） |
| 依赖 | JDK 内置 HttpServer、jsoup、fastjson、snakeyaml、sqlite-jdbc |
| 前端 | 原生 HTML/CSS/JS + lightGallery（`resources/public/vendor/`） |

## 目录结构

```
.
├── src/io/github/tohappybirth/pixivweb/
│   ├── WebServerLauncher.java    启动入口：初始化配置/数据库并启动 HTTP 服务
│   ├── WebApiHandler.java        REST / SSE / 静态文件路由
│   ├── CrawlManager.java         采集生命周期 + 事件广播（SSE 中枢）
│   ├── CrawlScheduler.java       定时任务调度
│   ├── CronPlan.java             5 段 Cron 解析与下次触发时间计算
│   ├── PixivDownloader.java      排行榜解析与图片下载
│   ├── PixivAccountClient.java   PHPSESSID 校验、资料获取、代理自检
│   ├── PixivLoginBrowser.java    无头浏览器登录（CDP）
│   ├── ThumbnailCache.java       缩略图生成与磁盘缓存
│   ├── AppConfig.java            config.yml 读写（原子写）
│   ├── ArtworkDatabase.java      去重库（SQLite 表 crawled_works）
│   ├── CrawlObserver.java        采集事件回调接口
│   └── FileTools.java            目录创建
├── resources/
│   ├── config.yml                默认配置（首次运行自动复制到工作目录）
│   └── public/                   前端页面 index.html / app.js / styles.css / vendor
├── docker/
│   ├── Dockerfile                应用镜像（多阶段：maven 构建 → JRE 运行）
│   ├── headless-browser.Dockerfile  无头浏览器旁车镜像（CDP 9222）
│   ├── docker-compose.yml        编排：pixiv-crawler + pixiv-browser
│   ├── .env                      端口 / 数据目录 / JVM 参数
│   ├── run.sh                    按需构建镜像并启动容器
│   ├── stop.sh                   停止并删除容器（保留数据）
│   └── docker-data/              运行后生成：Crawled/ config.yml database.db
├── build.sh                      一键编译（容器内 Maven，输出 fat jar）
└── pom.xml
```

## 快速开始

前置条件：可访问 pixiv 的网络（或代理）、一个 pixiv 账号、已安装 Docker。

```bash
cd docker
./run.sh          # 镜像不存在时自动构建，然后启动
./run.sh -b       # 强制重新构建镜像并重建容器
./stop.sh         # 停止并删除容器，数据目录保留
```

启动后访问 `http://<宿主机IP>:18080/`。

- 首次启动自动创建 `docker/docker-data/`：`Crawled/`（图片与 `.thumbs/` 缩略图缓存）、`config.yml`（配置）、`database.db`（去重库）
- 容器已加入 `host.docker.internal:host-gateway`，代理填 `127.0.0.1` 会自动改写为 `host.docker.internal`
- 修改代码后用 `./run.sh -b` 重建；数据挂载在宿主机，升级不影响已有图片与配置

`docker/.env` 参数：

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `HOST_PORT` | `18080` | 宿主机映射端口 |
| `DATA_DIR` | `./docker-data` | 数据目录（相对 `docker/`） |
| `JAVA_OPTS` | `-Xms256m -Xmx512m` | JVM 参数 |
| `TZ` | `Asia/Shanghai` | 时区 |
| `MAVEN_MIRROR` | 空 | 镜像构建时的 Maven 源 |

常用运维命令：

```bash
docker compose -f docker/docker-compose.yml ps               # 容器状态
docker logs -f pixiv-crawler                                 # 跟踪日志
docker inspect -f '{{.State.Health.Status}}' pixiv-crawler    # 健康状态
```

## 编译与直接运行

没有本地 Maven 时用 `build.sh`（依赖 Docker）：

```bash
./build.sh        # 产物：target/pixivcrawler-web-1.0.0.jar
MIRROR=https://maven.aliyun.com/repository/public ./build.sh   # 指定 Maven 源
```

直接运行 jar（工作目录需包含 `public/` 与 `config.yml`）：

```bash
mkdir -p dist
cp target/pixivcrawler-web-1.0.0.jar dist/
cp -r resources/public dist/
cp resources/config.yml dist/
cd dist && java -jar pixivcrawler-web-1.0.0.jar
```

| 环境变量 | 默认 | 说明 |
| --- | --- | --- |
| `PORT` | `8080` | HTTP 监听端口 |
| `JAR_PATH` | 当前工作目录 | 资源/配置/图片根目录，需包含 `public/` |

不带 Docker 时也可手动构建并开机自启：

```bash
mvn --batch-mode -DskipTests clean package
# systemd 示例（/etc/systemd/system/pixivcrawler.service）
# WorkingDirectory=/opt/pixivcrawler
# Environment=PORT=18080
# Environment=JAR_PATH=/opt/pixivcrawler
# ExecStart=/usr/bin/java -Xms256m -Xmx512m -jar /opt/pixivcrawler/pixivcrawler-web-1.0.0.jar
```

## 配置

配置文件为工作目录下的 `config.yml`（Docker 部署对应 `docker/docker-data/config.yml`）。文件不存在时会从 jar 内复制一份默认配置并提示重新启动；前端保存的修改会直接写回该文件。

```yaml
# 代理：留空表示直连；容器内填 127.0.0.1 会被改写为 host.docker.internal
proxy:
  host: ''
  port: ''

pixiv:
  # 浏览器登录 pixiv 后 Cookie 中的 PHPSESSID
  phpsessid: 'YOUR-PHPSESSID-HERE'
  # 登录成功后自动写入，无需手工维护
  profile:
    name: ''
    userId: ''
    account: ''
    avatarUrl: ''

crawl:
  # 起始页列表：mode 留空时从 url 的 mode 参数推断
  startPages:
    - url: 'https://www.pixiv.net/ranking.php?mode=daily'
      mode: 'daily'
      default: true
    - url: 'https://www.pixiv.net/ranking.php?mode=male'
      mode: 'male'
      default: false
  # 由 startPages 中 default=true 的项自动同步
  defaultUrl: 'https://www.pixiv.net/ranking.php?mode=daily'
  defaultMode: 'daily'

storage:
  # %HERE% 替换为 jar 所在目录
  savePath: '%HERE%/Crawled'

schedule:
  # 5 段 Cron：分 时 日 月 周（0/7 均为周日）
  enabled: false
  cron: '0 3 * * *'
```

## 使用流程

1. 设置 → **代理**：填写主机/端口，点「网络自检」确认链路
2. 设置 → **登录 Pixiv**：粘贴 `PHPSESSID`，或使用内置浏览器登录后自动读取
3. **起始页面** → **管理**：新增排行榜地址（mode 作为分类目录名），设一个为默认
4. 点 **开始爬取**：按默认地址采集，左侧日志实时滚动，右侧图墙实时新增
5. 点任意图片预览：滚轮缩放、拖动、方向键切换、Esc 关闭
6. 点 **定时**：填写 Cron 表达式，到点自动开始一轮采集

获取 `PHPSESSID`：浏览器登录 pixiv → F12 → Application → Cookies → `https://www.pixiv.net` → 复制 `PHPSESSID` 的值。

## HTTP 接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/`、`/static/*` | 页面与静态资源 |
| GET | `/api/health` | 健康检查（状态、内存占用） |
| GET | `/api/config` | 当前配置（含代理、保存路径、登录态） |
| POST | `/api/config` | 保存代理配置 |
| POST | `/api/login` | 校验并保存 PHPSESSID |
| GET | `/api/me` | 当前登录用户 |
| GET | `/api/avatar` | 头像转发（补 Referer） |
| GET | `/api/diagnose` | 网络自检（代理 TCP / 直连 / 经代理访问 pixiv） |
| GET | `/api/startpages` | 起始页列表与默认地址 |
| POST | `/api/startpages` | `action` = `add` / `update` / `delete` / `setDefault` |
| POST | `/api/crawl/start` | 按默认地址开始采集 |
| POST | `/api/crawl/stop` | 停止采集 |
| GET | `/api/crawl/status` | 采集状态 |
| GET | `/api/schedule` | 定时任务状态 |
| POST | `/api/schedule` | 保存定时任务（`enabled`、`cron`） |
| GET | `/api/events` | SSE 事件流（日志 / 列表页 / 作品 / 下载完成） |
| GET | `/api/images?page=1&size=100` | 已保存图片分页列表 |
| GET | `/api/images/[mode/]file` | 原图 |
| GET | `/api/thumb/[mode/]file` | 缩略图（480px，磁盘缓存） |
| POST | `/api/login/browser/start` | 启动无头登录浏览器 |
| GET | `/api/login/browser/shot` | 登录页截图（JPEG） |
| POST | `/api/login/browser/input` | 转发键鼠输入 |
| GET | `/api/login/browser/status` | 登录/cookie 状态 |
| POST | `/api/login/browser/close` | 关闭登录浏览器 |

接口无内置鉴权，请通过端口映射、防火墙或反向代理限制访问范围。

## 数据与持久化

| 路径 | 内容 |
| --- | --- |
| `Crawled/<mode>/` | 原图（jpg / png / gif / webm） |
| `Crawled/.thumbs/<mode>/` | 480px 缩略图缓存，可随时删除 |
| `database.db` | SQLite 去重库，表 `crawled_works(artwork_id, page_count)` |
| `config.yml` | 配置与登录态（含 PHPSESSID，注意文件权限） |

Docker 部署时上述路径均位于宿主机 `docker/docker-data/`，容器删除不影响数据。

## 常见问题

**代理自检「经代理访问 Pixiv」返回 502/503/504**
代理端口可达但出口连不上 pixiv，通常是节点失效或订阅过期，换节点重试。

**提示未登录 / cookie 失效**
`PHPSESSID` 会过期，重新从浏览器复制；容器重启后会自动从 `config.yml` 恢复上次保存的值。

**页面能打开但采集报 403/404**
请求需携带 pixiv 的 `Referer`，程序已默认添加；仍失败时先确认代理节点与账号状态，再看日志中的出错阶段。

**采集突然全部失败、提示页面结构变化**
pixiv 前端为 Next.js，解析依赖页面内嵌的 `__NEXT_DATA__` 与 `/ajax/illust/{id}`；官方改版时需同步调整 `PixivDownloader.java`。

**容器显示 unhealthy**
健康检查探测 `/api/health`，用 `docker logs pixiv-crawler` 查看端口占用、配置损坏或数据目录权限等启动异常。

**端口被占用**
修改 `docker/.env` 中的 `HOST_PORT` 后执行 `./run.sh -b`。

## 许可证

[MIT](LICENSE)
