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
# 记录摘要，构建时会被塞进 BuildConfig.SRC_VERSION，
# 应用靠它决定升级后要不要重解源码
sha256sum "$OUT" | cut -d' ' -f1 > "$OUT.sha256"
ls -lh "$OUT"
echo "sha256: $(cat "$OUT.sha256")"
echo "SRC-PACK-DONE"
