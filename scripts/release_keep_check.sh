#!/usr/bin/env bash
# scripts/release_keep_check.sh — release APK 的 keep-rule 门禁（fail-closed，不跑 Gradle）。
# 详见 docs/release.md §4.1 步骤 4；由 scripts/release.sh 在 assembleRelease 成功后调用。
#
# 用法: ./scripts/release_keep_check.sh <apk>
#
# 为什么需要：发版 APK 经过 R8 minify，而单测在任何变体都跑在未混淆的类上，覆盖不到
# 「keep 规则失效 → 反射实例化抛 InternalError（Error 绕过 catch(Exception)）→ 崩溃」
# 这类回归（历史：ce8c7d7 SMB MD4 error、08ad219）。本脚本直接看发布物：解出 APK 里的
# 全部 classes*.dex，用 build-tools 的 dexdump 断言 jcifs-ng / sshj 运行时按反射或按名称
# 到达的入口还在。
#
# 断言对象（改 app/proguard-rules.pro 或升级 BouncyCastle / sshj / jcifs 时同步核对）：
#   - BouncyCastle：jcifs-ng 的 jcifs.util.Crypto 直接 new BouncyCastleProvider()（不注册到
#     Security；MD4 用于 NTLM，每次 SMB 登录都走）。Provider 构造器按类名反射实例化
#     *$Mappings，JCA Provider.getService() 再反射实例化算法实现类（如 MD4$Digest）——所以
#     要求类与对应 <init> 描述符同时存在；SMB3 KDF（KDFCounterBytesGenerator / HMac /
#     SHA256Digest）同理。
#   - sshj 的加密 PEM / PuTTY 私钥路径（BcPEMDecryptorProvider / Argon2BytesGenerator）：本应用
#     只用密码认证、实际不走，保留断言是为了 proguard 规则改动时立刻暴露。
#   - jcifs.util.Crypto / net.schmizz.sshj.SSHClient / HostKeyVerifier：只断言类存在——它们由
#     app 代码直接调用（非反射），健康的 release APK 里 R8 会内联 SSHClient 构造器、裁掉
#     Crypto 的无用默认构造器，HostKeyVerifier 是接口；断言构造器会在健康包上误报。
#
# 只依赖 bash + coreutils（含 awk）+ unzip + dexdump；dexdump 输出（数百 MB 文本）流式经 awk，不落盘。
# 退出码：0 = 全部入口点存在；1 = 有缺失，或无法检查（缺 dexdump / APK 里没有 dex / 入口点清单为空 /
# 任一 dex dump 失败）。失败原因报告到 stderr。
# 本检查只证明入口点 survived R8，SMB/SFTP 登录与 TOFU 流程仍以 SMOKE_TESTS.md 第 2 条为准。
set -euo pipefail

if [[ $# -ne 1 || ! -f "$1" ]]; then
  echo "用法: $0 <apk>（要检查的 release APK）" >&2
  exit 1
fi
APK="$1"
[[ "$APK" == /* ]] || APK="$PWD/$APK"

cd "$(git rev-parse --show-toplevel)"
source scripts/env.sh

# dexdump：取 $ANDROID_HOME/build-tools 下版本号最新的一套
shopt -s nullglob
DEXDUMPS=( "$ANDROID_HOME"/build-tools/*/dexdump )
shopt -u nullglob
if [[ ${#DEXDUMPS[@]} -eq 0 ]]; then
  echo "❌ 未找到 dexdump：需要 $ANDROID_HOME/build-tools/<版本>/dexdump（Android SDK Build-Tools）" >&2
  exit 1
fi
DEXDUMP="$(printf '%s\n' "${DEXDUMPS[@]}" | sort -V | tail -n 1)"

# 解出全部 classes*.dex（APK 只有 ~13 MB dex；dump 文本不落盘）
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT
unzip -q -o "$APK" 'classes*.dex' -d "$TMP_DIR" ||
  { echo "❌ 无法从 $APK 解出 classes*.dex（不是 APK？）" >&2; exit 1; }
shopt -s nullglob
DEXES=( "$TMP_DIR"/classes*.dex )
shopt -u nullglob
if [[ ${#DEXES[@]} -eq 0 ]]; then
  echo "❌ $APK 里没有 classes*.dex" >&2
  exit 1
fi

# 入口点清单：类（slash 形式的描述符，不带 L 与 ;）<TAB> 要求的 <init> 描述符；"-" = 只要求类存在
ENTRIES="$TMP_DIR/entries.tsv"
cat > "$ENTRIES" <<'EOF'
org/bouncycastle/jce/provider/BouncyCastleProvider	()V
org/bouncycastle/jcajce/provider/digest/MD4$Mappings	()V
org/bouncycastle/jcajce/provider/digest/MD4$Digest	()V
org/bouncycastle/jcajce/provider/digest/GOST3411$Mappings	()V
org/bouncycastle/crypto/digests/MD4Digest	()V
org/bouncycastle/crypto/digests/SHA256Digest	()V
org/bouncycastle/crypto/macs/HMac	(Lorg/bouncycastle/crypto/Digest;)V
org/bouncycastle/crypto/generators/KDFCounterBytesGenerator	(Lorg/bouncycastle/crypto/Mac;)V
org/bouncycastle/crypto/generators/Argon2BytesGenerator	()V
org/bouncycastle/openssl/bc/BcPEMDecryptorProvider	([C)V
jcifs/util/Crypto	-
net/schmizz/sshj/SSHClient	-
net/schmizz/sshj/transport/verification/HostKeyVerifier	-
EOF

# awk：文件 1 = entries.tsv，文件 2 = dexdump 文本（stdin）。只在「方法」小节里配对 name/type，
# 首行输出 "#<TAB>类总数<TAB>org.bouncycastle 类数"，其后每个入口点一行：类<TAB>sig<TAB>类在?<TAB>齐?
# 入口点表按文件名识别而不用 NR == FNR：表为空时 NR == FNR 对 dexdump 的每一行都成立，
# 会把 dump 文本当入口点读，「入口点数为 0」就认不出来了。
AWK="$TMP_DIR/check.awk"
cat > "$AWK" <<'EOF'
FILENAME == ARGV[1] {
  n++; cls[n] = $1; sig[n] = $2; desc[n] = "'L" $1 ";'"   # 与 dexdump 输出一致，带首尾单引号
  next
}
/^  Class descriptor  : / {
  cur = $NF; sect = ""
  total++
  if (cur ~ /^'Lorg\/bouncycastle\//) bc++
  for (i = 1; i <= n; i++) if (desc[i] == cur) seen[i] = 1
  next
}
/^  (Static fields|Instance fields|Direct methods|Virtual methods) +- *$/ { sect = ($0 ~ /methods/) ? "m" : "f"; next }
/^      name +: / { if (sect == "m") m = $NF; next }
/^      type +: / {
  if (sect != "m" || m != "'<init>'") next
  for (i = 1; i <= n; i++) if (desc[i] == cur && $NF == "'" sig[i] "'") ok[i] = 1
}
END {
  print "#\t" total "\t" (bc + 0)
  for (i = 1; i <= n; i++) print cls[i] "\t" sig[i] "\t" (seen[i] ? 1 : 0) "\t" (ok[i] ? 1 : 0)
}
EOF

# 所有 dex 依次 dump 进同一个 awk。生产者是管道左侧的子 shell：命令替换里 errexit 不生效，它的
# 退出码又只取最后一次 dexdump 的，所以每次 dexdump 失败都要显式让子 shell 立刻以该退出码退出，
# pipefail 再把这个状态带给整条管道（只看最后一次的状态会漏掉「前一个 dex 失败、后一个成功」）。
rc=0
RESULT="$(
  {
    for dex in "${DEXES[@]}"; do
      "$DEXDUMP" "$dex" || { rc=$?; echo "❌ dexdump 失败（退出码 $rc）：$dex" >&2; exit "$rc"; }
    done
  } | awk -f "$AWK" "$ENTRIES" -
)" || rc=$?
if [[ "$rc" -ne 0 ]]; then
  echo "❌ dex dump 未完成（退出码 $rc）：无法检查 $APK 的入口点" >&2
  exit 1
fi

echo "==> keep-rule 检查：$APK"
MISSING=0
COUNT=0
while IFS=$'\t' read -r cls sig seen ok; do
  if [[ "$cls" == '#' ]]; then
    echo "    dexdump: $DEXDUMP（dex ${#DEXES[@]} 个；类 $sig 个，其中 org.bouncycastle $seen 个）"
    continue
  fi
  COUNT=$((COUNT + 1))
  label="$cls"
  good="$seen"                                  # "-" = 只要求类存在
  if [[ "$sig" != "-" ]]; then label="$cls.<init>$sig"; good="$ok"; fi
  if [[ "$good" == 1 ]]; then
    echo "    present   $label"
  elif [[ "$seen" == 1 ]]; then
    echo "    MISSING   $label（类在，构造器被裁剪）"; MISSING=$((MISSING + 1))
  else
    echo "    MISSING   $label"; MISSING=$((MISSING + 1))
  fi
done <<< "$RESULT"

if [[ "$COUNT" -eq 0 ]]; then
  echo "❌ 入口点清单为空（0 条）：没有可检查的入口点，按失败处理" >&2
  exit 1
fi
if [[ "$MISSING" -gt 0 ]]; then
  echo "❌ keep-rule 检查失败：$MISSING/$COUNT 个入口点在 R8 之后缺失（对照 app/proguard-rules.pro）" >&2
  exit 1
fi
echo "✅ keep-rule 检查通过：$COUNT 个入口点全部存在"
