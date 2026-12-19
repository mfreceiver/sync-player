#!/usr/bin/env bash
# scripts/setup_signing_test.sh — setup-signing.sh 凭据来源的自测（桩 pass + 临时目录里的脚本副本；
# 不读真实密码库、不碰仓库里的 local.properties、不需要真 SDK）。断言（全符合 exit 0，有不符合 exit 1）：
#   a) 桩 pass 只有跨应用共享条目 android/release-shared/*      → 0；四个 release.* 取自共享条目；
#      非 release.* 键保留、旧的 release.* 被替换、sdk.dir 补上、文件 mode 600、stdout/stderr 里没有口令
#   b) 桩 pass 只有本项目旧条目 sync-player/release/*（密码库里从未有过）
#                                                                → 非零且不写 local.properties：
#      签名只认共享条目，不得悄悄改用另一把钥匙
#   c) 共享条目缺 store-password                                 → 非零、不写文件，stderr 指出共享条目路径
#   d) pass 里没有共享条目、只有平文件                            → 0；四个值取自平文件
# a) 的「输出里没有口令」不能省：脚本的任何回显都会把口令带进终端记录。JDK 起不来时 exit 2。
set -uo pipefail
cd "$(git rev-parse --show-toplevel)" || exit 2
TARGET=scripts/setup-signing.sh
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
FAILED=0
die() { echo "✗ $*" >&2; exit 2; }

JAVA_HOME="${JAVA_HOME:-}"
if [[ -z "$JAVA_HOME" || ! -x "$JAVA_HOME/bin/java" ]]; then
  for candidate in "$HOME/android-studio/jbr" "/opt/android-studio/jbr"; do
    [[ -x "$candidate/bin/java" ]] && { JAVA_HOME="$candidate"; break; }
  done
fi
[[ -n "$JAVA_HOME" && -x "$JAVA_HOME/bin/java" ]] || die "找不到 JDK：请先 source scripts/env.sh 或 export JAVA_HOME"

# 被测副本：脚本以自身位置推导仓库根，副本落在临时目录里，local.properties 也只会写到那里
mkdir -p "$TMP/repo/scripts" "$TMP/bin" "$TMP/home/.android" "$TMP/sdk"
cp "$TARGET" "$TMP/repo/scripts/setup-signing.sh" || die "夹具失效：拷贝 $TARGET 失败"
LP="$TMP/repo/local.properties"

# 桩值：alias 不等于缺省 release、key 口令不等于 store 口令——每个字段都得单独取对才过得了 a)。
# 口令桩值刻意用低熵的重复数字：既互相区别，又不会被 gitleaks 的 generic-api-key 规则当成真口令拦下提交。
STUB_STORE_FILE="/stub/shared-release.keystore"
STUB_STORE_PASSWORD="store-pw-1111111111"
STUB_KEY_ALIAS="stub-alias"
STUB_KEY_PASSWORD="key-pw-0000000000"
cat > "$TMP/bin/pass" <<EOF
#!/usr/bin/env bash
# 桩 pass：只应答 STUB_MODE 允许的条目；被问到其它条目时记下并返回 1
[[ \$# == 2 && \$1 == show ]] || exit 2
echo "\$2" >> "$TMP/asked.log"
case "\$STUB_MODE:\$2" in
  shared:android/release-shared/store-file) echo "$STUB_STORE_FILE" ;;
  shared:android/release-shared/store-password) echo "$STUB_STORE_PASSWORD" ;;
  shared:android/release-shared/key-alias) echo "$STUB_KEY_ALIAS" ;;
  shared:android/release-shared/key-password) echo "$STUB_KEY_PASSWORD" ;;
  no-store-password:android/release-shared/store-file) echo "$STUB_STORE_FILE" ;;
  legacy:sync-player/release/store-file) echo "/legacy/never-in-store.keystore" ;;
  legacy:sync-player/release/store-password) echo "store-pw-2222222222" ;;
  *) exit 1 ;;
esac
EOF
chmod +x "$TMP/bin/pass"

run() { # <桩模式>：桩 pass 置于 PATH 最前；HOME / ANDROID_HOME 都指向临时目录
  : > "$TMP/asked.log"
  STUB_MODE="$1" PATH="$TMP/bin:$PATH" HOME="$TMP/home" ANDROID_HOME="$TMP/sdk" JAVA_HOME="$JAVA_HOME" \
    bash "$TMP/repo/scripts/setup-signing.sh" > "$TMP/out" 2> "$TMP/err"
  echo "$?" > "$TMP/rc"
}
prop() { sed -n "s/^$1=//p" "$LP" | head -n 1; }
check() { # <场景> <描述> <条件…>（在本 shell 里 eval，条件里可直接用 LP / TMP / STUB_* 与 prop）
  local label="$1" desc="$2"; shift 2
  if eval "$*" >/dev/null 2>&1; then
    echo "     $label $desc ✓"
  else
    echo "     $label $desc ✗"; sed 's/^/      | /' "$TMP/out" "$TMP/err" 2>/dev/null; FAILED=1
  fi
}
expect_rc() { # <场景> <期望退出码>
  local rc; rc="$(cat "$TMP/rc")"
  if [[ "$rc" == "$2" ]]; then echo "  $1 → exit $rc ✓"; else echo "  $1 → exit $rc（期望 $2）✗"; sed 's/^/      | /' "$TMP/out" "$TMP/err" 2>/dev/null; FAILED=1; fi
}
expect_stderr() { # <场景> <stderr 必须含有的诊断片段>
  if grep -q -- "$2" "$TMP/err"; then
    echo "     $1 stderr 有诊断「$2」✓"
  else
    echo "     $1 stderr 缺少诊断「$2」✗"; sed 's/^/      | /' "$TMP/err"; FAILED=1
  fi
}

echo "==> setup-signing.sh 自测"

# a) 共享条目齐备：预置的 local.properties 里有要保留的键、要被替换的旧 release.*，且没有 sdk.dir
printf 'java.home=/keep/java-home\nunrelated.key=keep-me\nrelease.storePassword=store-pw-3333333333\n' > "$LP"
chmod 644 "$LP"
run shared
expect_rc "a) 桩 pass 只有共享条目 android/release-shared/*" 0
check "a)" "四个 release.* 取自共享条目" \
  "[[ \"\$(prop release.storeFile)\" == \"\$STUB_STORE_FILE\" && \"\$(prop release.storePassword)\" == \"\$STUB_STORE_PASSWORD\" && \"\$(prop release.keyAlias)\" == \"\$STUB_KEY_ALIAS\" && \"\$(prop release.keyPassword)\" == \"\$STUB_KEY_PASSWORD\" ]]"
check "a)" "非 release.* 键保留" "[[ \"\$(prop java.home)\" == /keep/java-home && \"\$(prop unrelated.key)\" == keep-me ]]"
check "a)" "旧的 release.* 被替换" "! grep -q 'store-pw-3333333333' \"\$LP\""
check "a)" "sdk.dir 补上" "[[ \"\$(prop sdk.dir)\" == \"\$TMP/sdk\" ]]"
check "a)" "文件 mode 600" "[[ \"\$(stat -c %a \"\$LP\")\" == 600 ]]"
check "a)" "stdout/stderr 里没有口令" "! grep -e \"\$STUB_STORE_PASSWORD\" -e \"\$STUB_KEY_PASSWORD\" \"\$TMP/out\" \"\$TMP/err\""
check "a)" "没有去问旧条目" "! grep -q '^sync-player/' \"\$TMP/asked.log\""

# b) 只有旧条目：必须 fail-closed，且不留下文件
rm -f "$LP"
run legacy
expect_rc "b) 桩 pass 只有旧条目 sync-player/release/*" 1
check "b)" "没有写 local.properties" "! -e \"\$LP\""
check "b)" "没有去问旧条目" "! grep -q '^sync-player/' \"\$TMP/asked.log\""

# c) 共享条目缺 store-password
run no-store-password
expect_rc "c) 共享条目缺 store-password" 1
check "c)" "没有写 local.properties" "! -e \"\$LP\""
expect_stderr "c)" "android/release-shared"

# d) 没有共享条目：回退平文件（默认路径在 \$HOME/.android 下，HOME 已指向临时目录）
cat > "$TMP/home/.android/sync-player_release.creds" <<'EOF'
release.storeFile=/flat/flat.keystore
release.storePassword=store-pw-4444444444
release.keyAlias=flat-alias
release.keyPassword=key-pw-5555555555
EOF
chmod 600 "$TMP/home/.android/sync-player_release.creds"
run legacy   # 任意一个不应答共享条目的模式即可
expect_rc "d) pass 无共享条目、只有平文件" 0
check "d)" "四个 release.* 取自平文件" \
  "[[ \"\$(prop release.storeFile)\" == /flat/flat.keystore && \"\$(prop release.storePassword)\" == store-pw-4444444444 && \"\$(prop release.keyAlias)\" == flat-alias && \"\$(prop release.keyPassword)\" == key-pw-5555555555 ]]"

if [[ "$FAILED" -eq 0 ]]; then echo "✅ 自测通过"; else echo "❌ 自测失败" >&2; exit 1; fi
