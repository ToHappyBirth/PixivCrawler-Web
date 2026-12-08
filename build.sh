#!/usr/bin/env bash
# ============================================================================
# PixivCrawler Web 一键编译脚本
#
# 由于宿主机可能没有 maven, 此脚本用官方 maven 镜像在临时容器内编译,
# 然后把编译产物 (fat jar) 输出到本地 target/ 目录。
#
# 产物:
#   target/pixivcrawler-web-1.0.0.jar      fat jar
#   target/original-pixivcrawler-web-1.0.0.jar  原始未合并 jar
#
# 依赖: docker (宿主机不需要安装 maven / jdk)
# ============================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
MIRROR="${MIRROR:-}"           # 可设 MIRROR=https://mirrors.aliyun.com/repository/public 加速
MVN_IMAGE="${MVN_IMAGE:-maven:3.9-eclipse-temurin-17-alpine}"

log()  { echo -e "\033[1;34m[build]\033[0m $*"; }
ok()   { echo -e "\033[1;32m✓\033[0m $*"; }
fail() { echo -e "\033[1;31m✗\033[0m $*"; exit 1; }

command -v docker >/dev/null 2>&1 || fail "docker 未安装"
docker info >/dev/null 2>&1 || fail "docker daemon 未运行"

cd "$SCRIPT_DIR"

log "项目根:  $SCRIPT_DIR"
log "Maven 镜像: $MVN_IMAGE"
if [[ -n "$MIRROR" ]]; then
    log "Maven 镜像仓库: $MIRROR"
fi
echo

# --- 可选: 生成阿里源 settings.xml ---
SETTINGS_ARGS=()
if [[ -n "$MIRROR" ]]; then
    SETTINGS_XML="$SCRIPT_DIR/.mvn-settings.xml"
    mkdir -p "$(dirname "$SETTINGS_XML")"
    cat > "$SETTINGS_XML" <<EOF
<settings xmlns="http://maven.apache.org/SETTINGS/1.0.0">
  <mirrors>
    <mirror>
      <id>aliyun</id>
      <mirrorOf>*</mirrorOf>
      <url>$MIRROR</url>
    </mirror>
  </mirrors>
</settings>
EOF
    SETTINGS_ARGS+=(-v "$SETTINGS_XML:/root/.m2/settings.xml:ro")
fi

# --- 临时 Maven 仓库, 加速二次编译 ---
MVN_CACHE_DIR="${MVN_CACHE_DIR:-$HOME/.m2-cache-pixiv}"
mkdir -p "$MVN_CACHE_DIR"

# --- 拉取 maven 镜像 (静默) ---
log "准备 Maven 镜像 (首次会拉取, 约 300MB)..."
docker pull "$MVN_IMAGE" 2>/dev/null || true

# --- 执行编译 ---
CONTAINER_NAME="pixiv-build-$$"
log "启动临时编译容器 $CONTAINER_NAME ..."
echo

docker run --rm --name "$CONTAINER_NAME" \
    -v "$SCRIPT_DIR:/src" \
    -v "$MVN_CACHE_DIR:/root/.m2" \
    "${SETTINGS_ARGS[@]}" \
    -w /src \
    "$MVN_IMAGE" \
    mvn --batch-mode -DskipTests clean package

echo
ok "Maven 编译完成"
echo

# --- 打印产物位置和大小 ---
JAR="$SCRIPT_DIR/target/pixivcrawler-web-1.0.0.jar"
ORIG="$SCRIPT_DIR/target/original-pixivcrawler-web-1.0.0.jar"

if [[ ! -f "$JAR" ]]; then
    fail "未找到编译产物: $JAR"
fi

JAR_SIZE=$(du -h "$JAR" | cut -f1)
ORIG_SIZE=$(du -h "$ORIG" 2>/dev/null | cut -f1 || echo "N/A")

echo "=============================================="
echo "  编译产物"
echo "=============================================="
printf '  %-40s %s\n' "fat jar"     "$JAR ($JAR_SIZE)"
printf '  %-40s %s\n' "original jar" "$ORIG ($ORIG_SIZE)"
echo
echo "  位置: $SCRIPT_DIR/target/"
echo
echo "  直接运行:"
echo "    java -jar target/pixivcrawler-web-1.0.0.jar"
echo
echo "  构建 Docker 镜像并启动:"
echo "    cd docker && ./run.sh -b"
echo "=============================================="
