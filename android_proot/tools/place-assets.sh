#!/bin/bash
# 把产物放进 Gradle 的 flavor assets 目录。
#
# 用法: place-assets.sh [产物根目录] [工程根目录]
#   产物根目录默认是仓库根（含 rootfs/ 与 proot/）
#   工程根目录默认是 <仓库根>/android_proot
set -euo pipefail

BUILD="${1:-$(cd "$(dirname "$0")/../../.." && pwd)}"
PROJ="${2:-$(cd "$(dirname "$0")/.." && pwd)}"
APP="$PROJ/app/src"

mkdir -p "$APP/arm64/assets" "$APP/x64/assets" "$APP/main/assets-common" \
         "$APP/main/jniLibs/arm64-v8a" "$APP/main/jniLibs/x86_64"

[ -f "$BUILD/rootfs/rootfs-arm64.tar.gz" ] && \
  cp "$BUILD/rootfs/rootfs-arm64.tar.gz" "$APP/arm64/assets/rootfs.bin"
[ -f "$BUILD/rootfs/rootfs-amd64.tar.gz" ] && \
  cp "$BUILD/rootfs/rootfs-amd64.tar.gz" "$APP/x64/assets/rootfs.bin"
[ -f "$BUILD/rootfs/bililearn-src.tar.gz" ] && \
  cp "$BUILD/rootfs/bililearn-src.tar.gz" "$APP/main/assets-common/bililearn-src.bin"
# 源码摘要，构建时读进 BuildConfig.SRC_VERSION
[ -f "$BUILD/rootfs/bililearn-src.tar.gz.sha256" ] && \
  cp "$BUILD/rootfs/bililearn-src.tar.gz.sha256" "$APP/main/assets-common/bililearn-src.sha256"

cp "$BUILD"/proot/out_aarch64/*.so "$APP/main/jniLibs/arm64-v8a/" 2>/dev/null || true
cp "$BUILD"/proot/out_x86_64/*.so  "$APP/main/jniLibs/x86_64/"  2>/dev/null || true

echo "placed:"
du -sh "$APP/arm64/assets" "$APP/x64/assets" "$APP/main/assets-common" 2>/dev/null
echo "  jniLibs/arm64-v8a: $(ls -1 "$APP/main/jniLibs/arm64-v8a" 2>/dev/null | wc -l) files"
echo "  jniLibs/x86_64:    $(ls -1 "$APP/main/jniLibs/x86_64" 2>/dev/null | wc -l) files"
