#!/bin/bash
# Build a proot rootfs for BiliLearn. Usage: wsl_build_rootfs.sh <arch: arm64|amd64>
# Builds inside the WSL filesystem (D: is mounted nodev, debootstrap needs mknod),
# then copies only the compressed tarball out to /mnt/d.
set -euo pipefail
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
export DEBIAN_FRONTEND=noninteractive

ARCH="${1:?usage: $0 arm64|amd64}"
case "$ARCH" in
  arm64) QEMU=/usr/bin/qemu-aarch64-static ;;
  amd64) QEMU="" ;;
  *) echo "unsupported arch $ARCH"; exit 1 ;;
esac

BUILD="$HOME/bbroot"
OUTDIR=/mnt/d/dsh/work/bbbot/rootfs
RFS="$BUILD/fs-$ARCH"
REQ=/mnt/d/dsh/work/bbbot/src_a/requirements.txt
SUITE=bookworm
MIRROR=http://deb.debian.org/debian

mkdir -p "$OUTDIR" "$BUILD"
sudo rm -rf "$RFS"
sudo mkdir -p "$RFS"

say() { printf '\n==> %s\n' "$*"; }

# binfmt 注册在 WSL 重启后会丢，每次构建前确保存在
ensure_binfmt() {
  [ -n "$QEMU" ] || return 0
  if [ ! -e /proc/sys/fs/binfmt_misc/qemu-aarch64 ]; then
    sudo mount -t binfmt_misc binfmt_misc /proc/sys/fs/binfmt_misc 2>/dev/null || true
    if [ ! -e /proc/sys/fs/binfmt_misc/qemu-aarch64 ]; then
      sudo sh -c "printf '%s\n' ':qemu-aarch64:M::\x7f\x45\x4c\x46\x02\x01\x01\x00\x00\x00\x00\x00\x00\x00\x00\x00\x02\x00\xb7\x00:\xff\xff\xff\xff\xff\xff\xff\x00\xff\xff\xff\xff\xff\xff\xff\xff\xfe\xff\xff\xff:/usr/bin/qemu-aarch64-static:CF' > /proc/sys/fs/binfmt_misc/register"
    fi
  fi
  [ -e /proc/sys/fs/binfmt_misc/qemu-aarch64 ] || { echo "qemu-aarch64 binfmt registration failed"; exit 1; }
  echo "binfmt qemu-aarch64: enabled"
}

ensure_binfmt

say "debootstrap $ARCH $SUITE -> $RFS"
sudo debootstrap --arch="$ARCH" --variant=minbase --foreign \
  --include=ca-certificates "$SUITE" "$RFS" "$MIRROR" 2>&1 | tail -4

if [ -n "$QEMU" ]; then
  sudo cp "$QEMU" "$RFS/usr/bin/"
fi
say "second stage"
sudo chroot "$RFS" /debootstrap/debootstrap --second-stage 2>&1 | tail -4

say "mount pseudo fs"
sudo mount --bind /proc "$RFS/proc"
sudo mount --bind /sys  "$RFS/sys"
sudo mount --bind /dev  "$RFS/dev"
cleanup() {
  sudo umount "$RFS/dev" 2>/dev/null || true
  sudo umount "$RFS/sys" 2>/dev/null || true
  sudo umount "$RFS/proc" 2>/dev/null || true
}
trap cleanup EXIT

# 构建阶段需要 DNS 才能 apt/pip。但绝对不能把构建机的 resolv.conf 带进镜像：
# WSL 里是 10.255.255.254 这种虚拟网关地址，到了手机上根本不解析。
# 这里只在构建时临时写入，打包前会删掉，运行时由 app 用系统 DNS 覆盖。
sudo sh -c "printf 'nameserver 223.5.5.5\nnameserver 223.6.6.6\n' > '$RFS/etc/resolv.conf'"

say "apt install python3 pip ffmpeg"
sudo chroot "$RFS" /bin/bash -lc '
set -e
apt-get update -qq
apt-get install -y -qq --no-install-recommends \
  python3 python3-pip ffmpeg tzdata \
  libjpeg62-turbo zlib1g libxml2 libxslt1.1 libffi8 >/dev/null
python3 --version
' 2>&1 | tail -6

say "pip install requirements"
sudo cp "$REQ" "$RFS/tmp/requirements.txt"
sudo chroot "$RFS" /bin/bash -lc '
set -e
python3 -m pip install --break-system-packages --no-cache-dir -q --upgrade pip wheel setuptools
python3 -m pip install --break-system-packages --no-cache-dir -r /tmp/requirements.txt 2>&1 | tail -20
echo "--- native module import check ---"
for m in aiohttp lxml PIL yaml pydantic_core brotli psutil markupsafe; do
python3 - "$m" <<PY
import importlib,sys
try:
    importlib.import_module(sys.argv[1]); print("  OK   ", sys.argv[1])
except Exception as e:
    print("  FAIL ", sys.argv[1], type(e).__name__, str(e)[:80])
PY
done
' 2>&1 | tail -35

say "trim"
sudo chroot "$RFS" /bin/bash -lc '
apt-get clean
rm -rf /var/lib/apt/lists/* /tmp/* /var/tmp/* /usr/share/doc/* /usr/share/man/* /usr/share/locale/* /usr/share/info/* /root/.cache
# 预编译 pyc，省掉首次启动时的编译开销
python3 -m compileall -q /usr/lib/python3* >/dev/null 2>&1 || true
' >/dev/null 2>&1 || true
sudo rm -f "$RFS/usr/bin/qemu-aarch64-static"
# 构建期用的公共 DNS 不能带进镜像，运行时由 app 按设备实际网络重写
sudo sh -c "printf '# rewritten at launch by BiliLearn\nnameserver 223.5.5.5\nnameserver 223.6.6.6\n' > '$RFS/etc/resolv.conf'"

cleanup
trap - EXIT

say "size"
sudo du -sh "$RFS" | sed 's/^/    /'

say "pack -> $OUTDIR/rootfs-$ARCH.zip"
sudo rm -f "$OUTDIR/rootfs-$ARCH.zip"
sudo apt-get install -y -qq zip >/dev/null 2>&1 || true
# zip 在大 rootfs 上会吃爆内存（实测 824MB 目录吃掉 6GB 被 OOM kill）。
# 改成先打包到 WSL 本地磁盘（避免跨盘开销），再把文件拷出来。
ZIPTMP="$BUILD/rootfs-$ARCH.zip"
sudo rm -f "$ZIPTMP"
( cd "$RFS" && sudo zip -qr -1 "$ZIPTMP" . )
sudo chmod 644 "$ZIPTMP"
cp "$ZIPTMP" "$OUTDIR/rootfs-$ARCH.zip"
ls -lh "$OUTDIR/rootfs-$ARCH.zip"
echo "BUILD-DONE $ARCH"
