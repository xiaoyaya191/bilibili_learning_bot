#!/bin/bash
# 打包已构建的 rootfs 为 tar.gz（流式，内存占用恒定，避免 zip 的 OOM）
# Android 侧用 GZIPInputStream + 手写 tar 解析。
set -euo pipefail
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
ARCH="${1:?usage: $0 arm64|amd64}"
BUILD="$HOME/bbroot"
RFS="$BUILD/fs-$ARCH"
OUTDIR=/mnt/d/dsh/work/bbbot/rootfs

sudo rm -f "$RFS/usr/bin/qemu-aarch64-static"
sudo chroot "$RFS" /bin/bash -lc '
rm -rf /tmp/* /var/tmp/* /var/lib/apt/lists/* /root/.cache 2>/dev/null
python3 -m compileall -q /usr/lib/python3* >/dev/null 2>&1 || true
' >/dev/null 2>&1 || true

echo "==> rootfs size: $(sudo du -sh "$RFS" | cut -f1)"

mkdir -p "$OUTDIR"
OUT="$OUTDIR/rootfs-$ARCH.tar.gz"
sudo rm -f "$OUT"

echo "==> tar.gz streaming (gzip -1, 恒定内存)"
# --numeric-owner 保留数字 uid/gid；-C 进入 rootfs，打包内容为 ./
# gzip -1 速度快，压缩率对之后的解压时长更友好
sudo tar -C "$RFS" --numeric-owner -cf - . | gzip -1 > "$OUT"
ls -lh "$OUT"
echo "PACK-DONE $ARCH"
