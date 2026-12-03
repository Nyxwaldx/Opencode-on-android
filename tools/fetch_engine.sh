#!/usr/bin/env bash
# 下载指定版本的 OpenCode arm64-musl 引擎，并压缩成 assets/opencode.gz。
#
# OpenCode 2.x 只发布在 GitHub Releases（npm 上的 opencode-ai 停在 1.19.6）。
# 用法：bash tools/fetch_engine.sh [版本号]   默认 2.4.4
set -euo pipefail

VERSION="${1:-2.4.4}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ASSETS="$ROOT/app/src/main/assets"
URL="https://github.com/anomalyco/opencode/releases/download/v${VERSION}/opencode-linux-arm64-musl.tar.gz"

mkdir -p "$ASSETS"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

echo "==> 下载 $URL"
curl -fL --retry 3 -C - -o "$TMP/oc.tar.gz" "$URL"

echo "==> 解压"
tar xzf "$TMP/oc.tar.gz" -C "$TMP"
[ -f "$TMP/opencode" ] || { echo "包内没有 opencode 二进制"; exit 1; }
file "$TMP/opencode" | grep -q "ARM aarch64" || echo "警告：不是 aarch64 二进制，请确认版本"

echo "==> 压缩为 assets/opencode.gz"
gzip -9 -n -c "$TMP/opencode" > "$ASSETS/opencode.gz"
ls -lh "$ASSETS/opencode.gz"
echo "==> 完成。现在可以运行：bash tools/build_apk.sh"
