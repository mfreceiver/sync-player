#!/usr/bin/env bash
# scripts/release_keep_check_test.sh — release_keep_check.sh 失败路径的自测（不构建 APK、不需要真 SDK）。
# 用桩 dexdump + 只含两个空 dex 的假 APK 跑被测脚本的副本，断言（全符合 exit 0，有不符合 exit 1）：
#   a) 第一个 dex dump 失败、第二个成功             → 非零，且没有通过标记；dexdump 恰好被调用 1 次
#   b) dex dump 全部成功但入口点清单为空             → 非零，且没有通过标记，stderr 有「入口点清单为空」诊断
#                                                      （dump 有输出 / 没有输出各一条）
#   c) 全部成功                                     → 0，且有通过标记
# a) / b) 的后两条断言不能省：只看退出码时，「首败后继续 dump 余下的 dex、最后才返回失败码」与
# 「把 dump 文本当入口点表读（NR == FNR）——因一批伪入口点缺失而失败，而不是认出清单为空」都能蒙混过关。
# 副本只去掉 `source scripts/env.sh` 一行（env.sh 会把 ANDROID_HOME 写死成真 SDK）；夹具失效 exit 2。
set -uo pipefail
cd "$(git rev-parse --show-toplevel)" || exit 2
CHECK=scripts/release_keep_check.sh
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
FAILED=0
die() { echo "✗ $*" >&2; exit 2; }

# 被测副本；清单为空的副本 = 再把入口点 heredoc 的正文删掉
grep -v '^source scripts/env.sh$' "$CHECK" > "$TMP/keep.sh"
removed=$(( $(wc -l < "$CHECK") - $(wc -l < "$TMP/keep.sh") ))
[[ "$removed" -eq 1 ]] || die "夹具失效：$CHECK 里找不到 source scripts/env.sh"
sed '/^cat > ".ENTRIES" <<.EOF./,/^EOF$/{/^cat > ".ENTRIES"/b; /^EOF$/b; d}' "$TMP/keep.sh" > "$TMP/keep-blank.sh"

# 假 SDK（桩 dexdump）+ 假 APK + 「全部入口点都在」的 dexdump 文本（入口点清单抄自被测脚本，不另抄一份）
mkdir -p "$TMP/sdk/build-tools/99.0.0"
python3 - "$TMP/app.apk" <<'PY' || die "夹具失效：造不出假 APK"
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], "w") as z:
    for name in ("classes.dex", "classes2.dex"):
        z.writestr(name, b"")
PY
cat > "$TMP/sdk/build-tools/99.0.0/dexdump" <<'EOF'
#!/usr/bin/env bash
for arg in "$@"; do dex="$arg"; done
echo >> "$KEEP_TEST_LOG"
[[ $(wc -l < "$KEEP_TEST_LOG") -eq ${KEEP_TEST_FAIL_ON:-0} ]] && exit 17   # 第 N 次调用失败且不输出
cat "$KEEP_TEST_DUMP"
EOF
chmod +x "$TMP/sdk/build-tools/99.0.0/dexdump"
sed -n '/^cat > ".ENTRIES" <<.EOF./,/^EOF$/p' "$TMP/keep.sh" | sed '1d;$d' |
  while IFS=$'\t' read -r cls sig; do
    printf "  Class descriptor  : 'L%s;'\n  Direct methods    -\n" "$cls"
    [[ "$sig" == "-" ]] || printf "      name          : '<init>'\n      type          : '%s'\n" "$sig"
  done > "$TMP/dump-all.txt"
[[ -s "$TMP/dump-all.txt" ]] || die "夹具失效：$CHECK 里找不到入口点清单 heredoc"

run() { # <脚本副本> <dexdump 文本（/dev/null = 不输出）> <第几次 dexdump 调用失败（0 = 都不失败）>
  : > "$TMP/stub.log"
  KEEP_TEST_LOG="$TMP/stub.log" KEEP_TEST_FAIL_ON="$3" KEEP_TEST_DUMP="$2" ANDROID_HOME="$TMP/sdk" \
    bash "$1" "$TMP/app.apk" > "$TMP/out" 2> "$TMP/err"
  echo "$?" > "$TMP/rc"
}
expect() { # <场景> <期望退出码>：期望 0 时必须有通过标记（✅），期望非 0 时必须没有
  local rc want mark=0
  rc="$(cat "$TMP/rc")"; want="$2"
  grep -q '✅' "$TMP/out" && mark=1
  if [[ "$rc" == "$want" && "$mark" == "$(( want == 0 ? 1 : 0 ))" ]]; then
    echo "  $1 → exit $rc ✓"
  else
    echo "  $1 → exit $rc（期望 $want）✗"; sed 's/^/      | /' "$TMP/out" "$TMP/err"; FAILED=1
  fi
}
expect_dexdump_calls() { # <场景> <期望调用次数>：桩 dexdump 每被调用一次就往 stub.log 追加一行
  local calls
  calls="$(wc -l < "$TMP/stub.log")"
  if [[ "$calls" -eq "$2" ]]; then
    echo "     $1 dexdump 被调用 $calls 次 ✓"
  else
    echo "     $1 dexdump 被调用 $calls 次（期望 $2：首个失败后必须立刻停）✗"; FAILED=1
  fi
}
expect_stderr() { # <场景> <stderr 必须含有的诊断片段>
  if grep -q -- "$2" "$TMP/err"; then
    echo "     $1 stderr 有诊断「$2」✓"
  else
    echo "     $1 stderr 缺少诊断「$2」✗"; sed 's/^/      | /' "$TMP/err"; FAILED=1
  fi
}

echo "==> release_keep_check.sh 自测"
run "$TMP/keep.sh" "$TMP/dump-all.txt" 1
expect "a) 第一个 dex dump 失败、第二个成功" 1; expect_dexdump_calls "a)" 1
run "$TMP/keep-blank.sh" "$TMP/dump-all.txt" 0
expect "b) dump 全部成功、有输出，但入口点清单为空" 1; expect_stderr "b)" '入口点清单为空'
run "$TMP/keep-blank.sh" /dev/null 0
expect "b') dump 全部成功、没有输出，且入口点清单为空" 1; expect_stderr "b')" '入口点清单为空'
run "$TMP/keep.sh" "$TMP/dump-all.txt" 0; expect "c) 全部成功" 0
if [[ "$FAILED" -eq 0 ]]; then echo "✅ 自测通过"; else echo "❌ 自测失败" >&2; exit 1; fi
