#!/bin/bash
# 把 .srcstage 打成 assets 用的 tar.gz
set -euo pipefail
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

ROOT="${1:-$(cd "$(dirname "$0")/../../.." && pwd)}"
STAGE="$ROOT/.srcstage"
OUT="$ROOT/rootfs/bililearn-src.tar.gz"

[ -d "$STAGE" ] || { echo "先跑 stage-src.sh"; exit 1; }
mkdir -p "$(dirname "$OUT")"

cd "$STAGE"
tar -czf "$OUT" .
ls -lh "$OUT"
echo "SRC-PACK-DONE"
