#!/usr/bin/env bash
# 停止并删除 PixivCrawler-Web 容器 (数据目录保留)
set -euo pipefail

cd "$(cd "$(dirname "$0")" && pwd)"

if docker compose version >/dev/null 2>&1; then
    COMPOSE="docker compose"
else
    COMPOSE="docker-compose"
fi

$COMPOSE -f docker-compose.yml down
DATA_DIR="$(sed -n 's/^DATA_DIR=//p' .env | tail -1)"
echo -e "\033[1;32m✓\033[0m 容器已停止并删除, 数据保留在 ${DATA_DIR:-./docker-data}"
