# Sync Player — AGENTS.md

> 面向 agent 的工作规则。架构/选型/约定的**权威来源**是 [`docs/specs/`](docs/specs/)；本文件只保留规则与速查，不重复完整信息。
> 分层与不变量：[`ARCHITECTURE.md`](ARCHITECTURE.md) · 决策记录：[`DECISIONS.md`](DECISIONS.md) · 手工冒烟：[`SMOKE_TESTS.md`](SMOKE_TESTS.md)

## Spec 文档索引

| 文档 | 内容 |
|---|---|
| [`ARCHITECTURE.md`](ARCHITECTURE.md) | 入口职责、目标依赖分层图与矩阵（已实施 vs 目标态）、同步/播放数据流、跨层不变量 |
| [`docs/specs/architecture.md`](docs/specs/architecture.md) | Tech Stack、分层、MVI/MVVM、State Splitting、Key Directories、OrientationPreference↔OrientationMode |
| [`docs/specs/sync.md`](docs/specs/sync.md) | 同步引擎、SyncException/SyncErrorCode、E8 守卫、两阶段提交、重试白名单、SyncProgressPublisher/SyncSpaceChecker |
| [`docs/specs/storage-security.md`](docs/specs/storage-security.md) | 存储布局、MediaFileStore、ContentProvider 异常边界、App Lock、TOFU、凭证 |
| [`docs/specs/conventions.md`](docs/specs/conventions.md) | Testing、i18n、Database、Performance、Versioning、Player UX、Browse 排序、错误处理、残余风险 |
| [`DECISIONS.md`](DECISIONS.md) / [`SMOKE_TESTS.md`](SMOKE_TESTS.md) | 架构决策（只追加）/ 11 条手工冒烟路径 |
| [`docs/release.md`](docs/release.md) | 本地发版流程、签名凭据链、changelog、产物 |

## Environment

- **JAVA_HOME**: Android Studio 内置 JBR（OpenJDK 25；Robolectric ≥ 4.17、MockK ≥ 1.14 必须与之兼容）。`scripts/env.sh` 先沿用已设置的 `JAVA_HOME`，否则探测 `$HOME/android-studio/jbr` 等常见安装位置；都找不到就 `export JAVA_HOME=<jbr 目录>`。
- **ANDROID_HOME**: Android SDK（build-tools 36.0.0；compileSdk **37**、targetSdk **35**、minSdk 34）。非登录 shell 不继承该变量——统一 `source scripts/env.sh`（沿用 `ANDROID_HOME` / `ANDROID_SDK_ROOT`，缺省 `$HOME/Android/Sdk`），不要手写 export。仓库内不写死机器路径。
- **Project root**: 本仓库根目录（`git rev-parse --show-toplevel`）· **Gradle** 9.8.2（AGP 9.4.1 / Kotlin 2.4.21 / KSP 2.3.12 / Hilt 2.60.1，见 `gradle/libs.versions.toml`）
- **无 LSP**：Hilt/Room（KSP）与 Compose Compiler 的生成代码没有可解析的语言服务。**Gradle 编译是类型/语法的唯一验证来源**，其他工具的诊断不作数。
- **构建资源**（2026-12-12）：全量门禁同一时间只跑一个；委派开发只跑专项测试，合入候选的全量门禁由编排者串行执行。`gradle.properties` 限制 `workers.max=2`、串行、daemon 空闲 10 分钟退出；不要在多个 worktree 同时跑 `check.sh`，否则内存与 CPU 会被多份 Gradle/Kotlin daemon 挤爆。
- **Package**: `cn.vectory.syncplayer` · 分支 `main` · 个人使用、侧载 · JVM target 17

## 唯一验收命令

```bash
./scripts/check.sh            # 全量门禁（默认 = --lint = --full）：compileDebugKotlin → arch_check.py → detekt → testDebugUnitTest → lintDebug
python3 scripts/arch_check.py # 仅快速检查 app/src/main/java 依赖方向门禁（白名单只减不增）
```

- `check.sh` 自己 `source scripts/env.sh`，无需预跑 gradle。发版用 `./scripts/release.sh <x.y.z>`（见 [`docs/release.md`](docs/release.md)），自带门禁与签名。
- 修掉旧债后执行 `python3 scripts/arch_check.py --prune-baseline` 同步删减白名单；**禁止**手工往 `scripts/arch_baseline.json` 加条目。

## 工作流程（每个任务都适用）

### 任务前声明（动手改代码前，先在回复里写 3 行）
1. **用户可见目标**：这次改动后用户能看到/感受到什么（一句话）。
2. **模块 / 边界 / 不变量**：改哪些包、不碰哪些包；触及哪条红线或 `ARCHITECTURE.md` 的哪条不变量。
3. **验收命令**：跑什么证明完成（默认 `./scripts/check.sh`；改 `app/src/main/java` 加 `python3 scripts/arch_check.py`）。

声明与实现不一致时，先停下更新声明，不要默默扩大范围。

### Bug 修复五步法
1. **先复现**：用测试/日志/冒烟步骤复现现象；复现不了先补证据，不猜。
2. **最小红测**：写一个只针对该现象的失败测试（断言枚举/状态/调用次数，不断言文案）。
3. **用证据定根因**：读代码 + 日志 + 调试输出定位因果链，写下「根因 = …，证据 = …」；禁止凭直觉改。
4. **最小修复**：只改根因所在处，不顺手重构、不扩大改动面；确认红测转绿且无回归。
5. **全门禁 + 冒烟**：`./scripts/check.sh`（涉及 UI/存储/同步再走 `SMOKE_TESTS.md` 对应条目），通过后再提交。

### 两轮修复失败熔断
- 同一问题**连续两轮**修复未果（红测仍红 / 复现仍在 / 引入新失败）：**立即停止打补丁**。
- 汇总「现象 / 已试假设与结果 / 已排除的原因 / 下一步建议」交回复审（换人或换思路），不得第三轮盲试。
- 熔断不是失败：根因误判时继续叠补丁的代价，远高于停下来重读证据。

### 文档同步与提交前自查
- 改了行为/契约/目录结构 → 同步更新对应 `docs/specs/*.md`；改了分层/依赖/跨层不变量 → 更新 `ARCHITECTURE.md`；做了有取舍的架构决定 → 在 `DECISIONS.md` **追加**一条。
- 提交前自查：① 声明的三条是否都兑现；② 门禁全绿（不是「上次跑过」）；③ `git diff` 里没有调试代码、没有范围外文件、没有真实主机名/路径/凭据；④ 文档与代码一致。
- 提交标题格式见 [docs/release.md](docs/release.md)（提交信息规范属于发版流程），一个提交只做一件事。

## 核心约定速查（详见 spec 文档）

- **架构**: MVVM + Repository（Player 用 MVI），Hilt DI，Single Activity + Compose。高频状态独立 StateFlow，重组隔离。→ [architecture.md](docs/specs/architecture.md)、[ARCHITECTURE.md](ARCHITECTURE.md)
- **测试**: JUnit4 + MockK + Coroutines Test；断言枚举/数量/调用次数，**绝不**断言用户文案；suspend 用 `coEvery`；CancellationException 不吞。→ [conventions.md](docs/specs/conventions.md#testing)
- **i18n**: 所有用户可见文本在 `strings.xml`；Repository 不依赖 Context 生成文案；日志诊断文本不本地化。→ [conventions.md](docs/specs/conventions.md#i18n--strings)
- **同步**: `SyncException(code,…)` 结构化错误（message=null）；E8 扫描失败清空 toDownload/toDelete；重试仅瞬态码白名单；缺卡=STORAGE_UNAVAILABLE 整卷停派。→ [sync.md](docs/specs/sync.md)
- **存储/Provider**: 双卷（内部明文 + 已登记外部 SD 卷 CTR_V2 加密），`MediaFileStore` 门面 + tmp→finalize 两阶段提交 + CAS PENDING→READY；sync 侧只经 `SyncStoragePort`；Provider 异常边界不泄漏 URI/id/path。→ [storage-security.md](docs/specs/storage-security.md)
- **安全**: 生物识别 App Lock，FLAG_SECURE，SSH TOFU，凭证 EncryptedSharedPreferences。→ [storage-security.md](docs/specs/storage-security.md)
- **Database**: Room v6，破坏性迁移（`dropAllTables=true`），`parentPath` 索引。→ [conventions.md](docs/specs/conventions.md#database)
- **Performance**: ≥300ms debounce 重型 Flow；阻塞 I/O 在 `Dispatchers.IO`（`@IoDispatcher` 注入可测）。→ [conventions.md](docs/specs/conventions.md#performance)
- **Versioning**: git 派生（versionCode/versionName），**不要手改**；版本规则与发版长流程 → [conventions.md](docs/specs/conventions.md#versioninggit-派生)、[docs/release.md](docs/release.md)

## 安全红线（改代码时不可违背）

1. **E8 扫描失败保护**：部分远端快照绝不推导 DELETE_LOCAL。
2. **CancellationException 始终先传播**，不被 `catch(Exception)` 吞。
3. **下载两阶段提交不可弱化**：先写 `.tmp`、close 校验长度、finalize 原子 rename；`probePendingTmp` UNKNOWN 时只删行、不删 final。
4. **敏感信息不进日志/UI**：密码/密钥/凭据/path/底层 message 不暴露给用户。
5. **结构化错误不回退到 Throwable.message**：UI 用错误码→资源文案。
6. **删除 fail-closed**：文件存在性探测失败时保留 DB 行，绝不按"猜测不存在"删除。
7. **公开仓库卫生**：仓库公开可见——不提交内部主机名/地址、个人绝对路径、凭据、过程文档与本地 agent 元数据（`.gitignore` 已拦截签名材料与 `.sisyphus/`）；提交前用 `git diff --cached` 自查。
8. **凭据与远端 URL 纪律**：凭据只经凭据助手（如 `git credential fill` / `gh auth token`）按需取得，经 stdin 配置流或请求头传递，绝不进 argv、文件或日志；git 远端 URL 严禁携带 userinfo（`user:token@`），脚本打印远端 URL 前须先脱敏（如 `sed -E 's#(://)[^/@]+@#\1***@#'`）；不在会话/日志中回显未脱敏的远端 URL、环境文件或真实密钥。
