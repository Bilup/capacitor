#!/usr/bin/env bash
#
# 构建 Web 产物并放进 APK 的 assets。
#
# 之所以把这一步放在 CI 而不是本地：pnpm install + webpack 构建 scratch-gui
# 要拉几百 MB 依赖、跑几分钟，且对 Node 版本敏感。本地只改代码，产物交给 CI 出。
#
# 环境变量：
#   BILUP_GUI_REPO  Web 仓库地址，默认 https://github.com/Bilup/scratch-gui.git
#   BILUP_GUI_REF   分支或 tag，默认 develop
#   BILUP_GIT_TOKEN 私有仓库时提供（会拼进 clone URL）
#
# 产物：
#   app/src/main/assets/www/   ← scratch-gui 的 build 目录 + 常驻的 bilup-bridge.js
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

GUI_REF="${BILUP_GUI_REF:-develop}"
GUI_REPO="${BILUP_GUI_REPO:-https://github.com/Bilup/scratch-gui.git}"
SRC="$ROOT/.web-src"
OUT="$ROOT/app/src/main/assets/www"

if [ -n "${BILUP_GIT_TOKEN:-}" ]; then
  CLONE_URL="$(printf '%s' "$GUI_REPO" | sed "s#https://#https://x-access-token:${BILUP_GIT_TOKEN}@#")"
else
  CLONE_URL="$GUI_REPO"
fi

echo "==> Web 源码：$GUI_REPO @ $GUI_REF"

if [ -d "$SRC/.git" ]; then
  git -C "$SRC" remote set-url origin "$CLONE_URL"
  git -C "$SRC" fetch --depth 1 origin "$GUI_REF"
  git -C "$SRC" checkout -q FETCH_HEAD
else
  git clone --depth 1 --branch "$GUI_REF" --single-branch "$CLONE_URL" "$SRC"
fi

echo "==> 安装依赖"
cd "$SRC"
if command -v corepack >/dev/null 2>&1; then
  corepack enable >/dev/null 2>&1 || true
fi
# --frozen-lockfile：锁文件不一致直接失败，而不是悄悄升级依赖。
# 构建期依赖漂移是"昨天还能打包今天就不行"最常见的原因。
pnpm install --frozen-lockfile --prefer-offline

echo "==> 构建"
pnpm run build

BUILD_DIR=""
for cand in build dist; do
  if [ -f "$SRC/$cand/index.html" ]; then BUILD_DIR="$SRC/$cand"; break; fi
done
if [ -z "$BUILD_DIR" ]; then
  echo "!! 没有找到构建产物（build/index.html 或 dist/index.html）" >&2
  exit 1
fi

echo "==> 同步到 assets（保留 bilup-bridge.js）"
mkdir -p "$OUT"
find "$OUT" -mindepth 1 ! -name 'bilup-bridge.js' -delete 2>/dev/null || true
cp -R "$BUILD_DIR/." "$OUT/"

if [ ! -f "$OUT/bilup-bridge.js" ]; then
  echo "!! assets/www/bilup-bridge.js 丢失，桥会失效" >&2
  exit 1
fi

SIZE=$(du -sh "$OUT" | cut -f1)
COUNT=$(find "$OUT" -type f | wc -l | tr -d ' ')
echo "==> 完成：$COUNT 个文件，$SIZE"
