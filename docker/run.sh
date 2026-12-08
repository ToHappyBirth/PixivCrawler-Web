#!/usr/bin/env bash
# 启动 PixivCrawler Web (应用 + 登录浏览器旁车)
# 用法: ./run.sh [-b|--build]   -b 重新构建镜像并强制重建容器
set -euo pipefail

cd "$(cd "$(dirname "$0")" && pwd)"

FORCE_BUILD=0
if [[ "${1:-}" == "-b" || "${1:-}" == "--build" ]]; then
    FORCE_BUILD=1
fi

log()  { echo -e "\033[1;34m[run]\033[0m $*"; }
ok()   { echo -e "\033[1;32m✓\033[0m $*"; }
fail() { echo -e "\033[1;31m✗\033[0m $*"; exit 1; }

command -v docker >/dev/null 2>&1 || fail "docker 未安装"
if docker compose version >/dev/null 2>&1; then
    COMPOSE="docker compose"
elif command -v docker-compose >/dev/null 2>&1; then
    COMPOSE="docker-compose"
else
    fail "docker compose 未安装"
fi
compose() { $COMPOSE -f docker-compose.yml "$@"; }

# compose 自己会读 .env, 这里再取少量值用于建占位文件和打印地址
env_get() { sed -n "s/^[[:space:]]*$1=//p" .env | tail -1 | sed -e 's/^"//' -e 's/"$//'; }
PORT="$(env_get HOST_PORT)"; PORT="${PORT:-18080}"
DATA_DIR="$(env_get DATA_DIR)"; DATA_DIR="${DATA_DIR:-./docker-data}"
[[ "$DATA_DIR" = /* ]] || DATA_DIR="$PWD/${DATA_DIR#./}"

# bind mount 目标必须是文件, 否则 Docker 会把它建成目录
ensure_file() {
    local f="$1" src="${2:-}"
    [[ -f "$f" ]] && return 0
    [[ -d "$f" ]] && rm -rf "$f"
    if [[ -n "$src" ]]; then cp "$src" "$f"; else : > "$f"; fi
    log "初始化文件: ${f#$PWD/}"
}
mkdir -p "$DATA_DIR/Crawled"
ensure_file "$DATA_DIR/config.yml" ../resources/config.yml
ensure_file "$DATA_DIR/database.db"

# -b: 构建镜像并强制重建容器; 否则仅镜像缺失时构建, 容器只启动不重建
if [[ $FORCE_BUILD -eq 1 ]]; then
    log "构建镜像 pixiv-crawler / pixiv-browser ..."
    compose build
    ok "镜像构建完成"
    log "强制重建容器 ..."
    compose up -d --remove-orphans --force-recreate
elif ! docker image inspect pixiv-crawler:latest >/dev/null 2>&1 \
     || ! docker image inspect pixiv-browser:latest >/dev/null 2>&1; then
    log "构建缺失的镜像 ..."
    compose build
    ok "镜像构建完成"
    log "启动容器 ..."
    compose up -d --remove-orphans
else
    log "启动容器 ..."
    compose up -d --remove-orphans
fi

sleep 3
compose ps
echo
ok "访问地址:  http://127.0.0.1:${PORT}/"
echo "   查看日志:  docker logs -f pixiv-crawler"
echo "   停止容器:  $PWD/stop.sh"
echo "   数据目录:  $DATA_DIR"
