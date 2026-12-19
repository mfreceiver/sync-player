#!/usr/bin/env bash
# scripts/check.sh — 改动校验的唯一入口（替代 LSP 自检），也是发版门禁（scripts/release.sh 第 2 步调用它）。
# 详见 AGENTS.md「唯一验收命令」。
#
# 用法:
#   ./scripts/check.sh            # 完整门禁（默认，每次改动必跑）
#   ./scripts/check.sh --lint     # 同上（兼容旧用法；lintDebug 已包含在默认门禁里）
#   ./scripts/check.sh --full     # 同上（兼容旧用法）
#
# 门禁顺序（任一步失败即非零退出，并打印失败步骤与报告路径）:
#   1. compileDebugKotlin      Gradle 编译（无 LSP：类型/语法的唯一验证来源）
#   2. scripts/arch_check.py    依赖方向门禁（app/src/main/java）
#   3. detekt                   静态扫描（config/detekt/detekt.yml + app/detekt-baseline-{debug,debugUnitTest}.xml）
#                                = :app:detektDebug + :app:detektDebugUnitTest（带类型解析；不带 classpath 的 `detekt`
#                                  任务会静默跳过 LongParameterList 等规则，不能当门禁）
#   4. testDebugUnitTest        JVM 单测（fork JVM 的 java.io.tmpdir 隔离在 app/build/test-tmp/）
#   5. lintDebug                Android Lint（abortOnError=true）
#
# OC_GRADLE_DAEMON=1 时复用 Gradle daemon（连续多次运行更快）；默认 --no-daemon。
# sync-player 未接入 kover 覆盖率插件，故不含覆盖率门控（与 ocdroid 不同）。
# 本工作区 opencode 服务端已关闭 LSP，编辑后必须主动跑此脚本确认无编译/测试错误。

set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$(git rev-parse --show-toplevel)"
source "$SCRIPT_DIR/env.sh"

MODE="${1:-}"
case "$MODE" in
  ""|default|--lint|--full) ;;
  *) echo "用法: check.sh [--lint|--full]（三种调用等价，均执行完整门禁）" >&2; exit 1 ;;
esac

GRADLE=("./gradlew")
[[ "${OC_GRADLE_DAEMON:-0}" == "1" ]] || GRADLE+=(--no-daemon)

REPORTS="app/build/reports"

# run_step 名称 报告路径(可空) 命令... — 失败即打印步骤名与报告路径并以 1 退出
run_step() {
  local name="$1" report="$2"; shift 2
  echo "==> $name"
  if ! "$@"; then
    echo "❌ check.sh 失败步骤: $name" >&2
    [[ -n "$report" ]] && echo "   报告: $report" >&2
    exit 1
  fi
}

run_step "compileDebugKotlin" "" "${GRADLE[@]}" compileDebugKotlin
if [[ -n "${ARCH_BASELINE_REF:-}" ]]; then
  run_step "arch_check.py" "" python3 scripts/arch_check.py --baseline-ref "$ARCH_BASELINE_REF"
elif git cat-file -e "origin/main:scripts/arch_baseline.json" 2>/dev/null; then
  run_step "arch_check.py" "" python3 scripts/arch_check.py --baseline-ref origin/main
else
  run_step "arch_check.py" "" python3 scripts/arch_check.py
fi
run_step "detekt" "$REPORTS/detekt/（debug.html = src/main，debugUnitTest.html = src/test；同目录有 .md 版）" \
  "${GRADLE[@]}" :app:detektDebug :app:detektDebugUnitTest
run_step "testDebugUnitTest" "$REPORTS/tests/testDebugUnitTest/index.html（明细 app/build/test-results/testDebugUnitTest/）" \
  "${GRADLE[@]}" testDebugUnitTest
run_step "lintDebug" "$REPORTS/lint-results-debug.html（同目录 lint-results-debug.xml）" "${GRADLE[@]}" lintDebug

echo "✅ check.sh 通过（compileDebugKotlin + arch_check.py + detekt + testDebugUnitTest + lintDebug）"
