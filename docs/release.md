# sync-player 发版工程（本地发版）

> sync-player 的规范化发版流程。**纯本地发版，无 CI 参与**：`release.sh` 在本机完成
> 门禁 → 签名构建 → 产物归档 → tag → push → GitHub Release（APK + SHA256SUMS）。sync-player
> 是个人侧载应用——**不入 Play Store，故不出 AAB，只出 APK**。版本号全部由 git 派生，
> 仓库里没有任何手维护的版本字段。
>
> CI 已**完全移除**（2026-10-31 停用 CI 发版，2026-12-01 起校验 workflow、CI 脚本与
> `docs/specs/gitea-cicd.md` 一并删除；校验只在本机做）。

---

## 1. 概述

| 项 | 值 |
|---|---|
| 发版入口 | `./scripts/release.sh <x.y.z>`（单命令，全流程本机完成）；`--upload-only <x.y.z>` 只补传 GitHub 附件 |
| 产出 | `dist/sync-player-<version>-<shortsha>.apk` + `dist/SHA256SUMS`（gitignored） |
| tag | annotated `v<x.y.z>`，注解 = 分类 changelog，随 main 一起 push |
| GitHub Release | `https://github.com/mfreceiver/sync-player/releases/tag/v<x.y.z>`：正文 = tag 注解 + 校验和节，附件 = APK + `SHA256SUMS`（由 `release.sh` 自动创建并回读校验） |
| CI | 无（曾用于发版与校验，2026-12-01 连同校验 workflow/脚本完全移除，仅本地发版） |

sync-player **不入 Play Store**，因此：

- 只构建 **APK**，不构建 AAB。
- 发版即「打 tag」：版本号由 git 派生，**不打 tag 不发版**，也不手改 `versionCode` / `versionName`。

---

## 2. 版本模型（git 派生）

版本号在 `app/build.gradle.kts` 配置期由 git 现场计算，**不入库**任何版本文件：

| 字段 | 来源 | 说明 |
|---|---|---|
| `versionCode` | `versionCodeBase`（1303）+ `git rev-list --count HEAD` | 单调递增整数，每个 commit 自增。基线 1303 = 2026-12-19 公开历史重置前旧历史的提交数（v13.7.1 的 code），保证新包恒高于任何已安装版本、可覆盖安装；只增不减（[DECISIONS.md](../DECISIONS.md) ADR-046） |
| `versionName` | `git describe` 派生 | `<最近 tag 去 v>-<short hash>[-dirty]` |

关键逻辑（`app/build.gradle.kts`）：

```kotlin
val releaseVersionOverride = providers.gradleProperty("releaseVersion").orNull?.trim()?.orEmpty()
val gitVersionName: String = run {
    val nearestTag = gitOut("describe", "--tags", "--abbrev=0").removePrefix("v")
    val tagPart = releaseVersionOverride?.takeIf { it.isNotEmpty() } ?: nearestTag
    val shortHash = gitOut("rev-parse", "--short", "HEAD")
    val dirty = if (gitOut("status", "--porcelain").isEmpty()) "" else "-dirty"
    // → "<tagPart>-<shortHash><dirty>"
}
val versionCodeBase = 1303 // 历史重置偏移，只增不减（DECISIONS.md ADR-046）
val gitVersionCode: Int = versionCodeBase +
    (gitOut("rev-list", "--count", "HEAD").toIntOrNull()?.coerceAtLeast(1) ?: 1)
```

- 工作树脏 → `versionName` 带 `-dirty` 后缀（`release.sh` 会对脏树警告）。
- **发版 APK 仍带 short hash**：`release.sh` 传 `-PreleaseVersion=<tag 去 v>` 只钉死 tag 段，
  hash 段永远反映 HEAD。例：tag `v12.1.0`、HEAD `abc1234` → 发版 APK 的 `versionName` =
  `12.1.0-abc1234`。
- **永远不要**手改 `versionCode` / `versionName`，发版走 [`scripts/release.sh`](../scripts/release.sh)。
- **历史重置**：2026-12-19 起仓库公开发布于 GitHub，历史从单个提交重新开始（[DECISIONS.md](../DECISIONS.md)
  ADR-046）；之前的 tag 与 changelog 未保留（私有 Gitea 仓库与旧历史均已删除）。重置后的第一次发版，自动 changelog
  只含初始提交之后的提交，版本说明需手工补充。

---

## 3. 前置条件

### 3.1 本地签名（开发机）

签名凭据的 **source of truth 是 `pass`（GPG 加密）**。发布签名 keystore 跨应用共享，`pass` 条目与家族其它项目
同一约定（本项目**没有**专属条目）：

```
android/release-shared/store-file       → keystore 绝对路径
android/release-shared/store-password   → keystore 密码
android/release-shared/key-alias        → key alias（缺省 release）
android/release-shared/key-password     → key 密码（缺省同 store 密码）
```

[`scripts/setup-signing.sh`](../scripts/setup-signing.sh) 从 `pass` 重新生成 gitignored 的
`local.properties`（含 `release.*` 四键 + 保留既有 `sdk.dir` / `java.home`）：

```bash
./scripts/setup-signing.sh          # pass → local.properties
```

> `local.properties` 不入库，丢了大不了重跑 `setup-signing.sh`。fallback：若 `pass` 不可用，
> `setup-signing.sh` 读 `$SYNC_PLAYER_RELEASE_CREDS`（默认 `$HOME/.android/sync-player_release.creds`，
> 仓库外，mode 600）。

凭据来源的自测：`./scripts/setup_signing_test.sh`（桩 `pass` + 临时目录里的脚本副本，不读真实密码库、
不碰仓库里的 `local.properties`）。它守的是「前缀写错 → 恢复链路静默失效」：共享条目齐备时四个值取自
共享条目且输出里不出现口令；密码库里只有本项目专属条目时必须失败、不写文件（不得悄悄换一把钥匙）；
共享条目缺口令时失败并指出条目路径；没有共享条目时回退平文件。

### 3.2 构建环境

所有 Gradle 调用需要：

```bash
export JAVA_HOME=<Android Studio 的 jbr 目录>   # 内置 JBR（OpenJDK 25）；未设置时 env.sh 探测常见安装位置
export ANDROID_HOME=<Android SDK 目录>          # 非 shell 登录环境不会自动设置；未设置时 env.sh 取 $HOME/Android/Sdk
```

仓库脚本统一 `source scripts/env.sh`（已设置的 `JAVA_HOME` / `ANDROID_HOME` 优先，否则探测默认位置），
不要在别处重复 export；仓库内不写死任何机器路径。

### 3.3 GitHub 凭据（Release 上传）

`release.sh` 步骤 7 通过 GitHub CLI（`gh`）建 Release 并上传附件，发布坐标从 `origin`（须指向 github.com）推导：

- 凭据：环境变量 `GH_TOKEN` / `GITHUB_TOKEN` 优先，否则用 `gh auth login` 的登录态（需要 `repo` 权限）。
- token **只经环境变量 / 请求头传递**，不写入文件、日志或输出，脚本不回显。
- 缺凭据时 `release.sh` 在 push **之后**才失败——tag 与 main 已在远端且不回滚，补好凭据后
  `./scripts/release.sh --upload-only <x.y.z>` 即可，不要重新发版。

---

## 4. 发版流程（本地，单命令）

### 4.1 `release.sh` 做什么

[`scripts/release.sh`](../scripts/release.sh) 校验 → **本地门禁** → 生成分类 changelog →
签名构建 → keep-rule 检查 → 产物归档 → 打 annotated tag → push → GitHub Release：

1. **校验**：版本格式 `x.y.z`；tag 未被占用；当前分支必须是 `main`；工作树干净。
   脏树**默认报错**（里程碑发版要求干净树），`--allow-dirty` 显式放行（此时 `versionName` 带 `-dirty`）。
2. **本地门禁**：调用 `./scripts/check.sh`（与日常校验同一份实现），依次执行
   `compileDebugKotlin` → `scripts/arch_check.py` → `detekt` → `testDebugUnitTest` → `lintDebug`
   ——任一步失败即非零退出并打印失败步骤与报告路径，破损代码**连构建都不进**
   （JDK / SDK 由 `scripts/env.sh` 解析，找不到时报错退出）。
3. **生成分类 changelog**：上次 tag..HEAD 的 conventional commits 按类型分节（见 §5）。
4. **签名构建**：`./gradlew assembleRelease -PreleaseVersion=<tag去v>`（读 `local.properties`
   的 `release.*` 签名）→ **keep-rule 检查** `./scripts/release_keep_check.sh app-release.apk`：
   解出 APK 的全部 `classes*.dex`，用 build-tools 的 `dexdump` 断言 jcifs-ng / sshj 按反射或按名称
   到达的 BouncyCastle 等入口点在 R8 之后仍然存在（单测跑在未混淆的类上，覆盖不到「keep 规则失效
   → 反射实例化崩溃」这类回归）；任一入口缺失即非零退出；无法检查时同样非零退出（缺 dexdump /
   APK 里没有 dex / 入口点清单为空 / 任一 dex dump 失败——失败原因报告到 stderr，绝不当作通过）。
   release APK 的 DEX 使用压缩存储，检查脚本先解压再运行 dexdump；debug 的 DEX 打包不变。
   失效路径的自测：`./scripts/release_keep_check_test.sh`（桩 dexdump + 假 APK，不构建）。
   → 复制 `app-release.apk` 到
   `dist/sync-player-<version>-<shortsha>.apk`，同目录生成 `SHA256SUMS`（`dist/` 已 gitignore）。
5. **打 annotated tag** `v<x.y.z>`：把分类 changelog 写进 tag 注解（`git tag -a -F --cleanup=verbatim`）。
   **必须 `verbatim`**：git 默认清理会把 `#` 开头的行当注释删掉，`### Features` 等分节标题会从注解里消失
   （v13.4.0–v13.5.1 的 tag 注解即如此，历史 tag 不改）。
6. **push**：固定 SHA + tag OID **原子推送** `git push --atomic origin <sha>:refs/heads/main <oid>:refs/tags/<tag>`，
   再 `ls-remote` 回读核对两个引用。tag push **不触发任何 CI**；push 失败或核对不一致自动回滚本地 tag——
   失败路径（门禁红 / assembleRelease 失败 / push 失败）都不会留下已 push 或悬空的 tag。
7. **GitHub Release**：经 `gh` 查询该 tag 的 Release，已存在则复用、否则 `gh release create --verify-tag`
   （标题 = tag 名，正文 = tag 注解 + `### Checksums (SHA256)` 节）；上传 APK 与现算的 `SHA256SUMS`
   （同名同大小的附件已存在则跳过，大小不符报错且**不自动删除**远端附件；上传不带 `--clobber`）；最后回读
   断言两个附件都在。**上传失败不回滚 tag**（tag 已核实 在远端），用 `--upload-only` 重试。

> 构建、keep-rule 检查与产物都在 tag 之前完成：assembleRelease 或 keep-rule 检查失败时流程在归档、
> 打 tag 前终止，无需清理。
> `release.sh` 会 push `main`（改动须已 commit 到 main；up-to-date 时该 push 为 no-op）。
> 每一步之间都会复核 HEAD / 分支 / 工作树未变（`check_release_head`）。

### 4.2 端到端命令序列

```bash
# 一次性（凭据就绪）：
./scripts/setup-signing.sh       # pass → local.properties（本地签名）
# GitHub 凭据：gh auth login（或 export GH_TOKEN=…）；origin 须指向 github.com

# 每次发版（release.sh 内含本地门禁 + 签名构建）：
./scripts/release.sh 12.1.0      # 校验 → 门禁 → changelog → assembleRelease → keep-rule 检查 → dist/ → tag → push → GitHub Release

# 只补传（tag 已在远端、Release 缺失或附件没传上）：幂等，可反复重跑
./scripts/release.sh --upload-only 12.1.0

# 可选独立预检（= release.sh 第 2 步的同一门禁）：./scripts/check.sh
#   `--lint` / `--full` 为兼容别名，与默认调用等价（lintDebug 已在默认门禁里）

# 取产物：dist/sync-player-12.1.0-<shortsha>.apk + dist/SHA256SUMS
#         或 GitHub Release 页面下载（附同样两个文件）
# 安装：  adb install -r dist/sync-player-12.1.0-<shortsha>.apk
```

脚本退出即发版完成；产物在本机 `dist/` 目录（有意不落 mapping——个人侧载无线上崩溃
符号化需求；R8 产物留在 `app/build/outputs/mapping/release/mapping.txt`，本地保留可选）。

---

## 5. Changelog 规范

`release.sh` 自动生成 **分类 changelog**，写入 **annotated tag 注解**（本地 `git tag -n99` /
`git show` 可查看）。

生成逻辑：`git log --no-merges <上次 tag>..HEAD` 取全部 commit subject，按 conventional-commit
正则 `^([a-zA-Z]+)(\([^)]*\))?!?:[[:space:]](.+)$` 解析出 `type` / `scope` / `description`（scope 被丢弃，
只保留 description），再按 `type` 归入分节：

| type | 分节 |
|---|---|
| `feat` | Features |
| `fix` | Bug Fixes |
| `docs` | Documentation |
| `test` / `tests` | Tests |
| `refactor` | Refactor |
| `perf` | Performance |
| `chore` / `ci` / `build` / `style` / `revert` / 其它 | Miscellaneous |
| `release` | **跳过**（不发版 meta 噪声） |

特点：

- **不落盘** `CHANGELOG.md`——changelog 只存 tag 注解。
- 本地查看：`git tag -n99 v<x.y.z>` 或 `git show v<x.y.z>`。
- 非 conventional 格式的 commit（如纯中文 subject）归入 Miscellaneous。

提交信息遵循本文末「提交信息规范」（强制）；changelog 分类前缀映射如下：

```
feat:            新功能
fix(scope):      修 bug（scope 可选，会被丢弃只留描述）
docs:            文档
test:            测试
refactor:        重构（不改行为）
perf:            性能
chore/ci/build/style/revert:  杂项
release:         发版元提交（自动跳过）
```

---

## 6. 签名与凭据

### 6.1 本地（source of truth = `pass`）

- **`pass`**（GPG 加密）是签名凭据的 source of truth，条目 `android/release-shared/{store-file,store-password,key-alias,key-password}`——跨应用共享的发布签名，与家族其它项目同一约定；本项目没有专属条目（理由见 `DECISIONS.md` ADR-047）。
- `scripts/setup-signing.sh` 从 `pass` 重新生成 gitignored 的 `local.properties`（保留 `sdk.dir` / `java.home` 等非 `release.*` 键）；fallback `$SYNC_PLAYER_RELEASE_CREDS` 平文件。
- `app/build.gradle.kts` 的 `signingConfigs.release` 在配置期读 `local.properties`；缺省值：`storeFile=release.keystore`、`keyAlias=release`、`keyPassword=storePassword`。
- keystore 文件本身不入库；重建 `local.properties` 只需重跑 `setup-signing.sh`。完整链路：`pass → setup-signing.sh → local.properties`。
- 凭据缺失时 AGP `validateSigningRelease` **大声失败**（无静默 debug-key 回退）。

### 6.2 注意

- **keystore 密码改了 / 换了新 key** → 重跑 `./scripts/setup-signing.sh` 覆盖 `local.properties`。
  keystore 是跨应用共享的：口令轮换后家族各项目都要重跑各自的注入脚本。
- **签名指纹变了**（换 key）→ 手机上的旧版本需**先卸载**，签名不同无法覆盖安装。

---

## 7. 产物

`release.sh` 把构建产物归档到 `dist/`（gitignored）：

| 文件 | 来源 | 大小（典型） | 用途 |
|---|---|---|---|
| `sync-player-<version>-<shorthash>.apk` | `assembleRelease` + R8 minify + 签名 | ~10–12 MB | 安装包（个人侧载） |
| `SHA256SUMS` | `cd dist && sha256sum *` | 小 | 上述文件的校验和 |

命名规则：`sync-player-$VERSION-$SHORT.apk`，其中 `VERSION` = tag 去 `v`（如 `12.1.0`），
`SHORT` = `git rev-parse --short HEAD`。**无 AAB**（不入商店）。

同一套产物同时作为 **GitHub Release 附件**（`sync-player-<version>-<shortsha>.apk` + `SHA256SUMS`），
Release 正文 = tag 注解 + `### Checksums (SHA256)` 节（v13.4.0 起的格式）。`--upload-only` 从 `dist/`
取同名 APK 补传，`SHA256SUMS` 按该 APK 现算，不改动已有 Release 正文。

`mapping.txt` **有意不归档**（个人侧载应用，无线上崩溃符号化需求）：R8 产物留在本地
`app/build/outputs/mapping/release/mapping.txt`，是否保留可选，需要时可用于本地符号化。

---

## 8. 故障排查

- **keystore 密码不匹配 / alias 不存在**
  → 修正 `local.properties`（或重跑 `./scripts/setup-signing.sh`）后重发。

- **`setup-signing.sh` 报「读不到 release.storeFile/storePassword」**
  → 密码库里缺 `android/release-shared/*` 条目（本项目不读专属条目）。补齐共享条目，或提供
    `$SYNC_PLAYER_RELEASE_CREDS` 平文件后重跑；不要改脚本去迁就另一组条目——那等于换签名钥匙。

- **assembleRelease 失败**
  → 流程在打 tag 前终止，不会留下 tag / push；修好后直接重跑 `release.sh` 即可。

- **push 失败（网络 / 远端拒绝）**
  → 脚本自动删除本地 tag 并退出；重跑 `release.sh`（门禁有 Gradle 缓存，第二次很快）。
    若 `--atomic` push 已成功但 `ls-remote` 核对请求瞬断，脚本只警告不回滚——按提示手动复核：
    ```bash
    git ls-remote origin refs/heads/main refs/tags/v12.1.0
    ```

- **GitHub Release 建不了 / 附件没传上（凭据失效、网络、GitHub 5xx）**
  → tag 与 main 已核实 在远端，**不回滚、不重发**。修好原因后幂等补传：
    ```bash
    ./scripts/release.sh --upload-only 12.1.0
    ```
    已存在的同名同大小附件会跳过；大小不符会报错并要求手动处理（不自动删远端附件）。

- **`--upload-only` 报「远端无 tag 或与本地不一致」**
  → 该模式只补附件、不碰 git 引用。tag 还没推上去就走完整发版；本地 tag 与远端不同则先
    `git fetch --tags` 对齐，不要手改历史 tag。

- **重发同一版本**
  → 本地 `git tag -d v12.1.0` 后重跑 `release.sh`（重新构建、重新打 tag）；若旧 tag 已在远端，
    先 `git push origin :refs/tags/v12.1.0` 删远端再推。

- **`testReleaseUnitTest` not found**
  → 该任务不存在，也不需要加：AGP 只为 `testBuildType`（默认 `debug`，本项目未改）指定的 build type
  生成单测任务，`./gradlew :app:tasks --all` 里只有 `testDebugUnitTest`。单测是纯 JVM 测试，跑在未混淆
  的 `.class` 上，任何 build type 都不经过 R8，所以 release 变体单测并不能验证 keep 规则；R8 之后的
  产物由 `assembleRelease` 自带的 `lintVitalRelease` 与发版流程里的 keep-rule 检查（§4.1 步骤 4）把关，
  运行时行为走 [SMOKE_TESTS.md](../SMOKE_TESTS.md) 第 2 条。

- **发版 APK 的 `versionName` 还带 hash**（如 `12.1.0-abc1234`）
  → 这是设计：`-PreleaseVersion` 只钉 tag 段，hash 段永远反映 HEAD（§2）。

- **签名变了手机装不上**
  → 卸载旧版本再装。不同签名无法覆盖安装（§6.2）。

## 提交信息规范

提交信息规范属于发版流程的一部分。格式固定为 `<type>(<scope>): <subject>`。

- `type` 必填，只允许：`feat`（新功能）、`fix`（产生 diff 并直接修复问题）、`to`（只产生 diff、暂不自动修复，最终修复用 `fix`）、`docs`（文档）、`style`（不影响代码运行的格式变动）、`refactor`（非新增功能、非修 bug 的代码重构）、`perf`（性能/体验优化）、`test`（增加测试）、`chore`（构建过程或辅助工具变动）、`revert`（回滚到上一版本）、`merge`（代码合并）、`sync`（同步主线或分支的 Bug）。
- `scope` 可选，说明影响范围；影响不止一个范围时用 `*`。
- `subject` 必填，简短描述不超过 50 个字符，使用中文。

提交前建议用 `commit-msg` 钩子校验标题，避免不合规信息进入历史。
