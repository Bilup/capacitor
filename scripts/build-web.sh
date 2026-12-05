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
node -v
PNPM_VERSION="${BILUP_PNPM_VERSION:-10.33.0}"
if command -v pnpm >/dev/null 2>&1; then
  pnpm -v
else
  # 只有在 pnpm 缺失时才用 corepack 兜底，并且锁到指定版本。
  # 反过来（无条件 corepack enable）会在 CI 里把 action 装好的 pnpm 换掉，
  # 而 corepack 在没有 packageManager 字段时会自己挑一个版本 —— 结果就是
  # "本地 10.33 装出来的依赖树" 和 "CI 上另一个版本" 不一致。
  echo "==> 未找到 pnpm，用 corepack 启用 pnpm@${PNPM_VERSION}"
  corepack enable >/dev/null 2>&1 || true
  corepack prepare "pnpm@${PNPM_VERSION}" --activate >/dev/null 2>&1 || true
  pnpm -v || true
fi

# --frozen-lockfile：锁文件不一致直接失败，避免构建期依赖悄悄漂移。
# 但这个仓库的上游有时会先改 package.json 再补锁文件，那种情况下不能让整条流水线陪葬，
# 所以失败后回退为普通安装并明确告警（而不是静默降级）。
#
# 注意 pnpm 10 起，在 CI 环境（CI=true）下 install 默认就带 frozen-lockfile，
# 所以回退时必须显式加 --no-frozen-lockfile，否则第二次尝试还是会被同一条规则挡下。
if pnpm install --frozen-lockfile --prefer-offline; then
  :
else
  echo "!! --frozen-lockfile 失败（lockfile 与 package.json 不同步），回退为普通安装" >&2
  pnpm install --no-frozen-lockfile --prefer-offline
fi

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
