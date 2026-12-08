# PixivCrawler Web

[pixiv](https://www.pixiv.net/) 排行榜图片采集与管理应用：Java 编写、单进程内嵌 HTTP 服务，提供 Web 界面配置代理与登录、管理起始页、实时查看抓取进度和已下载图片。支持 Docker 一键部署。

## 功能特性

- **Web 界面**：同一进程提供页面、REST 接口和 SSE 实时事件流，无需额外 Web 容器
- **实时展示**：下载完成即通过 SSE 推送到前端，新图自动插入列表
- **多起始页管理**：可新增/编辑/删除多个排行榜地址，并设置其中一个为默认地址
- **按 mode 分类存放**：图片保存到 `Crawled/<mode>/`，例如 `Crawled/daily/`、`Crawled/male/`
- **列表缩略图**：480px 缩略图按需生成并缓存，上百张图滚动不卡顿；原图只在预览时加载
- **图片预览**：滚轮缩放（0.2x~8x）、左键拖动平移、左右方向键切换同页图片、点击图外关闭
- **分页**：每页 100 张，分页条固定在面板底部
- **限速**：每张图片下载间隔 3 秒，降低被判定为异常流量的概率
- **去重**：SQLite 记录已采集的作品与页数，重启后不会重复下载
- **定时任务**：支持 5 段 Cron 表达式，到点自动开始一轮采集
- **健康检查**：镜像内置 HEALTHCHECK，校验 `/api/health`

## 目录结构

```
.
├── src/io/github/tohappybirth/pixivweb/
│   ├── WebServerLauncher.java    启动入口 (HTTP 服务 + 依赖装配)
│   ├── WebApiHandler.java        REST / SSE / 静态文件路由
│   ├── CrawlManager.java         爬取生命周期 + 事件广播
│   ├── CrawlScheduler.java       定时任务调度
│   ├── CronPlan.java             Cron 表达式解析
│   ├── PixivDownloader.java      排行榜解析与图片下载
│   ├── PixivAccountClient.java   登录校验 / 代理自检
│   ├── PixivLoginBrowser.java    无头浏览器登录
│   ├── ThumbnailCache.java       缩略图生成与缓存
│   ├── AppConfig.java            配置读写
│   ├── ArtworkDatabase.java      去重库 (SQLite)
│   ├── CrawlObserver.java        爬取事件回调接口
│   └── FileTools.java            文件工具
├── resources/
│   ├── config.yml                默认配置 (首次运行自动生成)
│   └── public/                   前端页面 index.html / app.js / styles.css
├── docker/
│   ├── Dockerfile                应用镜像 (多阶段构建)
│   ├── headless-browser.Dockerfile  登录用浏览器旁车镜像
│   ├── docker-compose.yml        编排文件 (参数来自 .env)
│   ├── .env                      端口 / 数据目录等参数
│   ├── run.sh                    构建(按需) + 启动容器
│   ├── stop.sh                   停止并删除容器 (保留数据)
│   └── docker-data/              运行后生成: Crawled/ config.yml database.db
├── build.sh                      一键编译 (容器内 maven 构建)
└── pom.xml
```

## 部署方式

前置条件：能访问 pixiv 的网络或代理、一个 pixiv 账号。

### 方式一：Docker Compose（推荐）

```bash
cd docker
./run.sh          # 镜像不存在时先构建, 然后启动容器
./run.sh -b       # 强制重新构建并重建容器
./stop.sh         # 停止并删除容器, 数据目录保留
```

- 访问 `http://<宿主机IP>:18080/`
- 首次启动自动创建 `docker/docker-data/`，其中 `Crawled/`（图片）、`config.yml`（配置）、`database.db`（去重库）持久化在宿主机
- 容器内置 `host.docker.internal:host-gateway`，代理填 `127.0.0.1` 时会自动改写为 `host.docker.internal`

`docker/.env` 可调参数：

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `HOST_PORT` | `18080` | 宿主机映射端口 |
| `DATA_DIR` | `./docker-data` | 数据目录（图片 / 配置 / 去重库） |
| `JAVA_OPTS` | `-Xms256m -Xmx512m` | JVM 参数 |
| `TZ` | `Asia/Shanghai` | 时区 |
| `MAVEN_MIRROR` | 空 | 构建时的 Maven 镜像源 |

常用运维命令：

```bash
docker compose -f docker/docker-compose.yml ps          # 查看状态
docker logs -f pixiv-crawler                            # 跟踪日志
docker inspect -f '{{.State.Health.Status}}' pixiv-crawler   # 只看健康状态
cd docker && ./run.sh -b                                # 升级/改代码后重建
```

升级不会影响已有图片与配置，数据目录挂在宿主机上。

### 方式二：docker run 单容器

```bash
# 项目根目录执行
docker build -f docker/Dockerfile -t pixiv-crawler:latest .

mkdir -p docker/docker-data/Crawled
[ -f docker/docker-data/config.yml ] || cp resources/config.yml docker/docker-data/config.yml
[ -f docker/docker-data/database.db ] || touch docker/docker-data/database.db

docker run -d --name pixiv-crawler \
  --restart unless-stopped \
  -p 18080:8080 \
  -e JAVA_OPTS="-Xms256m -Xmx512m" \
  -e TZ=Asia/Shanghai \
  --add-host=host.docker.internal:host-gateway \
  -v "$PWD/docker/docker-data/Crawled:/app/Crawled" \
  -v "$PWD/docker/docker-data/config.yml:/app/config.yml" \
  -v "$PWD/docker/docker-data/database.db:/app/database.db" \
  pixiv-crawler:latest
```

`config.yml` 与 `database.db` 必须是**文件**，被 Docker 创建成目录会导致挂载失败。

### 方式三：直接运行 JAR

需要 Java 17；没有 maven 时用 `build.sh` 在容器里编译：

```bash
./build.sh                       # 输出 target/pixivcrawler-web-1.0.0.jar

# 程序以工作目录为根目录, public/ 与 config.yml 需与 jar 同级
mkdir -p dist
cp target/pixivcrawler-web-1.0.0.jar dist/
cp -r resources/public dist/
cp resources/config.yml dist/
cd dist && java -jar pixivcrawler-web-1.0.0.jar
```

可用环境变量：

| 变量 | 默认 | 说明 |
| --- | --- | --- |
| `PORT` | `8080` | HTTP 监听端口 |
| `JAR_PATH` | 当前工作目录 | 资源/配置/图片的根目录，需包含 `public/` |

### 方式四：systemd 开机自启（Linux 裸机部署）

按方式三把程序放到 `/opt/pixivcrawler`，再创建 `/etc/systemd/system/pixivcrawler.service`：

```ini
[Unit]
Description=PixivCrawler Web
After=network-online.target

[Service]
Type=simple
WorkingDirectory=/opt/pixivcrawler
Environment=PORT=18080
Environment=JAR_PATH=/opt/pixivcrawler
ExecStart=/usr/bin/java -Xms256m -Xmx512m -jar /opt/pixivcrawler/pixivcrawler-web-1.0.0.jar
Restart=on-failure
RestartSec=5

[Install]
WantedBy=multi-user.target
```

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now pixivcrawler
sudo journalctl -u pixivcrawler -f
```

### 方式五：Nginx 反向代理（可选）

SSE 长连接必须关闭代理缓冲：

```nginx
location / {
    proxy_pass http://127.0.0.1:18080;
    proxy_http_version 1.1;
    proxy_set_header Host $host;
    proxy_buffering off;
    proxy_read_timeout 3600s;
}
```

Web 端自身不做鉴权，请通过端口映射、防火墙或反向代理的基本认证限制访问范围。

## Web 界面使用流程

1. 右上角设置 → 「代理」填写代理主机/端口，可点「网络自检」确认链路
2. 设置 → 「登录 Pixiv」粘贴 `PHPSESSID`，点「验证并保存」，顶部会显示用户名与头像
3. 左侧「起始页面（默认地址）」→「管理」：新增多个排行榜地址（可填 mode 作为分类目录名），把常用的一个设为默认
4. 点「开始爬取」：按默认地址抓取，左侧日志实时滚动，右侧图片区实时出现新图
5. 点击任意图片预览：滚轮缩放、左键拖动、方向键切换、Esc 或点击图外关闭
6. 点「定时」设置 Cron 表达式，到点自动开始一轮采集

获取 PHPSESSID：浏览器登录 pixiv → F12 → Application → Cookies → `https://www.pixiv.net` → 复制 `PHPSESSID` 的值。

## 配置文件

`config.yml`（Docker 部署时对应 `docker/docker-data/config.yml`）：

```yaml
proxy:
  host: ''
  port: ''

pixiv:
  phpsessid: 'YOUR-PHPSESSID-HERE'
  profile:
    name: ''          # 登录后自动写入
    userId: ''
    account: ''
    avatarUrl: ''

crawl:
  startPages:
    - url: 'https://www.pixiv.net/ranking.php?mode=daily'
      mode: 'daily'
      default: true
    - url: 'https://www.pixiv.net/ranking.php?mode=male'
      mode: 'male'
      default: false
  defaultUrl: 'https://www.pixiv.net/ranking.php?mode=daily'
  defaultMode: 'daily'

storage:
  savePath: '%HERE%/Crawled'

schedule:
  enabled: false
  cron: '0 3 * * *'
```

- `%HERE%` 会被替换成 jar 文件所在目录
- `crawl.defaultUrl` / `crawl.defaultMode` 由 `startPages` 中默认项自动同步
- 修改配置也可直接在前端完成，保存后立即生效

## HTTP 接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/` `/static/*` | Web 页面与静态资源 |
| GET | `/api/health` | 健康检查（状态与内存占用） |
| GET | `/api/config` | 当前配置（不回显 cookie） |
| POST | `/api/config` | 保存代理配置 |
| POST | `/api/login` | 校验并保存 PHPSESSID |
| GET | `/api/me` | 当前登录用户 |
| GET | `/api/avatar` | 头像转发（带 Referer） |
| GET | `/api/diagnose` | 网络自检（代理 TCP / 直连 / 经代理访问 pixiv） |
| GET | `/api/startpages` | 起始页列表与默认地址 |
| POST | `/api/startpages` | `action` = `add` / `update` / `delete` / `setDefault` |
| POST | `/api/crawl/start` | 按默认地址开始爬取 |
| POST | `/api/crawl/stop` | 停止爬取 |
| GET | `/api/crawl/status` | 爬虫状态 |
| GET | `/api/schedule` | 定时任务状态 |
| POST | `/api/schedule` | 保存定时任务（`enabled` + `cron`） |
| GET | `/api/events` | SSE 事件流（日志 / 列表页 / 作品 / 下载完成） |
| GET | `/api/images?page=1&size=100` | 已下载图片分页列表 |
| GET | `/api/images/[mode/]file` | 原图 |
| GET | `/api/thumb/[mode/]file` | 缩略图（480px，磁盘缓存） |
| POST | `/api/login/browser/*` | 无头浏览器登录（start / shot / input / status / close） |

## 常见问题

**代理自检里「经代理访问 Pixiv」返回 502/503/504**
代理端口可达，但代理出口连不上 pixiv，通常是节点失效或订阅过期，换节点后重试。

**登录提示未登录 / cookie 失效**
`PHPSESSID` 会过期，重新从浏览器复制；容器重启后会自动从 `config.yml` 恢复上次保存的值。

**页面能打开但抓取报 403/404**
请求需要携带 pixiv 的 `Referer`，程序已默认加上；若仍失败，先确认代理节点与账号状态，再看左侧日志里的出错阶段。

**抓取突然全部失败、提示页面结构不对**
pixiv 前端为 Next.js 结构，程序通过页面内嵌的 `__NEXT_DATA__` 与 `/ajax/illust/{id}` 解析数据，官方改版时需同步调整 `PixivDownloader.java`。

**容器显示 unhealthy**
健康检查探测 `/api/health`，用 `docker logs pixiv-crawler` 查看启动异常（端口占用、配置损坏、数据目录权限等）。
