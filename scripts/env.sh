#!/usr/bin/env bash
# scripts/env.sh — sync-player 构建环境唯一来源（source 使用）
# 任何构建/校验脚本开头 `source "$(dirname "$0")/env.sh"` 即可。
# 不要在别处重复 export JAVA_HOME / ANDROID_HOME。
#
# 取值顺序（仓库里不写死任何机器路径）：
#   JDK：调用方已设置的 JAVA_HOME（且其下有 bin/java）优先；否则依次探测 Android Studio 自带 JBR
#        的常见安装位置。
#   SDK：ANDROID_HOME / ANDROID_SDK_ROOT 优先；否则 Android Studio 的默认安装位置。
# 都找不到就报错退出，由调用方 export 对应变量解决。
# JDK 必须是 JBR 25（Android Studio 内置）：Robolectric >= 4.17、MockK >= 1.14 只保证与它兼容。

set -euo pipefail

if [[ -z "${JAVA_HOME:-}" || ! -x "$JAVA_HOME/bin/java" ]]; then
  JAVA_HOME=""
  for candidate in "$HOME/android-studio/jbr" "/opt/android-studio/jbr" \
                   "$HOME/.local/share/JetBrains/Toolbox/apps/android-studio/jbr"; do
    if [[ -x "$candidate/bin/java" ]]; then JAVA_HOME="$candidate"; break; fi
  done
  if [[ -z "$JAVA_HOME" ]]; then
    echo "❌ 未找到 JDK：请 export JAVA_HOME=<JDK 目录>（推荐 Android Studio 自带的 jbr）" >&2
    exit 1
  fi
fi
if [[ -z "${ANDROID_HOME:-}" ]]; then
  ANDROID_HOME="${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}"
fi
if [[ ! -d "$ANDROID_HOME" ]]; then
  echo "❌ 未找到 Android SDK：请 export ANDROID_HOME=<SDK 目录>" >&2
  exit 1
fi
export JAVA_HOME ANDROID_HOME
export PATH="$JAVA_HOME/bin:$PATH:$ANDROID_HOME/platform-tools"

# local.properties 必须存在
if [[ ! -f local.properties ]]; then
  echo "❌ 缺少 local.properties，请运行 ./scripts/setup-signing.sh" >&2
  exit 1
fi
