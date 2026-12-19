#!/usr/bin/env bash
# scripts/release.sh — sync-player 发版唯一入口（本地发版，无 CI）：
#   门禁 → assembleRelease（签名）→ keep-rule 检查 → 本地产物 → annotated tag → push →
#   GitHub Release（APK + SHA256SUMS）。
#
# 版本模型（git 派生，唯一来源是 git，不写任何版本文件）：
#   versionCode = 历史基线 1303 + git rev-list --count HEAD（单调递增，每 commit +1；基线见 app/build.gradle.kts）
#   versionName = tag-hash[-dirty]
#   本脚本传 -PreleaseVersion=<tag去v> 为发布的 APK 指定版本名前缀。
#
# 用法: ./scripts/release.sh <version> [--allow-dirty]
#       ./scripts/release.sh --upload-only <version>
#   <version> 形如 12.1.0（自动加 v 前缀）；也接受 v12.1.0。
#   --allow-dirty：工作树非干净时强制发版（产物 versionName 带 -dirty 后缀）。
#   --upload-only：跳过门禁/构建/tag/push，只把 dist/ 里该版本的 APK 补传到 GitHub Release。
#                  用于 tag 已在远端但上传失败/遗漏的场景；幂等（release 与同名同大小附件已存在则跳过）。
#
# 本脚本步骤：
#   1. 校验分支=main、工作树干净、版本格式 x.y.z、tag 未占用
#   2. 本地门禁：./scripts/check.sh（compileDebugKotlin → arch_check.py → detekt → testDebugUnitTest → lintDebug；
#      破损代码连构建都不进）
#   3. 生成 changelog（上次 tag..HEAD 的 conventional commits 自动分类）
#   4. 本地 assembleRelease（签名，需 local.properties 已就绪）→ keep-rule 检查
#      （release_keep_check.sh 看 R8 之后的 dex，失败不归档不打 tag）→ 复制到
#      dist/sync-player-<version>-<shortsha>.apk + 生成 SHA256SUMS
#   5. 创建 annotated tag（注释 = changelog）
#   6. 原子推送固定提交与 tag，再核对两个远端引用
#   7. GitHub Release：建 release（正文 = tag 注解 + 校验和节）、上传 APK + SHA256SUMS、回读校验附件。
#      上传失败**不回滚 tag**（tag 已核实 在远端），用 `--upload-only <version>` 重试即可。
#
# 前置:
#   1. 改动已在 main（发版只允许 main）
#   2. 本地签名凭据已就绪（./scripts/setup-signing.sh 从 pass 生成 local.properties）
#   3. origin 指向 github.com 上的仓库（发布坐标从 origin 推导）；GitHub 凭据用 GitHub CLI 的登录态
#      （gh auth login）或环境变量 GH_TOKEN / GITHUB_TOKEN；token 只经环境变量/请求头传递，不写入
#      文件、日志或输出。
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"

# --- 参数解析 ---
ALLOW_DIRTY=0
UPLOAD_ONLY=0
VERSION=""
for arg in "$@"; do
  case "$arg" in
    --allow-dirty) ALLOW_DIRTY=1 ;;
    --upload-only) UPLOAD_ONLY=1 ;;
    -*) echo "❌ 未知选项: $arg"; exit 1 ;;
    *) [[ -z "$VERSION" ]] && VERSION="$arg" || { echo "❌ 多余参数: $arg"; exit 1; } ;;
  esac
done
[[ -n "$VERSION" ]] || { echo "用法: release.sh <version> (如 12.1.0) [--allow-dirty] | --upload-only <version>"; exit 1; }
[[ "$VERSION" == v* ]] && VERSION="${VERSION#v}"
TAG="v$VERSION"
[[ "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "❌ 版本格式应为 x.y.z，如 12.1.0"; exit 1; }

TMP_DIR="$(mktemp -d)"
NOTE_FILE="$TMP_DIR/release-notes.md"
trap 'rm -rf "$TMP_DIR"' EXIT

# --- GitHub Release（步骤 7；--upload-only 单独复用）---
# 用 GitHub CLI（gh）访问 API：凭证取环境变量 GH_TOKEN / GITHUB_TOKEN，否则用 gh 的登录态。
# token 只经环境变量/请求头传递，不写入文件、日志或输出，脚本自身从不回显。
# 所有失败都 return 1（不 exit），由调用方决定是否回滚 tag。
gh_ready() { # 依赖与凭证检查（不回显任何凭据）
  command -v gh >/dev/null 2>&1 || { echo "❌ 未安装 GitHub CLI（gh）：https://cli.github.com" >&2; return 1; }
  gh auth status >/dev/null 2>&1 || { echo "❌ gh 未登录：gh auth login，或设置 GH_TOKEN" >&2; return 1; }
}
remote_assets() { # 输出远端 Release 的附件清单：每行「名字<TAB>字节数」
  gh api "repos/$GITHUB_REPO/releases/tags/$TAG" --jq '.assets[] | [.name, (.size | tostring)] | @tsv'
}
upload_asset() { # upload_asset 本地文件（附件名 = 文件名；幂等：同名同大小已存在则跳过；大小不符不自动删除）
  local name size remote_size
  name="$(basename "$1")"
  size="$(stat -c %s "$1")"
  remote_size="$(remote_assets | awk -F'\t' -v n="$name" '$1 == n { print $2; exit }')" || return 1
  if [[ -n "$remote_size" ]]; then
    if [[ "$remote_size" == "$size" ]]; then echo "   已存在，跳过: $name"; return 0; fi
    echo "❌ 附件 $name 已存在但大小不符（远端 $remote_size / 本地 $size）；按规范不自动删除历史附件，请手动处理" >&2
    return 1
  fi
  echo "==> 上传附件 $name（$size bytes）"
  # 不加 --clobber：远端已有同名附件时 gh 直接失败，绝不静默覆盖历史附件。
  gh release upload "$TAG" "$1" --repo "$GITHUB_REPO" ||
    { echo "❌ 上传失败: $name" >&2; return 1; }
}
github_publish() {
  gh_ready || return 1
  # 仓库坐标从 origin 推导（单一来源）；只支持 github.com 的 https / ssh remote。
  local origin repo
  origin="$(git remote get-url origin)"
  repo="${origin#*github.com[:/]}"; repo="${repo%.git}"; repo="${repo%/}"
  [[ "$origin" == *github.com* && "$repo" =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$ ]] ||
    { echo "❌ 无法从 origin 解析 GitHub 仓库（owner/repo）: $(printf '%s' "$origin" | sed -E 's#(://)[^/@]+@#\1***@#')" >&2; return 1; }
  GITHUB_REPO="$repo"
  RELEASE_URL="https://github.com/$GITHUB_REPO/releases/tag/$TAG"
  [[ -f "dist/$APK_NAME" ]] || { echo "❌ 未找到 dist/$APK_NAME" >&2; ls dist 2>/dev/null >&2; return 1; }

  # 附件：APK + 本版本 SHA256SUMS（现算，保证与所传 APK 一致）
  local sha sums_file body
  sha="$(sha256sum "dist/$APK_NAME" | awk '{print $1}')"
  sums_file="$TMP_DIR/SHA256SUMS"
  printf '%s  %s\n' "$sha" "$APK_NAME" > "$sums_file"
  # 正文：tag 注解（分类 changelog）+ 校验和节
  # $(…) 已去掉尾部换行；不要在 bash 里再做 rstrip（曾因习惯写法写错只剩首字符）。
  body="$(git tag -l --format='%(contents)' "$TAG")"
  printf '%s\n\n### Checksums (SHA256)\n\n```text\n%s  %s\n```\n' "$body" "$sha" "$APK_NAME" > "$TMP_DIR/body.md"

  echo "==> GitHub Release $TAG"
  # 查询失败（网络 / 鉴权）直接返回；查询成功但没有该 tag 的 Release 才创建。
  # 用列表接口：「不存在」与「查询失败」可区分（按 tag 查询时两者都是非零退出）。
  if ! gh api "repos/$GITHUB_REPO/releases" --paginate \
       --jq '.[] | select(.tag_name == "'"$TAG"'") | .id' > "$TMP_DIR/release_ids"; then
    echo "❌ 查询 Release 失败" >&2; return 1
  fi
  if [[ -s "$TMP_DIR/release_ids" ]]; then
    echo "   Release 已存在（id=$(head -1 "$TMP_DIR/release_ids")），只补附件；不改动已有正文"
  else
    # --verify-tag：tag 必须已在远端（步骤 6 已核对），绝不隐式创建 tag。
    if ! gh release create "$TAG" --repo "$GITHUB_REPO" --verify-tag --title "$TAG" --notes-file "$TMP_DIR/body.md"; then
      echo "❌ 创建 Release 失败" >&2; return 1
    fi
  fi

  upload_asset "dist/$APK_NAME" || return 1
  upload_asset "$sums_file" || return 1

  # 回读校验：两个附件都在才算完成
  if ! remote_assets > "$TMP_DIR/assets.tsv"; then
    echo "❌ 回读 Release 失败" >&2; return 1
  fi
  local name size missing=()
  while IFS=$'\t' read -r name size; do echo "   远端附件: $name ($size bytes)"; done < "$TMP_DIR/assets.tsv"
  for name in "$APK_NAME" SHA256SUMS; do
    awk -F'\t' -v n="$name" '$1 == n { found = 1 } END { exit found ? 0 : 1 }' "$TMP_DIR/assets.tsv" ||
      missing+=("$name")
  done
  if (( ${#missing[@]} )); then
    echo "❌ 回读缺少附件: ${missing[*]}" >&2; return 1
  fi
  echo "==> Release 页面：$RELEASE_URL"
}

# --- --upload-only：只补附件，不碰 git 引用 ---
if [[ "$UPLOAD_ONLY" -eq 1 ]]; then
  git rev-parse -q --verify "refs/tags/$TAG" >/dev/null || { echo "❌ 本地无 tag $TAG"; exit 1; }
  TAG_OID="$(git rev-parse --verify "refs/tags/$TAG")"
  RELEASE_SHA="$(git rev-parse "$TAG^{commit}")"
  SHORT="$(git rev-parse --short "$RELEASE_SHA")"
  APK_NAME="sync-player-$VERSION-$SHORT.apk"
  REMOTE_TAG="$(git ls-remote --refs origin "refs/tags/$TAG")"
  grep -Fxq "$TAG_OID"$'\t'"refs/tags/$TAG" <<< "$REMOTE_TAG" ||
    { echo "❌ 远端无 tag $TAG 或与本地不一致；--upload-only 只补附件，请先走完整发版"; exit 1; }
  if ! github_publish; then
    echo "❌ 补传失败，可重跑：./scripts/release.sh --upload-only $VERSION"; exit 1
  fi
  echo "✅ 补传完成：$TAG → $RELEASE_URL"; exit 0
fi

# --- 1. 校验 ---
if git rev-parse "$TAG" >/dev/null 2>&1; then
  echo "❌ tag $TAG 已存在：$(git log -1 --format='%h %s' "$TAG" 2>/dev/null)"; exit 1
fi
BRANCH="$(git rev-parse --abbrev-ref HEAD)"
[[ "$BRANCH" == "main" ]] || { echo "❌ 发版要求当前分支为 main"; exit 1; }
RELEASE_SHA="$(git rev-parse --verify HEAD)"
WORKTREE_STATUS="$(git status --porcelain)"
check_release_head() {
  local head branch status
  head="$(git rev-parse --verify HEAD)"
  branch="$(git symbolic-ref --quiet HEAD)"
  if [[ "$head" != "$RELEASE_SHA" || "$branch" != refs/heads/main ]]; then
    echo "❌ 发版期间 HEAD 或分支发生变更" >&2
    exit 1
  fi
  status="$(git status --porcelain)"
  if [[ "$ALLOW_DIRTY" -eq 0 && -n "$status" ]]; then
    echo "❌ 发版期间工作树发生变更" >&2
    exit 1
  fi
}
if [[ -n "$WORKTREE_STATUS" ]]; then
  if [[ "$ALLOW_DIRTY" -eq 1 ]]; then
    echo "⚠️  --allow-dirty：工作树非干净，versionName 将带 -dirty 后缀"
    git status --short
  else
    echo "❌ 工作树非干净，里程碑发版要求干净树。请 commit/stash 后重试，或加 --allow-dirty。"
    git status --short
    exit 1
  fi
fi

# --- 2. 本地门禁（与 scripts/check.sh 完全一致：compileDebugKotlin → arch_check.py → detekt → testDebugUnitTest → lintDebug）---
# 直接调用 check.sh，保证发版门禁与日常校验是同一份实现、同一组步骤。
source scripts/env.sh
if [[ ! -x "$JAVA_HOME/bin/java" ]]; then
  echo "❌ JAVA_HOME=$JAVA_HOME 下无 java；export JAVA_HOME 指向 JDK 目录（推荐 Android Studio 自带 jbr）后重试"
  exit 1
fi
check_release_head
echo "==> 本地门禁：./scripts/check.sh"
./scripts/check.sh

# --- 3. changelog（上次 tag..HEAD 的 conventional commits 自动分类）---
LAST_TAG="$(git describe --tags --abbrev=0 "$RELEASE_SHA" 2>/dev/null || true)"
CL_RANGE="${LAST_TAG:+$LAST_TAG..}$RELEASE_SHA"
FEATS=""; FIXES=""; DOCS=""; TESTS=""; REFACTORS=""; PERFS=""; MISC=""
cc_re='^([a-zA-Z]+)(\([^)]*\))?!?:[[:space:]](.+)$'
while IFS= read -r subject; do
  [[ -z "$subject" ]] && continue
  case "$subject" in release:*) continue ;; esac
  if [[ "$subject" =~ $cc_re ]]; then
    ctype="${BASH_REMATCH[1]}"; cdesc="${BASH_REMATCH[3]}"
  else
    ctype="other"; cdesc="$subject"
  fi
  case "$ctype" in
    feat)          FEATS+="- $cdesc"$'\n' ;;
    fix)           FIXES+="- $cdesc"$'\n' ;;
    docs)          DOCS+="- $cdesc"$'\n' ;;
    test|tests)    TESTS+="- $cdesc"$'\n' ;;
    refactor)      REFACTORS+="- $cdesc"$'\n' ;;
    perf)          PERFS+="- $cdesc"$'\n' ;;
    chore|ci|build|style|revert) MISC+="- $cdesc"$'\n' ;;
    release)       ;;
    *)             MISC+="- $cdesc"$'\n' ;;
  esac
done < <(git log --no-merges "$CL_RANGE" --pretty=tformat:"%s")

cl_emit() { [[ -z "$2" ]] && return 0; printf '### %s\n\n%s\n' "$1" "$2"; }
{
  printf 'Release %s\n\n' "$VERSION"
  cl_emit "Features"      "$FEATS"
  cl_emit "Bug Fixes"     "$FIXES"
  cl_emit "Documentation" "$DOCS"
  cl_emit "Tests"         "$TESTS"
  cl_emit "Refactor"      "$REFACTORS"
  cl_emit "Performance"   "$PERFS"
  cl_emit "Miscellaneous" "$MISC"
} > "$NOTE_FILE"
echo "==> changelog 生成完成（自 ${LAST_TAG:-start} 以来）"
sed -n '1,20p' "$NOTE_FILE"

# --- 4. 本地签名构建 + 产物（assembleRelease 失败不会留下 tag）---
check_release_head
SHORT="$(git rev-parse --short "$RELEASE_SHA")"
APK_NAME="sync-player-$VERSION-$SHORT.apk"
APK_SRC="app/build/outputs/apk/release/app-release.apk"
echo "==> assembleRelease -PreleaseVersion=$VERSION（本地签名）"
./gradlew assembleRelease -PreleaseVersion="$VERSION"
check_release_head
[[ -f "$APK_SRC" ]] || { echo "❌ 未找到 $APK_SRC"; exit 1; }
# keep-rule 门禁：直接看发布物（单测跑在未混淆的类上，覆盖不到 R8 裁掉反射入口点）；失败则不归档、不打 tag
./scripts/release_keep_check.sh "$APK_SRC"
mkdir -p dist
cp "$APK_SRC" "dist/$APK_NAME"
( cd dist && sha256sum "$APK_NAME" > SHA256SUMS )
echo "==> 产物就绪：dist/$APK_NAME + dist/SHA256SUMS"
cat dist/SHA256SUMS

# --- 5. 创建指向固定提交的 annotated tag ---
check_release_head
echo "==> 打注解 tag $TAG（提交 $SHORT）"
# --cleanup=verbatim：git 默认清理会把以 # 开头的行当注释删掉，changelog 的 "### Features" 等
# 分类标题会从 tag 注解里消失（v13.4.0–v13.5.1 均受影响），verbatim 保证注解 == changelog 原文。
git tag -a "$TAG" "$RELEASE_SHA" -F "$NOTE_FILE" --cleanup=verbatim
TAG_OID="$(git rev-parse --verify "refs/tags/$TAG")"
RELEASE_VERIFIED=0
cleanup_release() {
  rm -rf "$TMP_DIR"
  # 发版失败时仅回滚本次创建的本地 tag，保留并发操作替换的引用。
  if [[ "$RELEASE_VERIFIED" -eq 0 ]]; then
    git update-ref -d "refs/tags/$TAG" "$TAG_OID"
  fi
}
trap cleanup_release EXIT

# --- 6. 原子推送固定的两个引用，再核对远端 ---
check_release_head
[[ "$(git rev-parse --verify "refs/tags/$TAG")" == "$TAG_OID" ]] ||
  { echo "❌ 本地 tag 在推送前发生变更" >&2; exit 1; }
echo "==> 原子推送 origin main + $TAG"
if ! git push --atomic origin "$RELEASE_SHA:refs/heads/main" "$TAG_OID:refs/tags/$TAG"; then
  echo "❌ push 失败，回滚本地 tag $TAG"
  exit 1
fi
if ! REMOTE_REFS="$(git ls-remote --refs origin refs/heads/main "refs/tags/$TAG")"; then
  # --atomic push 返回 0 即两个引用都已落远端；核对请求本身瞬断不构成回滚
  # 理由（P3-2），仅提示人工复核，保留本地 tag。
  echo "⚠️ 远端核对请求失败（网络瞬断）。--atomic push 已成功，引用应已在远端；" >&2
  echo "   请稍后手动复核：git ls-remote origin refs/heads/main refs/tags/$TAG" >&2
else
  if ! grep -Fxq "$RELEASE_SHA"$'\trefs/heads/main' <<< "$REMOTE_REFS" ||
     ! grep -Fxq "$TAG_OID"$'\t'"refs/tags/$TAG" <<< "$REMOTE_REFS"; then
    echo "❌ 推送后远端引用核对失败，回滚本地 tag $TAG" >&2
    exit 1
  fi
fi
check_release_head
[[ "$(git rev-parse --verify "refs/tags/$TAG")" == "$TAG_OID" ]] ||
  { echo "❌ 本地 tag 在推送后发生变更" >&2; exit 1; }
RELEASE_VERIFIED=1

# --- 7. GitHub Release：建 release + 上传 APK/SHA256SUMS + 回读校验 ---
# tag 与 main 已核实 在远端，上传失败不回滚（RELEASE_VERIFIED=1），用 --upload-only 重试。
if ! github_publish; then
  echo "⚠️  GitHub Release 上传失败。tag $TAG 与 main 已核实 在远端，不回滚；修复后重跑："
  echo "   ./scripts/release.sh --upload-only $VERSION"
  exit 1
fi

echo ""
echo "✅ 发版完成："
echo "   tag:   $TAG（annotated，注解含分类 changelog；已推送到 origin）"
echo "   release: $RELEASE_URL（附 APK + SHA256SUMS）"
echo "   产物:  dist/$APK_NAME + dist/SHA256SUMS（gitignored）"
echo "   安装:  adb install -r dist/$APK_NAME"
