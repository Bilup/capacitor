#!/usr/bin/env bash
#
# 静态校验。CI 的第一道关卡，本地也能直接跑。
#
# 为什么需要它：本工程的"能构建"最终由 CI 证明，但在推上去之前必须先把
# 语法级、引用级的问题挡掉 —— 否则一次构建失败要等 5 分钟才知道原因。
#
# 覆盖范围（诚实说明）：
#   ✓ XML 是否是良构的（manifest / 资源）
#   ✓ JSON 是否合法
#   ✓ JS 语法（node --check）
#   ✓ Java **语法**（javac 解析 + 过滤掉"找不到 Android 类"这类预期错误）
#   ✗ Java 的符号解析 / 方法签名 —— 需要 android.jar，只能在 CI 里验
#   ✗ Gradle 脚本 —— 需要 AGP，只能在 CI 里验
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT" || exit 1

FAIL=0
ok()   { printf '  \033[32m✓\033[0m %s\n' "$*"; }
bad()  { printf '  \033[31m✗\033[0m %s\n' "$*"; FAIL=1; }
warn() { printf '  \033[33m!\033[0m %s\n' "$*"; }
section() { printf '\n\033[1m%s\033[0m\n' "$*"; }

# ---------------------------------------------------------------- 1. 必需文件
section "1. 结构完整性"
REQUIRED=(
  "settings.gradle"
  "build.gradle"
  "gradle.properties"
  "gradlew"
  "gradle/wrapper/gradle-wrapper.jar"
  "gradle/wrapper/gradle-wrapper.properties"
  "app/build.gradle"
  "app/src/main/AndroidManifest.xml"
  "app/src/main/assets/www/index.html"
  "app/src/main/assets/www/bilup-bridge.js"
)
for f in "${REQUIRED[@]}"; do
  if [ -f "$f" ]; then ok "$f"; else bad "缺少 $f"; fi
done

# ---------------------------------------------------------------- 2. XML
section "2. XML 良构性"
xml_check() {
  if command -v python3 >/dev/null 2>&1; then
    python3 - "$1" <<'PY'
import sys, xml.dom.minidom
try:
    xml.dom.minidom.parse(sys.argv[1])
except Exception as e:
    print(e)
    sys.exit(1)
PY
  elif command -v powershell >/dev/null 2>&1; then
    powershell -NoProfile -Command "try { [xml](Get-Content -Raw '$1') | Out-Null } catch { exit 1 }"
  else
    return 2
  fi
}
while IFS= read -r f; do
  xml_check "$f"
  case $? in
    0) ok "$f" ;;
    2) warn "无 XML 校验器，跳过 $f" ;;
    *) bad "XML 不合法：$f" ;;
  esac
done < <(find app/src/main -name '*.xml' | sort)

# ---------------------------------------------------------------- 3. JSON
section "3. JSON 合法性"
if command -v node >/dev/null 2>&1; then
  found=0
  while IFS= read -r f; do
    found=1
    if node -e "JSON.parse(require('fs').readFileSync(process.argv[1],'utf8'))" "$f" 2>/dev/null; then
      ok "$f"
    else
      bad "JSON 不合法：$f"
    fi
  done < <(find . -name '*.json' -not -path './.git/*' -not -path './node_modules/*' -not -path './app/build/*' | sort)
  [ "$found" -eq 0 ] && warn "没有 JSON 文件"
else
  warn "无 node，跳过"
fi

# ---------------------------------------------------------------- 4. JS
section "4. JS 语法"
if command -v node >/dev/null 2>&1; then
  while IFS= read -r f; do
    if node --check "$f" 2>/dev/null; then ok "$f"; else bad "JS 语法错误：$f"; fi
  done < <(find app/src/main/assets -name '*.js' | sort)
else
  warn "无 node，跳过"
fi

# ---------------------------------------------------------------- 5. Java 语法
section "5. Java 语法"
if command -v javac >/dev/null 2>&1; then
  TMP="$(mktemp -d)"
  mapfile -t JAVAS < <(find app/src/main/java -name '*.java' | sort)
  if [ "${#JAVAS[@]}" -eq 0 ]; then
    bad "app/src/main/java 下没有 Java 文件"
  else
    # -J-Duser.language=en：强制英文错误信息，否则中文环境下的 "错误:" 会绕过下面的 grep
    javac -J-Duser.language=en -J-Duser.country=US \
          -proc:none -nowarn -Xmaxerrs 10000 -d "$TMP" "${JAVAS[@]}" >"$TMP/out.txt" 2>&1 || true

    # 没有 android.jar，符号解析必然全线失败。这里只揪**语法级**错误，
    # 其余（找不到符号 / 包不存在）属于预期噪声，统计一下供参考。
    SYNTAX='expected|illegal start|unclosed|reached end of file|not a statement|invalid method declaration|class, interface|malformed|illegal character'
    if grep -E 'error:' "$TMP/out.txt" | grep -Eiq "$SYNTAX"; then
      bad "存在 Java 语法错误："
      grep -E 'error:' "$TMP/out.txt" | grep -Ei "$SYNTAX" | head -20 | sed 's/^/      /'
    else
      noise=$(grep -cE 'error:' "$TMP/out.txt" || true)
      ok "语法层面通过（预期噪声 ${noise} 条：找不到 Android 符号）"
      printf '      %s\n' "${#JAVAS[@]} 个文件已解析"
    fi
  fi
  # 临时目录留在系统 temp 里即可（沙箱下删不掉，也不值得为此加复杂度）
else
  warn "无 javac，跳过"
fi

# ---------------------------------------------------------------- 6. 一致性
section "6. 配置一致性"
NS=$(grep -oE "namespace '[^']+'" app/build.gradle | sed "s/namespace '//; s/'//")
APPID=$(grep -oE "applicationId '[^']+'" app/build.gradle | sed "s/applicationId '//; s/'//")
[ -n "$NS" ] && ok "namespace = $NS" || bad "app/build.gradle 缺少 namespace"
[ -n "$APPID" ] && ok "applicationId = $APPID" || bad "app/build.gradle 缺少 applicationId"

if grep -qE "android:name=\"\.BilupApp\"" app/src/main/AndroidManifest.xml && [ -f app/src/main/java/"${NS//.//}"/BilupApp.java ]; then
  ok "BilupApp 已声明且存在"
else
  bad "BilupApp 声明与文件不一致"
fi
for act in GuardActivity EditorActivity; do
  if grep -q "android:name=\"\.$act\"" app/src/main/AndroidManifest.xml && [ -f app/src/main/java/"${NS//.//}"/$act.java ]; then
    ok "$act 已声明且存在"
  else
    bad "$act 声明与文件不一致"
  fi
done

# 守护进程里绝不能出现 WebView —— 这是整个双进程设计的地基
# 只检查"代码里的 WebView"，注释里提到它不算（设计说明本来就要提）
if grep -nE '(^|[^A-Za-z])WebView([^A-Za-z]|$)' app/src/main/java/"${NS//.//}"/GuardActivity.java \
     | grep -vqE ':[[:space:]]*(\*|//)'; then
  bad "GuardActivity 引用了 WebView（守护进程必须保持轻量）"
else
  ok "GuardActivity 不含 WebView 引用"
fi

section "结果"
if [ "$FAIL" -eq 0 ]; then
  printf '\033[32m全部通过\033[0m\n'
else
  printf '\033[31m存在失败项，见上\033[0m\n'
fi
exit "$FAIL"
