# PixivCrawler Web

A Java application that collects and manages images from [pixiv](https://www.pixiv.net/) ranking pages. A single process serves the web UI, REST API and an SSE event stream, so you can configure the proxy and login, manage start pages, and watch downloads in real time. Ships with Docker deployment.

## Features

- **Web UI** — pages, REST API and SSE from the same JVM, no extra web container
- **Live updates** — each finished download is pushed over SSE and inserted into the gallery instantly
- **Multiple start pages** — add / edit / delete ranking URLs and mark one as default
- **Grouped by mode** — images are stored under `Crawled/<mode>/`, e.g. `Crawled/daily/`
- **Thumbnails** — 480px thumbnails generated on demand and cached; originals are only loaded in the preview
- **Preview** — wheel zoom (0.2x–8x), drag to pan, arrow keys to switch images, click outside or Esc to close
- **Pagination** — 100 images per page with a fixed pager
- **Rate limiting** — 3 seconds between downloads to avoid triggering abuse detection
- **Deduplication** — SQLite records collected artworks and page counts, so restarts do not re-download
- **Scheduled crawls** — 5-field Cron expression, starts a crawl automatically
- **Health check** — image-level HEALTHCHECK against `/api/health`

## Project layout

```
.
├── src/io/github/tohappybirth/pixivweb/
│   ├── WebServerLauncher.java    entry point (HTTP server + wiring)
│   ├── WebApiHandler.java        REST / SSE / static file routing
│   ├── CrawlManager.java         crawl lifecycle + event broadcast
│   ├── CrawlScheduler.java       scheduled crawls
│   ├── CronPlan.java             Cron expression parser
│   ├── PixivDownloader.java      ranking parsing and image downloads
│   ├── PixivAccountClient.java   login verification / proxy diagnostics
│   ├── PixivLoginBrowser.java    headless browser login
│   ├── ThumbnailCache.java       thumbnail generation and cache
│   ├── AppConfig.java            configuration I/O
│   ├── ArtworkDatabase.java      dedup store (SQLite)
│   ├── CrawlObserver.java        crawl event callback interface
│   └── FileTools.java            file helpers
├── resources/
│   ├── config.yml                default configuration
│   └── public/                   front-end index.html / app.js / styles.css
├── docker/
│   ├── Dockerfile                application image (multi-stage)
│   ├── headless-browser.Dockerfile  browser sidecar for login
│   ├── docker-compose.yml        compose file (parameters from .env)
│   ├── .env                      port / data directory settings
│   ├── run.sh                    build when needed, then start containers
│   ├── stop.sh                   stop and remove containers (keep data)
│   └── docker-data/              generated at runtime: Crawled/ config.yml database.db
├── build.sh                      one-shot build inside a Maven container
└── pom.xml
```

## Deployment

Requirements: network access to pixiv (or a proxy) and a pixiv account.

### Option 1: Docker Compose (recommended)

```bash
cd docker
./run.sh          # build the image if missing, then start
./run.sh -b       # rebuild and recreate containers
./stop.sh         # stop and remove containers, keep data
```

- Open `http://<host-ip>:18080/`
- `docker/docker-data/` is created on first start: `Crawled/` (images), `config.yml`, `database.db`
- `host.docker.internal:host-gateway` is added to the container, so a proxy on `127.0.0.1` is rewritten automatically

Tunables in `docker/.env`:

| Variable | Default | Description |
| --- | --- | --- |
| `HOST_PORT` | `18080` | Host port |
| `DATA_DIR` | `./docker-data` | Data directory (images / config / database) |
| `JAVA_OPTS` | `-Xms256m -Xmx512m` | JVM options |
| `TZ` | `Asia/Shanghai` | Time zone |
| `MAVEN_MIRROR` | empty | Maven mirror used during image build |

Useful commands:

```bash
docker compose -f docker/docker-compose.yml ps
docker logs -f pixiv-crawler
docker inspect -f '{{.State.Health.Status}}' pixiv-crawler
cd docker && ./run.sh -b
```

### Option 2: single container with docker run

```bash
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

`config.yml` and `database.db` must be **files**; if Docker creates them as directories the mounts fail.

### Option 3: run the JAR directly

Requires Java 17. Without Maven, use `build.sh`:

```bash
./build.sh                       # produces target/pixivcrawler-web-1.0.0.jar

mkdir -p dist
cp target/pixivcrawler-web-1.0.0.jar dist/
cp -r resources/public dist/
cp resources/config.yml dist/
cd dist && java -jar pixivcrawler-web-1.0.0.jar
```

Environment variables:

| Variable | Default | Description |
| --- | --- | --- |
| `PORT` | `8080` | HTTP port |
| `JAR_PATH` | working directory | Root for resources / config / images, must contain `public/` |

### Option 4: systemd service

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

### Option 5: Nginx reverse proxy

SSE requires proxy buffering to be disabled:

```nginx
location / {
    proxy_pass http://127.0.0.1:18080;
    proxy_http_version 1.1;
    proxy_set_header Host $host;
    proxy_buffering off;
    proxy_read_timeout 3600s;
}
```

The app has no authentication of its own; restrict access via port mapping, firewall or basic auth.

## Using the web UI

1. Settings → **Proxy**: enter host / port, use **Network check** to validate
2. Settings → **Login**: paste the `PHPSESSID` cookie, click verify; the user name and avatar appear in the header
3. **Start pages** → **Manage**: add ranking URLs (with an optional mode as folder name) and mark one as default
4. Click **Start** to crawl the default URL; logs stream on the left, new images appear on the right
5. Click any image to preview: wheel zoom, drag to pan, arrows to switch, Esc to close
6. Click **Schedule** to set a Cron expression and run crawls automatically

To get `PHPSESSID`: log in to pixiv in a browser → F12 → Application → Cookies → `https://www.pixiv.net` → copy `PHPSESSID`.

## Configuration

```yaml
proxy:
  host: ''
  port: ''

pixiv:
  phpsessid: 'YOUR-PHPSESSID-HERE'
  profile:
    name: ''          # filled in after login
    userId: ''
    account: ''
    avatarUrl: ''

crawl:
  startPages:
    - url: 'https://www.pixiv.net/ranking.php?mode=daily'
      mode: 'daily'
      default: true
  defaultUrl: 'https://www.pixiv.net/ranking.php?mode=daily'
  defaultMode: 'daily'

storage:
  savePath: '%HERE%/Crawled'

schedule:
  enabled: false
  cron: '0 3 * * *'
```

- `%HERE%` expands to the directory containing the jar
- `crawl.defaultUrl` / `crawl.defaultMode` are kept in sync with the default start page
- Most settings can also be changed in the web UI and take effect immediately

## HTTP API

| Method | Path | Description |
| --- | --- | --- |
| GET | `/` `/static/*` | Web UI and static assets |
| GET | `/api/health` | Health check |
| GET | `/api/config` | Current configuration (cookie not echoed in logs) |
| POST | `/api/config` | Save proxy settings |
| POST | `/api/login` | Verify and store PHPSESSID |
| GET | `/api/me` | Current user |
| GET | `/api/avatar` | Avatar proxy (adds Referer) |
| GET | `/api/diagnose` | Network diagnostics |
| GET | `/api/startpages` | Start page list and default URL |
| POST | `/api/startpages` | `action` = `add` / `update` / `delete` / `setDefault` |
| POST | `/api/crawl/start` | Start crawling the default URL |
| POST | `/api/crawl/stop` | Stop crawling |
| GET | `/api/crawl/status` | Crawler state |
| GET | `/api/schedule` | Schedule state |
| POST | `/api/schedule` | Save schedule (`enabled` + `cron`) |
| GET | `/api/events` | SSE event stream |
| GET | `/api/images?page=1&size=100` | Paginated image list |
| GET | `/api/images/[mode/]file` | Original image |
| GET | `/api/thumb/[mode/]file` | Cached 480px thumbnail |
| POST | `/api/login/browser/*` | Headless login browser (start / shot / input / status / close) |

## Troubleshooting

**Proxy check returns 502/503/504** — the proxy port is reachable but its exit node cannot reach pixiv; switch nodes.

**Login shows logged out / cookie expired** — `PHPSESSID` expires; copy a fresh one. The last value is restored from `config.yml` after a restart.

**Requests return 403/404** — a pixiv `Referer` is required and already sent; check the proxy node and account state, then the log stage shown in the UI.

**All crawls fail with an unexpected page structure** — pixiv serves a Next.js front end; parsing relies on `__NEXT_DATA__` and `/ajax/illust/{id}`. Adjust `PixivDownloader.java` when pixiv changes its markup.

**Container reports unhealthy** — inspect `docker logs pixiv-crawler` for port conflicts, broken config or data directory permissions.
