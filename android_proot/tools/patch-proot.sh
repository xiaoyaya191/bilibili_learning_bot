#!/bin/bash
# 把 termux 的 proot 改造成能在 Android app 的 nativeLibraryDir 里跑：
#   - rpath 改成 $ORIGIN（库和可执行文件同目录）
#   - NEEDED 里的 libtalloc.so.2 改成 libtalloc.so（jniLibs 只包 lib*.so）
#   - libandroid-shmem.so 改名成 libandroid_shmem.so（避免连字符）
set -eu
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

ROOT="${1:-$(cd "$(dirname "$0")/../../.." && pwd)}"
OUT="$ROOT/proot"
cd "$OUT"

command -v patchelf >/dev/null 2>&1 || { echo "需要 patchelf"; exit 1; }

for A in aarch64 x86_64; do
  SRC="x_$A/data/data/com.termux/files/usr"
  DST="out_$A"
  rm -rf "$DST"; mkdir -p "$DST"

  cp "$SRC/bin/proot"               "$DST/libproot.so"
  cp "$SRC/libexec/proot/loader"    "$DST/libproot_loader.so"
  cp "$SRC/lib/libtalloc.so.2.5.0"  "$DST/libtalloc.so"
  cp "$SRC/lib/libandroid-shmem.so" "$DST/libandroid_shmem.so"

  for f in "$DST"/*; do patchelf --set-rpath '$ORIGIN' "$f"; done
  patchelf --replace-needed libtalloc.so.2        libtalloc.so        "$DST/libproot.so"
  patchelf --replace-needed libandroid-shmem.so   libandroid_shmem.so "$DST/libproot.so"

  echo "--- $A ---"
  readelf -d "$DST/libproot.so" | grep -E "NEEDED|RUNPATH" | sed 's/^/  /'
done
echo "PATCH-PROOT-DONE"
