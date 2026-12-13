#!/bin/bash
# 把运行必需的 Python 源码摊到 .srcstage（不含二进制、测试、CI 配置）。
# CI 里会在这一层再做 ES5 降级，然后交给 pack-src.sh 打包。
set -euo pipefail
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

ROOT="${1:-$(cd "$(dirname "$0")/../../.." && pwd)}"   # 仓库根
SRC="$ROOT"
STAGE="$ROOT/.srcstage"

cd "$SRC"
rm -rf "$STAGE"; mkdir -p "$STAGE"
tar -cf - \
  --exclude='.git' \
  --exclude='android' \
  --exclude='android_proot' \
  --exclude='release-assets' \
  --exclude='app-icons' \
  --exclude='tests' \
  --exclude='dev_refs' \
  --exclude='__pycache__' \
  --exclude='*.pyc' \
  --exclude='.github' \
  --exclude='project_intro*.html' \
  --exclude='*.apk' \
  main.py web_panel.py web_panel.html config.example.json VERSION version_info.txt \
  api brain cli core knowledge ob_bridge persona security services \
  templates utils xingye_bot assets 2>/dev/null | tar -xf - -C "$STAGE"

echo "staged $(du -sh "$STAGE" | cut -f1) into $STAGE"
