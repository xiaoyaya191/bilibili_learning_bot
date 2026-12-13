#!/bin/bash
# 从 termux 仓库取 proot + 依赖，解包到 $OUT/x_<abi>/
set -eu
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

ROOT="${1:-$(cd "$(dirname "$0")/../../.." && pwd)}"
OUT="$ROOT/proot"
BASE=https://packages.termux.dev/apt/termux-main
mkdir -p "$OUT"; cd "$OUT"

fetch() { [ -f "$2" ] || curl -fsSL "$BASE/$1" -o "$2"; }

for A in aarch64 x86_64; do
  fetch "pool/main/p/proot/proot_5.1.107.105_$A.deb"                   "proot_$A.deb"
  fetch "pool/main/libt/libtalloc/libtalloc_2.5.0_$A.deb"              "libtalloc_$A.deb"
  fetch "pool/main/liba/libandroid-shmem/libandroid-shmem_0.7_$A.deb"  "libshmem_$A.deb"
  rm -rf "x_$A"; mkdir -p "x_$A"
  dpkg-deb -x "proot_$A.deb"     "x_$A"
  dpkg-deb -x "libtalloc_$A.deb" "x_$A"
  dpkg-deb -x "libshmem_$A.deb"  "x_$A"
  echo "$A: $(find "x_$A" -type f | wc -l) files"
done
echo "FETCH-PROOT-DONE"
