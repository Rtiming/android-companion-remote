#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# 编译内核 + 全部模块，并跑自测。
#
# **刻意不用 Gradle**：这一层是纯 Kotlin/JVM，没有任何 Android 依赖，
# 拉一整套 AGP + Compose 只为编译几十个文件不划算，而且 Gradle 缓存会落到内置盘
# （这台 Mac 内置盘紧张，重型东西一律走外置盘）。
# 等真要建 Gradle 工程时，
# 再引入 Gradle，届时把 GRADLE_USER_HOME 指到外置盘。
#
# **源文件靠 glob 收集，不靠名单**：新增一个模块 = 新建目录，本脚本不用改。
set -euo pipefail
case "${1:-}" in
  ""|--if-available) ;;
  *) echo 'Usage: build.sh [--if-available]' >&2; exit 2 ;;
esac
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
AS="${ANDROID_STUDIO_APP:?Set ANDROID_STUDIO_APP to an Android Studio app bundle (kotlinc is taken from it)}"
KOTLINC="$AS/Contents/plugins/Kotlin/kotlinc/bin/kotlinc"
export JAVA_HOME="${JAVA_HOME:-$AS/Contents/jbr/Contents/Home}"

if [[ ! -x "$KOTLINC" ]]; then
  if [[ "${1:-}" == --if-available ]]; then
    echo 'SKIPPED: compiler_unavailable（本次未编译、未跑自测，不是通过）'
    exit 0
  fi
  echo "找不到 kotlinc：$KOTLINC" >&2
  echo "（设 ANDROID_STUDIO_APP 覆盖。本机 Android Studio 装在外置盘，内置盘紧张。）" >&2
  exit 1
fi

# 内核在前，模块在后。LiveSmoke 要连公网，不进默认编译。
# 用 while-read 而不是 mapfile：macOS 自带的是 bash 3.2，没有 mapfile。
SOURCES=()
while IFS= read -r f; do SOURCES+=("$f"); done < <(
  find "$HERE/kernel" -name '*.kt' | sort
  find "$HERE/modules" -name '*.kt' ! -name 'LiveSmoke.kt' | sort
)
echo "编译 ${#SOURCES[@]} 个 Kotlin 文件"

OUT="$(mktemp -d)"; trap 'rm -rf "$OUT"' EXIT
if "$KOTLINC" -include-runtime -d "$OUT/rtime-mobile.jar" "${SOURCES[@]}" > "$OUT/compiler.log" 2>&1; then
  grep -vE "^warning: (classpath entry|.*is deprecated)" "$OUT/compiler.log" || true
else
  cat "$OUT/compiler.log" >&2
  exit 1
fi

# 自测要按 module.json 发现模块，所以从仓库根跑
cd "$HERE/../.."
"$JAVA_HOME/bin/java" -cp "$OUT/rtime-mobile.jar" rtime.mobile.kernel.KernelSelfTestKt
