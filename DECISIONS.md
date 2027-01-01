# Sync Player — DECISIONS.md

> 架构决策记录（ADR）。**只追加**：新决策加在文件末尾、编号递增；旧条目不改写，被取代时只在旧条目的「状态」行加一句「被 ADR-00X 取代」。
> 每条只记「为什么这么选、放弃了什么」——怎么做在 [`ARCHITECTURE.md`](ARCHITECTURE.md) 与 [`docs/specs/`](docs/specs/)。
> **红线**：本文件不得出现真实主机名、真实路径、账号或凭据，示例一律用 `<host>`、`<user>`、`<path>` 占位。
> **引用说明**（2026-12-19）：过程文档（`docs/reviews/`、`docs/analysis/`、`docs/ocmar/`、`docs/automatic/`、`todo.md`）与公开历史重置之前的提交号不随公开仓库发布；旧条目里指向它们的路径/提交号已无处可查（旧历史未保留，见 ADR-046 的修订），按「只追加」约定不改写原文。见 ADR-046。

## 模板

```
## ADR-NNN 标题

- **状态**：已采纳 | 已取代（→ ADR-MMM） | 提议中
- **日期**：YYYY-MM-DD
- **背景**： forces（要解决的问题与约束）
- **决策**：选了什么
- **放弃的方案**：其他候选与不选的原因
- **后果**：正面 / 代价 / 需要守住的不变量
- **影响文件**：路径（不带行号）
```

---

## ADR-001 单 `:app` 模块

- **状态**：已采纳
- **日期**：2026-12-07（追溯记录；决定早于本文件）
- **背景**：个人使用、侧载分发的单进程 App；Hilt + Room + Compose 都走 KSP，每多一个 Gradle 模块就多一份 KSP/注解处理器配置与构建时间。项目没有 CI，编译只在本地跑。
- **决策**：全部生产代码放在单一 `:app` 模块，包根 `cn.vectory.syncplayer`；分层只靠**包边界 + 依赖方向门禁**（ADR-006）保证，不用 Gradle 模块边界。
- **放弃的方案**：拆 `:domain` / `:data` / `:feature-*` 多模块。否决原因：对单人项目构建成本 > 收益；模块边界只能拦住 `implementation` 级别的泄漏，拦不住同模块内的包环；而 `arch_check.py` 对包级依赖的覆盖更细（含全限定名、同包可见调用）。
- **后果**：
  - 正面：一次 `compileDebugKotlin` 即全量类型检查；无跨模块 API 漂移。
  - 代价：分层靠约定与脚本，新增代码若绕过门禁就会退化 → 所以门禁必须进 `AGENTS.md` 的验收命令。
  - 不变量：`domain` 包保持纯 Kotlin 叶子；禁止以"临时"为由把 `data`/`storage` 类型塞进 `domain`。
- **影响文件**：`app/build.gradle.kts`、`scripts/arch_check.py`、`ARCHITECTURE.md`

## ADR-002 默认全量检查门禁

- **状态**：已采纳
- **日期**：2026-12-07（追溯记录）
- **背景**：项目无 CI，本地机器是唯一门禁。历史上工具链升级（JBR 升到 OpenJDK 25）曾让 225/1167 个单测变红，只有全量跑才暴露；只跑单个测试类或只编译会放过回归。
- **决策**：唯一验收命令是 `./scripts/check.sh`，**默认全量**：`compileDebugKotlin` + `testDebugUnitTest`。任何代码改动的完成标准都是它退出 0，不接受"只跑了我改的那个测试"。`--full` 追加 `lintDebug`；发版脚本 `scripts/release.sh` 自带同一套门禁 + lint。
- **放弃的方案**：默认只编译、测试按需跑。否决原因：编译通过 ≠ 行为正确，而回归的代价（红线 1–6 任一失守）远高于约一分钟的测试时间。
- **后果**：
  - 正面：门禁结果与提交一一对应；"上次跑过"不能作为证据。
  - 代价：每次改动至少付全量测试的时间 → 用"最小改动 + 一次跑全"代替"边改边试"。
  - 不变量：`check.sh` 自己 `source scripts/env.sh`；不要手写 `JAVA_HOME`/`ANDROID_HOME`，不要绕过它直接跑 gradle 当验收。
- **影响文件**：`scripts/check.sh`、`scripts/env.sh`、`scripts/release.sh`、`AGENTS.md`

## ADR-003 双卷两阶段提交与删除 fail-closed

- **状态**：已采纳
- **日期**：2026-12-07（追溯记录）
- **背景**：媒体文件分布在两个卷（内部明文 `filesDir/userdata`，外部 SD 卷 CTR_V2 加密），外部卷随时可能被拔出或 I/O 失败；下载与删除都必须在"文件系统状态不确定"时保持可恢复，且 DB 行是用户可见内容的唯一真相源。
- **决策**：
  1. **下载两阶段提交**：先写 `<id>.<generation>.tmp` → `close()` 校验长度 → finalize 原子 rename → `verifyReadable` → Room CAS（`expectedOldGeneration`）把行从 PENDING 推到 READY。任何一步失败，final 文件与 DB 行不会同时处于"半成品"状态。
  2. **删除 fail-closed**：存在性探测结果为 UNKNOWN 时保留 DB 行；`probePendingTmp` UNKNOWN 时只删行、不删 final。双端删除（`DELETE_BOTH`）远端确认删除后才删本地，复核失败则跳过并消耗授权。
  3. **边界**：`MediaFileStore` 是唯一碰文件系统的门面；sync 侧只经 `SyncStoragePort`；Provider 不删任何东西。
- **放弃的方案**：
  - "探测失败视为不存在并清理"——一次瞬时 I/O 错误就会误删用户数据，不可接受。
  - 下载直接写 final 路径——进程被杀会留下截断文件被当作成功。
- **后果**：
  - 正面：崩溃 / 拔卡 / 断电后，最坏结果是"留下一行待重试"，不会丢已 READY 的内容。
  - 代价：可能残留 `.tmp` 与 PENDING 行 → 由 `StaleGenerationSweeper` 与下次同步的探针收敛；DELETE_BOTH 复核失败会留隔离区条目需人工核对（`ReviewRequired`）。
  - 不变量：红线 3（两阶段提交）与红线 6（删除 fail-closed）；不得为"少一次 IO"合并探针与删除。
- **影响文件**：`storage/MediaFileStore.kt`、`storage/MediaFinalProbe.kt`、`sync/SyncStoragePort.kt`、`sync/SyncEngine.kt`、`sync/SyncDeleteExecutor.kt`、`sync/StaleGenerationSweeper.kt`、`provider/MediaContentProvider.kt`

## ADR-004 双队列独立实例策略

- **状态**：已采纳
- **日期**：2026-12-07（追溯记录；原始取舍见 `docs/ocmar/plans/2026-09-05-plan-sync-engine.md` §"不采用方向 A"）
- **背景**：同步有两类破坏性工作，语义不同：
  - **镜像同步队列**：`DOWNLOAD` / `DELETE_LOCAL`，意图**持久化**在 `pending_sync_action` 表，由 `SyncService`（前台 `dataSync`，`START_NOT_STICKY`）经 `SyncServiceDrainCoordinator` 排空。
  - **双端删除队列**：`DELETE_BOTH`，需要用户对**一次性授权**（`ConfirmedMirrorPlan`：源 / 凭据修订 / 远端根 + 相对路径 + 大小 + mtime，本地 READY 行 id / 卷 / generation）逐次确认。
- **决策**：两类工作保持**独立实例、独立生命周期**，不合并成一个通用持久化任务队列：
  - 双端删除由进程级单例 `SyncPreviewDeleteTasks` 持有（`@PreviewDeleteScope`），`start()` 以 `check(!isRunning)` 保证同一时刻至多一个运行；运行状态只存在于内存（`Map<relationId, PreviewDeleteRun>`），**不落** `pending_sync_action` 表。
  - 两队列对存储的访问统一经 `SyncEngine.storageOperationMutex` 串行，互不并发。
  - 进程死亡后：镜像同步的 pending 行保留但**无自动恢复入口**（用户重新扫描即可重建意图）；双端删除的运行状态随进程消失，页面按 relationId 重接或回到终态。
- **放弃的方案**：方向 A —— 让 `DELETE_BOTH` 也落 pending 表、并让 dryRun 扫描器排除 pending 队列。否决原因：需要为 `DELETE_BOTH` 新增一类持久化意图，且形成"pending 表 ↔ 回收站状态"双真相源；重启后自动重放一份用户当初只授权一次的破坏性计划，违背一次性授权语义。
- **后果**：
  - 正面：一次性授权不会被重放；没有新增持久化状态；取消即取消协程，终态为 CANCELLED 并带上需复核的数量（`deleteReviewCounts`）。
  - 代价：镜像同步重启后不自动续跑（残余风险，已接受：个人使用 + 重新扫描成本低）；两队列共抢一把 `storageOperationMutex`，一个在跑时另一个必须等。
  - 不变量：`SyncPreviewDeleteTasks` 不得开始持久化运行状态；镜像同步的 pending 行不得携带 `DELETE_BOTH`；`start()` 的 `check(!isRunning)` 不可弱化为排队。
  - **后续修订（ADR-044）**：`SyncPendingTaskManager` 现支持 `actionGroup = 2`（`DELETE_BOTH`）的落行与精确读回，但 RunKey 执行入口在 `markRunning` 之前拒绝含 `toDeleteBoth` 的任务（`SCAN_INCOMPLETE`，保留待执行行），实际双端删除仍只由进程内一次性授权的 `SyncPreviewDeleteTasks` 执行。ADR-004「pending 行不得携带 `DELETE_BOTH`」因此收敛为「不得经 RunKey 管线执行 `DELETE_BOTH`」，待阶段 3 统一执行编排后再放宽。
  - **后续修订（ADR-045）**：自阶段 3 起本 ADR 的双队列拆分及 `SyncPreviewDeleteTasks` / `@PreviewDeleteScope` 进程内删除入口已由 [ADR-045](#adr-045-阶段-3同步与双端删除统一执行编排) 取代；`DELETE_BOTH`、`DELETE_LOCAL` 与 `DOWNLOAD` 统一凭 `RunKey` 与一次性 `ConfirmedMirrorPlan` 经 `SyncService` 执行，无 `RunKey` 重放依然被拒绝。
- **影响文件**：`sync/SyncPreviewViewModel.kt`（`SyncPreviewDeleteTasks`、`PreviewDeleteScopeModule`）、`sync/SyncEngine.kt`、`sync/SyncPendingTaskManager.kt`、`sync/SyncService.kt`、`sync/SyncServiceDrainCoordinator.kt`、`sync/ConfirmedMirrorPlan.kt`

## ADR-005 场景化错误映射原则

- **状态**：已采纳
- **日期**：2026-12-07（追溯记录）
- **背景**：同步错误来源庞杂（SMB 状态码、SSHJ 异常、本地 I/O、Room、用户取消），而 UI 文案必须可本地化、可测试、且不泄漏主机名 / 路径 / 凭据 / 底层 message。`Throwable.message` 跨语言、跨库不稳定，不能作为分支依据。
- **决策**：
  1. **抛出点分类**：错误在发生处映射为 `SyncException(code, operation, …)`，`code` 是 `SyncErrorCode`（21 个）之一，`message` 恒为 `null`。
  2. **按场景映射**：UI 文案由 **场景**（操作类型 `SyncOperation` + 模式 `SyncMode` + 阶段 + 错误码）决定，由 `ErrorMessageMapper` / `syncPreviewErrorResource` 这类纯函数完成，不读 message。无法识别的错误走通用文案。
  3. **分类不靠子串**：`classifyRemoteError` 只看 `SyncErrorCode` 与 stdlib 异常类型；禁止对 message 做子串匹配。
  4. **同一错误码在不同场景可有不同文案**，但同一场景内同一码必须稳定——这是测试断言枚举 / 资源 id 而不断言文案的前提。
- **放弃的方案**：
  - 按异常类型字符串映射 —— 跨库升级即碎，且会把底层 message 带进 UI（违背红线 4）。
  - 一个错误码全局唯一文案 —— "扫描阶段的 TIMEOUT"与"下载阶段的 TIMEOUT"用户需要不同的下一步提示。
- **后果**：
  - 正面：错误路径可用枚举穷举测试；文案全部在 `strings.xml`；日志保留底层异常供诊断但不进 UI。
  - 代价：新增错误来源必须先定码、再定场景，不能"先显示出来再说"；映射函数散在 `sync/` 与页面层（见 `ARCHITECTURE.md` T6，待归位）。
  - 不变量：红线 4（敏感信息不进 UI）与红线 5（不回退到 `Throwable.message`）；Repository 不依赖 `Context` 生成文案。
- **影响文件**：`sync/SyncException.kt`、`sync/ErrorMessageMapper.kt`、`sync/SyncPreviewScreen.kt`（`syncPreviewErrorResource`）、`app/src/main/res/values/strings.xml`、`docs/specs/conventions.md`

## ADR-006 依赖方向门禁与只减不增白名单

- **状态**：已采纳
- **日期**：2026-12-07
- **背景**：单模块（ADR-001）下没有编译期包边界。现状：18 个包构成一个强连通环、55 条分层违例、`LegacySyncStoragePort` 仍有 5 处引用、2 个 `@Module` 写在 ViewModel 文件里。一次性清零不现实，但继续放任会让"分层"只剩文档。
- **决策**：
  1. 用 `scripts/arch_check.py` 把分层矩阵（`ARCHITECTURE.md` §2.2）变成可执行门禁：解析 import / 别名 import / 全限定名 / 同包调用，忽略注释与字符串；规则为 `layering`、`scc_cycle`、`legacy_storage_port`、`module_in_viewmodel_or_screen`、`screen_progress_subscription`。
  2. **存量冻结**在 `scripts/arch_baseline.json`（按规则 + 来源 + 目标 / 边记录，不绑行号）。检查时 `actual − baseline` 非空即失败（**不得新增**）；`baseline − actual` 非空同样失败（**修掉的旧债必须同步删减白名单**，用 `--prune-baseline`）。
  3. 白名单**禁止手工扩容**；门禁在改动 `app/src/main/java` 时必跑，与 `./scripts/check.sh` 并列写进 `AGENTS.md`。
- **放弃的方案**：
  - 只报告不阻断 —— 没有"只减不增"压力，白名单会变成默认状态。
  - 先大重构再上门禁 —— 重构本身缺乏护栏，且阻塞其他开发线。
  - 以 Gradle 模块 / `detekt` / Kotlin LSP 替代 —— 单模块下前两者不覆盖包级全限定名与同包调用；LSP 因 KSP 生成代码不可用。
- **后果**：
  - 正面：新代码从第一天起只能向下依赖；每修一笔旧债白名单必须变小，进度可见、不可回退。
  - 代价：新功能若必须触达被禁的包，要先做下沉（如把类型移到 `domain`）——这是刻意的摩擦；白名单与代码必须同一提交内同步。
  - 不变量：`scripts/arch_baseline.json` 条目数单调不增；`arch_baseline.json` 中不得新增条目来"临时放行"；`--self-test` 必须保持 6/6 通过。
- **影响文件**：`scripts/arch_check.py`、`scripts/arch_baseline.json`、`ARCHITECTURE.md`、`AGENTS.md`


## ADR-007 统一五步门禁与只减不增静态护栏（演进 ADR-002）

- **状态**：已采纳（取代 ADR-002 中的默认/--full 拆分）
- **日期**：2026-12-07
- **背景**：随着依赖方向门禁（`scripts/arch_check.py`）和类型解析版 `detekt`（`2.0.0-alpha.7`）接入，原先将 `lintDebug` 拆到 `--full` 导致日常检查与发版前检查行为不一致，也增加了漏过 lint 与结构违例的风险。
- **决策**：
  1. `./scripts/check.sh`（以及兼容别名 `--lint` / `--full`）统一执行同一套五步门禁：`compileDebugKotlin` → `python3 scripts/arch_check.py` → `:app:detektDebug :app:detektDebugUnitTest` → `testDebugUnitTest` → `lintDebug`。
  2. `scripts/release.sh` 第 2 步直接调用 `./scripts/check.sh`，确保日常验收与发版门禁为单一实现。
  3. 单测 JVM `java.io.tmpdir` 隔离在 `app/build/test-tmp/<taskName>`，不依赖容量受限的系统 `/tmp`。
- **放弃的方案**：继续保留仅编译+单测的轻量默认模式。否决原因：漏过依赖边界回归、复杂度阈值回归或 Lint 错误，最终会在发版步骤才阻断。
- **后果**：
  - 正面：日检与发版完全一致，任何新引入的复杂度、捕获吞异常、依赖环或白名单扩容都在当次提交前被拦截。
  - 不变量：所有架构/代码修改的验收必须跑 `./scripts/check.sh` 退出 0；`--lint` 与 `--full` 仅保留参数兼容性。
- **影响文件**：`scripts/check.sh`、`scripts/release.sh`、`app/build.gradle.kts`、`config/detekt/detekt.yml`、`AGENTS.md`、`docs/release.md`

## ADR-008 端口契约定义在消费方，实现留在适配器侧

- **状态**：已采纳
- **日期**：2026-12-08
- **背景**：ADR-006 门禁上线后，分层矩阵与包级无环的存量违例集中在三类"上层被迫认识实现"的依赖：基础层 / 功能包引用 `di.IoDispatcher`（把组合根拉进环）；`data.repository.SyncSourceRepository` 直接构造 `sync.sftp.SyncPlayerHostKeyVerifier`（data 反向依赖远端适配器）；`MediaContentProvider` 经 `MediaProviderEntryPoint.syncStoragePort()` 拿整个同步端口，只为调用两个卷恢复方法。另有 `SeekableReadHandle` 定义在 `storage.volume`，使 `crypto ↔ storage.volume` 成环。
- **决策**：
  1. **中立类型下沉到 `domain` 叶子**（纯 Kotlin，对内依赖为零）：`SyncErrorCode` / `SyncOperation` / `SyncException` / `SyncRunOutcome` → `domain.sync`；`@IoDispatcher` → `domain.coroutines`；`SeekableReadHandle` → `domain.io`。
  2. **契约归属消费方**：跨层依赖只经消费方拥有的窄契约，实现在原处实现它——`data.repository.HostFingerprintStore`（实现 `SyncPlayerHostKeyVerifier`）、`storage.VolumeRestorePort`（实现 `DualVolumeSyncStoragePort`）、`domain.sync.SyncConfigurationGate`（实现 `SyncConfigurationWrites`）。上层代码不得 import 实现类。
  3. **接线只发生在 `di/`**：`SyncModule` 提供端口绑定；`SyncStoragePort` 与 `VolumeRestorePort` 共用同一个 `@Singleton` 实例。
  4. **TOFU 信任库适配器惰性构造**：`provideHostFingerprintStore` 返回委托对象，首次使用才构造 `SyncPlayerHostKeyVerifier`。信任库不可读时保持原语义——指纹读为 null、连接时拒绝（逐次 fail-closed）——而不是在 `@Singleton` 仓库创建时抛出、升级为启动崩溃。
- **放弃的方案**：
  - 把类型下沉到 `data.model` —— `domain` 已是零依赖叶子，放 `data` 会让 `storage` / `crypto` 为一个枚举依赖 Room 所在层。
  - 端口定义在实现侧（如 `sync.SyncStoragePort` 继续暴露给 provider）—— 契约越宽，上层越容易重新依赖同步细节；这正是 `provider → sync` 环边的来源。
  - `provideHostFingerprintStore` 直接 `= SyncPlayerHostKeyVerifier(context)` —— 写法更短，但适配器在构造时校验信任库，损坏的信任库会从"连接被拒"变成"应用无法启动"。
- **后果**：
  - 正面：`arch_check.py` 白名单 144 → 79（layering 55 → 32，scc_cycle 81 → 39）；`X → di` 只剩组合根 `SyncPlayerApp → di.StorageBootstrap`；`crypto` 不再 import `storage`。
  - 代价：多一层接口与 DI 绑定；`DualVolumeSyncStoragePort` 同时实现两个契约，窄视图合入时经 `port as VolumeRestorePort` 取得——编译期不校验，若日后改绑别的 `SyncStoragePort` 实现，会在注入点抛 `ClassCastException`。
  - 后续（2026-12-08，Sol Stage 3 复核 SHOULD-FIX，`b208960`）：改为 `provideDualVolumeSyncStoragePort` 以具体类作 `@Singleton`，
    `SyncStoragePort` / `VolumeRestorePort` 是它的两条无作用域视图绑定（`di/StoragePortBindingTest` 断言同一实例），运行时 cast 已移除。
  - 不变量：`domain.**` 不得 import 任何对内包；data / storage / crypto / provider 不得 import `sync.**` 实现类；新增跨层依赖先问"契约归谁"，默认归消费方。
- **影响文件**：`domain/sync/*.kt`、`domain/io/SeekableReadHandle.kt`、`domain/coroutines/IoDispatcher.kt`、`data/repository/HostFingerprintStore.kt`、`storage/VolumeRestorePort.kt`、`di/SyncModule.kt`、`provider/MediaContentProvider.kt`、`scripts/arch_baseline.json`、`ARCHITECTURE.md`

## ADR-009 同步端口契约与实现分文件，存储卷注册表上移

- **状态**：已采纳
- **日期**：2026-12-08
- **背景**：ADR-008 落地后，分层矩阵仍剩 32 条、包级仍有一个 12 包 SCC（37 条环边）外加 `storage ↔ storage.volume` 二元环。两个具体成因：`sync/SyncStoragePort.kt` 单文件 1165 行，把端口契约、`StorageAccessFailure → SyncErrorCode` 翻译、双卷实现和遗留单卷适配器混在一起，按文件归属组件时无法区分"契约"与"实现"；`storage/volume/MediaVolumeRegistry.kt` 需要上层的 `storage.StoragePaths`，而 `storage.volume` 又被 `storage` 引用，形成二元环。
- **决策**：
  1. **契约与实现分文件，按文件归属组件**：`SyncStoragePort.kt` 只留契约类型（`SyncStoragePort`、`SyncStorageRef`、`SyncWriteAttempt`、`SyncSpaceOutcome` 等）与 `StorageAccessFailure.toSyncErrorCode()`；`DualVolumeSyncStoragePort.kt`、`LegacySyncStoragePort.kt`、`StorageExceptionTranslatingSink.kt` 各自独立成文件。拆分是逐行搬运（原文件 976 行有效行 = 拆分后各文件之和），不改变任何行为。
  2. **共享的删除辅助函数保持 `internal`**：`resolveRemovalRow` / `scanProbe` / `removeFiles` 原是文件内私有顶层函数，现放在 `DualVolumeSyncStoragePort.kt` 并以 `internal` 暴露给同包的 `LegacySyncStoragePort`。可见性由"单文件可见"扩大为"整个模块可见"——这是本决策唯一放宽的封装：当前调用方仍只有这两个 `internal class`，没有任何测试直接调用；T8 退役遗留端口后必须回到 `private`。
  3. **`MediaVolumeRegistry` 整体上移到 `storage`**：连同 `VolumeResolver` / `ExternalCandidate` / `VolumeMeta` 与其测试一起移动，只改 package 与 import（17 个文件）。`FileVolume` / `MediaVolume` 不依赖注册表，于是 `storage.volume` 成为只依赖 `domain.io.SeekableReadHandle` 与 `java.*` 的叶子。没有选择"把根目录注入注册表"的方案——那会把 `StoragePaths` 的构造细节扩散到 DI 与每个测试。
  4. **`data.repository` 改用 `storage.VolumeIds.INTERNAL`**，不再引用 `sync.VOLUME_ID_INTERNAL`；`sync` 侧常量保留（仍是端口语义的默认卷标识），`data.repository` 与 `security` 由此离开 SCC。
- **结果**：白名单 79 → 65（分层矩阵 32 → 31，包级环边 39 → 26），全部经 `python3 scripts/arch_check.py --prune-baseline` 同步，无手工编辑；SCC 收敛为 10 个包（`audio`、`browser`、`imageviewer`、`navigation`、`player`、`settings`、`sync`、`sync.sftp`、`sync.smb`、`ui.components`）。`./scripts/check.sh` 通过，单测 1443 条无回归。
- **放弃的方案**：
  - 保留单文件、改用"按符号归属组件"的门禁规则——规则会从"看文件路径"变成"解析类名"，门禁脚本与人工核对成本都上升，而文件拆分本身就足以表达契约/实现的边界。
  - 删除 `sync.VOLUME_ID_INTERNAL`、全仓改用 `storage.VolumeIds`——C1 之后仍有 4 个生产类引用该别名（C1 之前为 5 个，第 5 个是 `UserPreferencesRepository`），加上大量测试，属于 T8 遗留端口退役的范围，不在本决策内顺手做。
- **影响文件**：`sync/SyncStoragePort.kt`、`sync/DualVolumeSyncStoragePort.kt`、`sync/LegacySyncStoragePort.kt`、`sync/StorageExceptionTranslatingSink.kt`、`storage/MediaVolumeRegistry.kt`、`data/repository/UserPreferencesRepository.kt`、`di/SyncModule.kt`、`scripts/arch_baseline.json`、`app/detekt-baseline-debug.xml`、`ARCHITECTURE.md`、`docs/specs/{architecture,sync,storage-security}.md`

## ADR-010 错误码场景真值表与预览页进度订阅隔离

- **状态**：已采纳
- **日期**：2026-12-08
- **背景**：ADR-005 定下"同一错误码按场景映射文案"的原则后，`sync/ErrorMessageMapper.kt` 的提示文案 `when` 与 `sync/SyncPreviewScreen.kt` 的预览 issue `when` 各写一遍（21 个码两张表），改一处漏一处无人察觉。`UNKNOWN_HOST` / `CONNECTION_REFUSED` / `TIMEOUT` 三条文案用 `%s` 拼入服务器主机名，违反红线 4（敏感信息不进 UI）。`SyncPreviewScreen` 顶层 Composable 直接订阅 `viewModel.progress`，500ms 一次的进度更新让整个预览页重组，门禁 `screen_progress_subscription` 因此留有 1 条白名单。
- **决策**：
  1. **单一真值表**：`internal data class SyncErrorResources(message, previewIssue)` + `internal fun syncErrorResources(code): SyncErrorResources`，`when (code)` 穷尽且无 `else`（新增错误码时编译器要求补行，而不是静默落到通用文案）。`syncErrorMessage` = 真值表 `.message` → `getString`；预览页 issue 取 `.previewIssue`；设置页的存储管理也直接取 `.previewIssue`，不再引用预览页文件。唯一例外是 `INSUFFICIENT_SPACE` 带字节数的提示文案（`expectedBytes > 0 && availableBytes >= 0`），在取表之后替换参数。
  2. **错误文案不含主机名**：删除把 stdlib 网络异常委托给 `syncErrorMessage` 的兼容垫片与 `syncErrorMessage` 的 `host` 参数（仓内不再有任何引用），三个网络码统一用通用文案；`SyncException.host` 只用于日志诊断。主机指纹的信任提示（TOFU）不是错误文案，保持不变。
  3. **进度订阅隔离在 `RunningContent`**：`SyncPreviewScreen` 顶层只收低频状态；`RunningContent(state, progress: StateFlow<SyncProgress>, paddingValues, stopping)` 内部 `collectAsStateWithLifecycle()`，`Running` / `Cancelling` 两个调用点都传入 `viewModel.progress`。
  4. **升级兼容（历史日志行）**：Room 停在 v6，v13.6.0 及更早版本落库的 `sync_log.errorMessage`（只有文本、没有错误码）会跨升级存活，其中三类网络错误文案带主机名。`di/SyncLogLegacyErrorScrubCallback` 在每次打开数据库时把这三种旧格式（v11.2.0 起引入、移除前未改写、仅 `values/` 一种语言）按 `LIKE` 前缀改写为真值表 `.message`；日志行与其他列保留，通用文案不匹配旧格式所以重复打开幂等。

- **结果**：`screen_progress_subscription` 白名单 1 → 0；T6 的 `settings.StorageManagementScreen → sync.syncPreviewErrorResource` 随之消除（分层矩阵 31 → 30）；总白名单 65 → 63。`ErrorMessageMapperTest` 19 → 14 条（11 条主机名格式化用例随行为删除，新增 6 条：真值表两场景非零、逐码等于改动前的两张表、委托一致、21 个码全部走无参重载且 host/path 不进格式化参数），新增 `SyncRunningContentComposeTest`（250/1000 → 800/1000 字节时百分比随之变化，DELETE 模式不显示进度数字）。新增 `SyncLogLegacyErrorScrubTest`（经 `DatabaseModule.provideDatabase` 打开含 v13.6.0 旧行的 v6 库：三种旧格式改为对应通用资源，不带主机名的失败行/成功行与其他列不变，重开幂等）。`./scripts/check.sh` 通过。
- **放弃的方案**：
  - 两张 `when` 各自保留、用测试互锁——能发现漂移，但仍是两处维护；真值表把“码 → 资源”收成一处——编译器只保证错误码覆盖（`when (code)` 穷尽、新增码必须补行），两场景的资源身份由 `ErrorMessageMapperTest` 的 fixture 逐码校验。
  - 主机名保留、在 UI 侧打码——打码逻辑要跟着每个调用点走，漏一处就再次泄漏；文案里不带主机名才没有可漏的东西。
  - 历史日志行在读取点打码或整行删除——打码要跟着每个读取点走，删行会丢掉同步历史；打开数据库时直接改写数据，读取点无需知情。
  - 按 T10 原计划抽 `SyncProgressSection(progress)`——进度只在运行态内容里展示，把 `StateFlow` 直接传给运行态内容，隔离点最小，顶层不再持有进度引用。
- **影响文件**：`sync/ErrorMessageMapper.kt`、`sync/SyncPreviewScreen.kt`、`settings/{SyncSourceEditScreen,SyncRelationEditScreen,StorageManagementScreen}.kt`、`app/src/main/res/values/strings.xml`、`di/{DatabaseModule,SyncLogLegacyErrorScrubCallback}.kt`、`app/src/test/java/cn/vectory/syncplayer/sync/{ErrorMessageMapperTest,SyncRunningContentComposeTest}.kt`、`app/src/test/java/cn/vectory/syncplayer/di/SyncLogLegacyErrorScrubTest.kt`、`app/src/test/java/cn/vectory/syncplayer/settings/StorageManagementViewModelTest.kt`、`scripts/arch_baseline.json`、`app/detekt-baseline-debug.xml`、`ARCHITECTURE.md`、`docs/specs/{conventions,storage-security,architecture}.md`

## ADR-011 查看方契约组件 `playback` 与跨功能共享状态下沉 `ui.state`

- **状态**：已采纳
- **日期**：2026-12-08
- **背景**：ARCHITECTURE.md §2.4 的 T5：`imageviewer` / `player` / `settings` 直接引用 `browser` 的内部类型（`UndoDeleteUseCase`、`UndoResult`、`ErrorEvent`、`RetryableSubscription`、`SubscriptionState`、`safeErrorDetail`），共 15 条分层违例，并让 `player` / `imageviewer` / `settings → browser` 成为环边。撤销删除必须是进程内唯一实例（全进程唯一 undo 历史 + 待提交硬删除债务；第二个实例会让查看器绕过另一页面挂起的硬删除），所以不能靠"各功能各持一份"来解耦
- **决策**：
  1. **新增组件 `playback`**（`playback.**`，登记在 `scripts/arch_check.py` 的 `FIXED_COMPONENTS`）：查看方共享契约的唯一住所，自身只可引用 `domain`（与自身）；只有 `browser` / `player` / `imageviewer`、`navigation`、`di` 可以引用它（`settings`、`ui`、`sync_*`、基础层以及 `app_root` / `audio` / `security` / `debug` 一律禁止）。首批契约：`playback.actions.PlaybackUndo`（`performTrashToggleNoGuard` + `undo`，默认参数定义在接口上）与 `UndoResult`；队列契约（锚定队列、`VideoQueue` / `ImageQueue`、保存键）下一步迁入 `playback.queue`
  2. **实现留在 owner，接线只在 `di`**：`browser/UndoDeleteUseCase` 实现 `PlaybackUndo`，`di/PlaybackUndoModule` 以 `@Binds @Singleton` 绑定；用例自身的 `@Singleton` 构造不变，所以全进程只有一个撤销实例（`PlaybackUndoBindingTest` 固定该绑定）。不把整个文件操作引擎搬进 `playback`：删除 / 回收 / 待提交债务本就是 `browser` 的应用操作，整体迁移还会把按路径键的遗留存储引用一起带走
  3. **跨功能共享的表现状态下沉 `ui.state`**：`SubscriptionState` / `RetryableSubscription`（惰性启动、失败可重试、取消透传）与 `ErrorEvent(message, seq)` 从 `browser` 移到 `ui.state`——`ui` 不得引用功能包、功能包之间也不得互引，共享层是唯一合法住所。浏览器、搜索、图片查看器共用 `ErrorEvent`；播放器自有的 `ErrorEvent` 不动
  4. **诊断助手下沉 `domain.sync`**：`safeErrorDetail(Throwable)` 只依赖 `SyncErrorCode`，移到 `domain/sync/SafeErrorDetail.kt`；输出只含错误码名与异常类简单名（`SafeErrorDetailTest` 用敏感哨兵固定不泄漏 message / cause 文案）
  5. **Hilt 绑定模块用 `interface`**：`PlaybackUndoModule` 写成 `interface`（仓内先例 `di/MediaBindingsModule.kt`）；`abstract class` 会新增 detekt `AbstractClassCanBeInterface`，而门禁禁止新增基线条目或 `@Suppress`
- **结果**：T5 的 15 条 layering 全部消除；`settings → browser`、`imageviewer → browser`、`player → browser` 三条 scc 环边随之消失（三个包不再引用 `browser`）；合入后白名单 45 条（分层 15 / SCC 23 / legacy 5 / module 2 / progress 0）；`arch_check --self-test` 9/9（新增 `_t_playback_component`）。`browser → sync` 仍是合法依赖（文件引擎），不受影响。19 个单测 + 2 个 androidTest 改为 mock `PlaybackUndo`；新增 `SafeErrorDetailTest`（2 条）、`PlaybackUndoBindingTest`（3 条）
- **放弃的方案**：
  - 把 `UndoDeleteUseCase` 整体搬进 `playback` 或 `domain`——会连同 `browser` 的文件引擎、仓库与按路径键的遗留存储引用一起迁移，破坏"契约在上、实现在 owner"的方向，且 `domain` 是纯 Kotlin 叶子
  - 在 `navigation` 里定义撤销 / 队列契约——`navigation` 已与 `player` / `imageviewer` 成环，把更多契约放进去只会扩大环；独立的 `playback` 组件只依赖 `domain`，引用它不会产生环
  - 让 `player` / `imageviewer` 各自构造撤销用例——破坏"全进程唯一 undo 历史 + 待提交硬删除债务"的安全语义
  - 把 `browser.ErrorEvent` 提升为 `playback` 的类型——`ErrorEvent` 是通用表现状态（message + seq），不是查看方契约；`ui.state` 才是跨功能共享状态的归宿
- **影响文件**：`playback/actions/PlaybackUndo.kt`、`ui/state/{RetryableSubscription,ErrorEvent}.kt`、`domain/sync/SafeErrorDetail.kt`、`di/PlaybackUndoModule.kt`、`browser/{UndoDeleteUseCase,BrowserViewModel,SearchViewModel,FileOperationsUseCase,BrowserScreen}.kt`、`player/{PlayerViewModel,PlayerScreen}.kt`、`imageviewer/{ImageViewerViewModel,ImageViewerScreen}.kt`、`settings/{SyncRelationListViewModel,SyncSourceListViewModel,GainAnalysisViewModel}.kt`、`navigation/AppNavHost.kt`、`scripts/arch_check.py`、`scripts/arch_baseline.json`、`ARCHITECTURE.md`、`docs/specs/architecture.md`；测试 `app/src/test/java/cn/vectory/syncplayer/di/PlaybackUndoBindingTest.kt`、`app/src/test/java/cn/vectory/syncplayer/domain/sync/SafeErrorDetailTest.kt`

## ADR-012 UI 装配归位：业务菜单归功能包、Hilt 模块归 `di`、共享返回守卫

- **状态**：已采纳
- **日期**：2026-12-08
- **背景**：ARCHITECTURE.md §2.4 的 T4 / T9 残余与 Stage 5a 之前的三处装配错位：`ui/components/ItemContextMenu.kt` 渲染的是 `browser` 的移除范围 / 所有权类型与 `data.model.{BrowseItem,FolderStats}`（业务菜单，不是通用组件）；`groupSha256Fingerprint` 住在 `navigation`，`HostFingerprintViewModel` 定义在 `navigation/AppNavHost.kt`（`navigation` 因此引用 `ui.components` 与 `data.repository`）；`PreviewDeleteScopeModule`、`SearchDispatcherModule` 两个 `@Module` 写在功能文件里；八个设置页各有一份顶栏与返回防连点逻辑。这些让 `ui.components`、`navigation` 与功能包互为环边
- **决策**：
  1. **业务菜单归 owner**：`ItemContextMenu.kt` 原样迁入 `browser/`（只改包名与 import）。`ui.components` 只保留无业务类型的通用组件（T4 目标态）；不把菜单做成"通用 slot 壳"留在 `ui`——调用方仍要传业务类型，只是把违例挪到调用点
  2. **指纹格式化归 `ui.util`**：`groupSha256Fingerprint` 迁到 `ui/util/FingerprintFormat.kt`（internal），与唯一的 UI 消费方 `HostFingerprintCard` 同层；`navigation` 不再引用 `ui.components`
  3. **`HostFingerprintViewModel` 归 `sync/`**：从 `AppNavHost.kt` 原样迁到 `sync/HostFingerprintViewModel.kt`，并在 `arch_check.py` 的 `SYNC_UI_STEMS` 登记（组件 `sync_ui`）；`navigation` 不再引用 `data.repository`
  4. **设置页共享一次性返回守卫**：`ui/components/NavigatingBackState.kt`（`isNavigatingBack` + `navigateBack(block)`：先置位再执行 `block`，之后的调用一律丢弃，直到该组合离开）与 `ui/components/NavigatingBackTopBar.kt`（`TopAppBar`，返回图标触发后置灰）。八个设置页共用；页面收尾（取消分析 / 重建等）仍写在各自传给 `navigateBack` 的 `onBack` lambda 里，顺序不变。八页都没有顶栏动作，所以不设 actions slot（只共享完全相同的部分）。代价：`settings → ui.components` 成为新的合法依赖
  5. **Hilt 模块归 `di/`，限定符留消费方**：`PreviewDeleteScopeModule`、`SearchDispatcherModule` 字节不变地迁入 `di/`；限定符 `sync.PreviewDeleteScope`、`browser.DefaultDispatcher` 留在各自消费方包（功能包不得引用 `di`）。ADR-004「影响文件」里"`PreviewDeleteScopeModule` 在 `sync/SyncPreviewViewModel.kt`"的位置表述以本条为准（追加说明，不改写原文）
- **结果**：`arch_check` 白名单 45 → 21（分层 15 → 8、SCC 23 → 8、遗留端口 5、`module_outside_di` 2 → 0）；原 10 包大环分裂为 `{navigation, player, imageviewer}` 与 `{sync, sync.sftp, sync.smb}` 两个三元环（分别由 T3 与工厂下沉消除）。detekt 基线 759 → 751（9 条因签名不再带 `@OptIn` 前缀而重设键，8 条消失）。新增 `NavigatingBackTopBarTest`（2 条）、`PreviewDeleteScopeModuleTest`（3 条，以行为断言 SupervisorJob 语义：失败子协程不拖垮根作用域）、`SearchDispatcherModuleTest`（3 条）
- **放弃的方案**：
  - 把 `ItemContextMenu` 留在 `ui` 并加白名单——白名单只减不增，且菜单的入参本来就是业务类型
  - 把 `HostFingerprintViewModel` 留在 `navigation`——`navigation → data` 是矩阵禁止方向；它是预览页的附属 UI 状态，归宿是 `sync_ui`
  - 在 `navigation` 放共享返回守卫——`navigation` 已与 `player` / `imageviewer` 成环；功能包共享组件的合法住所是 `ui.components`
  - 把两个限定符一起迁进 `di/`——功能包不得引用 `di`（T2 之后 `di` 只剩 `@Module`）
- **影响文件**：`browser/ItemContextMenu.kt`、`ui/components/{NavigatingBackState,NavigatingBackTopBar}.kt`、`ui/util/FingerprintFormat.kt`、`sync/HostFingerprintViewModel.kt`、`di/{PreviewDeleteScopeModule,SearchDispatcherModule}.kt`、`navigation/{AppNavHost,NavigationHelper}.kt`、`settings/*Screen.kt`（八页）、`scripts/arch_check.py`、`scripts/arch_baseline.json`；测试 `app/src/test/java/cn/vectory/syncplayer/di/{PreviewDeleteScopeModuleTest,SearchDispatcherModuleTest}.kt`、`app/src/test/java/cn/vectory/syncplayer/ui/components/NavigatingBackTopBarTest.kt`
- **残余风险**：返回守卫按组合实例生效，页面离开组合后即重置；`onBack` 若未能真正离开页面（例如导航被拦截），该页的返回图标会保持置灰，直到该页离开组合（守卫状态随 `remember { NavigatingBackState() }` 存活于整个组合实例，与重构前各页自有标志位的行为一致）。未做设备冒烟（改动均为原样迁移 / 去重），建议按 `SMOKE_TESTS.md` 对设置页返回连点做一次手工确认

## ADR-013 存储端口必填注入，远端客户端工厂契约化并下沉 `di`

- **状态**：已采纳
- **日期**：2026-12-08
- **背景**：五个生产消费者（`SyncEngine`、`SyncDeleteExecutor`、`SyncDownloadPipeline`、`FileOperationsUseCase`、`StorageManagementViewModel`）把 `SyncStoragePort` 参数默认成手工构造的 `LegacySyncStoragePort`。Dagger 不应用 Kotlin 默认参数，生产一直使用 DI 绑定的 `DualVolumeSyncStoragePort`，默认值只有单元测试在用，却让生产源集持有一个单卷旧实现（`legacy_storage_port` 白名单 5 条）。`sync/RemoteFileClientFactory.kt` 是直接 `new` 适配器的具体类，使 `sync ↔ sync.smb / sync.sftp` 成环（`scc_cycle` 白名单 4 条）
- **决策**：
  1. **端口参数一律必填、没有默认实现**；只为默认值服务的构造参数一并删除（`SyncDeleteExecutor`、`FileOperationsUseCase` 的 `mediaFileStoreLazy`）。`LegacySyncStoragePort` 以 `git mv` 降到 `app/src/test`（同包同名）作为测试替身，测试改为显式传入等价实例
  2. **`RemoteFileClientFactory` 变为只含契约的 `fun interface`**；`@Provides @Singleton internal fun provideRemoteFileClientFactory(...)` 放在 `di/SyncModule.kt`，保留 AND-090 的 dispatcher 透传。`mockk<RemoteFileClientFactory>()` 的 21 处测试用法不变
  3. `arch_check.py` 的 `legacy_storage_port` 规则保留为 0 条存量的守卫，不删除
- **结果**：`arch_check` 白名单 21 → 12（`legacy_storage_port` 5 → 0、`scc_cycle` 8 → 4）；`sync` 三元环消除，只剩 `navigation ↔ player / imageviewer`。detekt 基线减 1（`TooManyFunctions:LegacySyncStoragePort.kt`）。单测 138 suites / 1447 不变（独立工作树的数字；合入 `main` 时 Stage 5a 已先合入，实际为 141 / 1455）；运行时行为不变（同一单例作用域、同一 `when` 构造）
- **放弃的方案**：
  - 保留默认参数——白名单不减，生产源集继续携带无人使用的实现
  - 彻底删除 `LegacySyncStoragePort`——会迫使十余个测试各写一份 fake，且测试替身本身没有架构风险
  - 新建 `di/RemoteFileClientModule.kt`——`SyncModule` 未触发 detekt 阈值，无需新文件
- **影响文件**：`sync/{SyncEngine,SyncDeleteExecutor,SyncDownloadPipeline,SyncStoragePort,RemoteFileClientFactory}.kt`、`browser/FileOperationsUseCase.kt`、`settings/StorageManagementViewModel.kt`、`di/SyncModule.kt`、`app/src/test/java/cn/vectory/syncplayer/sync/LegacySyncStoragePort.kt`、`scripts/arch_baseline.json`、`app/detekt-baseline-debug.xml`、`docs/specs/{architecture,sync}.md`
- **遗留（Stage 7）**：`SyncEngine` → `SyncDownloadPipeline` 的 `mediaFileStoreLazy` 直通（管线内 `val store = mediaFileStore` 是死读取）；`StorageManagementViewModel.usableSpace()` 直连 `MediaFileStore`；`ScanStorageProbe.storagePort: SyncStoragePort? = null` 只用于卷恢复，探针本体直接读 `MediaFileStore.probeFinalized`——同样未经端口。合入后生产共七个必填写法（背景里的五个，加上原本就必填的 `SettingsViewModel`、`MetadataRebuildViewModel`）

## ADR-014 队列契约归 playback：锚定队列、双单例与保存键

- **状态**：已采纳
- **日期**：2026-12-08
- **背景**：锚定 ID 队列（CAS 消费、AND-071 快照语义）与保存键原本在 `navigation/VideoQueue.kt`、`navigation/ImageQueue.kt`，而 `player` / `imageviewer` 必须直接消费队列，形成 `navigation ↔ player / imageviewer` 三元环（4 条环边）与 T3 的 4 条分层违例。`navigation/NavigationHelper.kt` 只是包着两个队列的 `@HiltViewModel`，已无任何引用方
- **决策**：
  1. **队列契约本体迁入 `playback.queue`**：`open class AnchoredIdQueue`（CAS 逻辑原样）+ `@Singleton class VideoQueue` / `ImageQueue`（各自继承，仍是两个独立单例）+ 顶层常量 `SAVED_VIDEO_IDS_KEY = "videoIds"`、`SAVED_IMAGE_IDS_KEY = "imageIds"`。`playback` 仍只依赖 `domain` 与自身，矩阵对它的禁止方向不变
  2. **`navigation` 只做协调**：保留 `QueueNavigationCoordinator`、`QueueSnapshotStore`、`AppNavHost`、`Route`；删除 `NavigationHelper.kt`
  3. **不变量逐项保持**：保存键、队列令牌键、快照格式、恢复顺序不变；同名 ID 在两条队列间不串台；`consumeIds` 一次性消费
- **结果**：`arch_check` 白名单 12 → 4（`layering` 8 → 4、`scc_cycle` 4 → 0）；`navigation` 离开所有环。新增 `playback/queue/AnchoredIdQueueTest.kt`（错误锚点不消费、一次性消费、双队列同 ID 隔离）；单测 141 → 142 suites / 1455 → 1458 条；`AuroraSeekLifecycleTest`、`AuroraSemanticsTest` 只改 import。运行时行为不变
- **放弃的方案**：
  - 队列并入 `QueueNavigationCoordinator`——`player` / `imageviewer` 仍要引用 `navigation`，环不变
  - 用一个带 `MediaKind` 参数的通用队列取代两个单例——会改动 DI 绑定与 ADR-004 的"双队列独立实例"策略，运行时风险高于收益
  - 让功能页经回调拿队列、契约留在 `navigation`——T3 目标态明确契约本体不在 `navigation`，回调化只是把依赖藏进高阶函数
- **影响文件**：`playback/queue/AnchoredIdQueue.kt`、`navigation/{AppNavHost,QueueNavigationCoordinator}.kt`、`player/PlayerViewModel.kt`、`imageviewer/ImageViewerViewModel.kt`、`scripts/arch_baseline.json`、`docs/specs/architecture.md`；删除 `navigation/{VideoQueue,ImageQueue,NavigationHelper}.kt`；测试 `app/src/test/java/cn/vectory/syncplayer/playback/queue/AnchoredIdQueueTest.kt` 及 14 个单测、2 个 androidTest 的 import
- **残余风险**：未做设备冒烟（原样迁移）；建议按 `SMOKE_TESTS.md` 连续切歌与图片翻页各确认一次队列顺序

## ADR-015 网格项归 browser，类型无关的 DetailCard

- **状态**：已采纳
- **日期**：2026-12-08
- **背景**：`ui.components` 里的 `FolderGridItem` / `VideoGridItem` / `Thumbnail` 只有 `browser` 使用，却引用 `provider.MediaUris`（`ui` 禁止引用 `provider`，3 条违例）；`HostFingerprintCard` 引用 `data.repository.HostFingerprint`（1 条违例），被 `settings` 与 `sync_ui` 两个调用方共用，任何一侧都收不下它
- **决策**：
  1. **三个网格项文件 `git mv` 到 `browser/`**，内容不变；`browser` 包内原本就在 `app/src/test/…/browser/` 的三个测试只删除不再需要的同包 import（`VideoGridAspectRatioTest` 3 处，另两个测试未改动）
  2. **`HostFingerprintCard` 换成类型无关的 `ui/components/DetailCard.kt`**：只有 `Surface` + `Column` 容器与内容 slot，不含任何业务类型；`settings/SyncSourceEditScreen.kt` 与 `sync/SyncPreviewScreen.kt` 各保留一个私有 Composable 渲染同样四行文案
  3. **接受的取舍**：约 20 行布局重复，换 `ui.components`"无业务类型"约束在 T4 之后仍成立
- **结果**：`arch_check` 白名单 4 → 0，五条规则全部清空——分层矩阵与包级无环两条不变量首次全部达标（逐提交：网格项迁移那一条把分层存量 4 → 1，`DetailCard` 那一条 1 → 0）；单测 142 suites / 1458 条不变；运行时行为不变
- **放弃的方案**：
  - 把 `HostFingerprint` 下沉到 `domain` 让卡片留在 `ui`——它是 data 层的 TOFU 记录模型，下沉会把存储语义带进 `domain`
  - 把卡片搬进 `sync/`——`settings` 不得引用 `sync_ui`（矩阵），`SyncSourceEditScreen` 会破规
  - 给 `DetailCard` 加四个文案参数——等于把业务字段重新塞回通用组件，slot 更干净
- **影响文件**：`browser/{FolderGridItem,VideoGridItem,Thumbnail}.kt`、`ui/components/DetailCard.kt`、`settings/SyncSourceEditScreen.kt`、`sync/SyncPreviewScreen.kt`、`scripts/arch_baseline.json`、`docs/specs/architecture.md`；删除 `ui/components/HostFingerprintCard.kt`；测试 `app/src/test/java/cn/vectory/syncplayer/browser/VideoGridAspectRatioTest.kt`（只删 3 个同包 import）
- **残余风险**：纯迁移与容器抽取，未做设备冒烟；建议按 `SMOKE_TESTS.md` 浏览页网格与指纹卡片各看一次

## ADR-016 同步通知的内容 Intent 契约化并下沉 `di`

- **状态**：已采纳
- **日期**：2026-12-08
- **背景**：`sync/SyncNotificationHelper.kt` 的 `createSyncPendingIntent` 直接构造 `Intent(context, MainActivity::class.java)`，把"打开哪个 Activity"与 `navigateTo` / `notification_relation_id` 两个导航 extras 的协议写死在 sync 包里；helper 的三个双参重载还把"构建 Intent"与"发通知"绑在一起，sync 层因此反向依赖装配根
- **决策**：
  1. **契约归 sync**：新增 `sync/SyncContentIntentFactory.kt`——`fun interface SyncContentIntentFactory { fun forRelation(context, relationId: Long): PendingIntent }`，常量 `ACTION_NAVIGATE_SYNC`、`EXTRA_SYNC_RELATION_ID` 一并声明在契约侧
  2. **接线归 `di`**：`di/SyncModule.kt` 的 `@Provides @Singleton internal fun provideSyncContentIntentFactory()` 是唯一生产实现，Intent 的 component / action / extras / flags 与 `requestCode = relationId % Int.MAX_VALUE`、`FLAG_UPDATE_CURRENT or FLAG_IMMUTABLE` 原样迁入
  3. **helper 只收 PendingIntent**：删除 `createSyncPendingIntent` 与三个双参重载，通知的构建函数一律由调用方传入已构建好的 PendingIntent；`SyncService` 注入工厂并在前台通知与进度更新两处调用
  4. **矩阵补线**：`arch_check.py` 的分层矩阵把 `app_root` 加为 sync 四个组件（`sync_usecase` / `sync_port_impl` / `adapter_remote` / `sync_ui`）的禁止目标，自测 `_t_sync_app_root`；该边界从"靠 grep"变为门禁
- **结果**：`grep -rn "MainActivity" app/src/main/java/cn/vectory/syncplayer/sync/` 为空；`arch_check` 白名单保持 0；单测 142 → 143 suites / 1458 → 1460 条（新增 `di/SyncContentIntentFactoryTest.kt`：同一 relation 两次构建相等、不同 relation 不等，并断言 component / action / extras / flags）；通知的 id / channel / 文案 / 点击行为不变
- **放弃的方案**：
  - 让 helper 自己注入工厂——helper 是 `object`，不是 Hilt 入口，改成可注入就要把所有调用点改成实例调用
  - 把两个 extras 常量挪进 `navigation/`——`sync` 不得引用 `navigation`（矩阵），方向反了
  - 在 `MainActivity` 旁写一个扩展函数供 sync 调用——同样是 sync → app_root，只是换了个写法
- **影响文件**：`sync/{SyncContentIntentFactory,SyncNotificationHelper,SyncService}.kt`、`di/SyncModule.kt`、`scripts/arch_check.py`、`docs/specs/{architecture,sync}.md`、`ARCHITECTURE.md`；测试 `app/src/test/java/cn/vectory/syncplayer/di/SyncContentIntentFactoryTest.kt`、`app/src/test/java/cn/vectory/syncplayer/sync/SyncNotificationHelperTest.kt`
- **残余风险**：未做设备冒烟——没有单测实例化 `SyncService`，注入关系只由 Hilt 编译期校验；通知点击跳转按 `SMOKE_TESTS.md` 手工确认一次。`requestCode` 只在 relationId 相差 ≥ 2³¹−1 时碰撞，与改动前一致

## ADR-017 下载管线按 Run、Lane、Download、Attempt 分段

- **状态**：已采纳
- **日期**：2026-12-08
- **背景**：`sync/SyncDownloadPipeline.kt` 的 `executeSyncLocked` 把一次同步运行的全部状态（卷调度、lane 并发、预约、回滚登记、取消收尾、结果落库）放在同一层嵌套里，锁段（打开 sink / finalize + CAS）与网络传输交错在同一函数内，难以局部回答"传输是否在配置锁外""取消是否只写一次 CANCELLED"；拆分前没有测试直接钉住预检、配置写使 parked 传输失效、lane 关闭取消这三条边界。
- **决策**：
  1. **先补特征测试再拆**（`ece5d28`）：`missing relation publishes preflight counts exactly once`、`configuration writer can invalidate a parked transfer before finalize`、`lane close cancellation keeps one committed download` 三条对着原实现跑绿后才动结构
  2. **单文件内分段，不新增顶层类型**：`Run`（一次运行）→ `Lane`（一个卷，复用自己的远端客户端）→ `Download`（一个下载项：预约、重试、回滚登记）→ `Attempt`（一次重试：写入阶段 + sink）；`RunInput` / `WriteInput` 收拢参数。对外签名（构造参数与 `executeSyncLocked` 的九个参数）不变，`SyncEngine` 调用方零 diff
  3. **锁段显式化为三个连续步骤**：`openAttempt`（第一次持锁：核验配置 + 打开 sink）→ `transferAndClose`（锁外）→ `finalizeAndCommit`（第二次持锁：重新核验配置 + finalize + 可读性探针 + CAS，CAS 后仍检查取消）
  4. **`NonCancellable` 只保留六处**（取消收尾 1、`downloadOne` 回滚 2、尝试回滚 2、元数据提交 1），不新增；`CancellationException` 先传播的 catch 顺序原样保留
  5. **为满足 detekt 的函数长度 / 复杂度上限额外抽出四个连续片段**：`resolveSource`、`probePendingTmp`、`reserveSpace`、`closeClient`；`withStorageError` 统一 finalize 与探针的异常映射
  6. **六处 `catch (e: Exception)` 加 `@Suppress("TooGenericExceptionCaught")`**：它们是既有的运营契约（取消先传播之后的兜底），迁移位置不顺带改契约
- **结果**：逐提交门禁全绿，最终 `33413ad` 为 143 suites / 1463 tests / 0 failed；`arch_check` 五条规则全 0；detekt 基线只删不增（清理 36 条过期项）。模拟器冒烟：取消 / 恢复通过；SD 卡离线期间扫描无候选、重置按钮禁用、11 行保留，重新挂载后播放恢复。
- **放弃的方案**：
  - 拆成多个顶层文件 / 类——四个分段只共享管线私有状态，提成顶层类型要么暴露内部可变状态，要么要新建一组接口；留待确有第二处复用时再提
  - 改成 Channel / Flow 流水线——会把"两次持锁 + 锁外传输"的时序藏进操作符，取消收尾的单写语义更难钉测试
  - 借拆分之机收紧 catch 范围——属于行为变更，不与纯重构提交混杂；需要时单独立项
- **影响文件**：`sync/SyncDownloadPipeline.kt`、`app/src/test/java/cn/vectory/syncplayer/sync/SyncDownloadPipelineTest.kt`、`app/detekt-baseline-debug.xml`、`docs/specs/sync.md`、`ARCHITECTURE.md`（不变量 13）
- **残余风险**：分段后文件仍约 1200 行（四个 `inner class` 同文件）。模拟器上播放外卷文件时弹出 SD 卡，`vold` 向持有卡文件描述符的进程发 SIGINT 导致进程退出——拆分前的 `4de6e38` APK 同样复现，属平台行为而非回归；实体卡热拔插未验证，建议按 `SMOKE_TESTS.md` §5 在真机补一次。

## ADR-018 BouncyCastle 单版本钉齐，发版前 keep-rule 门禁，不加 release 变体单测

- **状态**：已采纳
- **日期**：2026-12-08
- **背景**：
  - 依赖清单只直接声明 `bcprov-jdk18on` / `bcutil-jdk18on`，`bcpkix-jdk18on` 由 sshj 0.41.2 传递引入且是 1.84——与另外两个构件的 1.87 不一致（`bcpkix` 无重复类，所以 `checkReleaseDuplicateClasses` 抓不到）。
  - 发版 APK 经 R8 minify，而单测在任何变体都跑在未混淆的 `.class` 上，覆盖不到「keep 规则失效 → 反射入口被裁 → `InternalError` 绕过 `catch (Exception)` → 崩溃」这类回归（历史：`ce8c7d7` SMB MD4 error、`08ad219`）。
  - `docs/release.md` 曾把门禁只用 `testDebugUnitTest` 解释为「release 开 R8 会 strip 测试类」；实际 AGP 只为 `testBuildType`（默认 `debug`）创建单测任务，根本不存在 `testReleaseUnitTest`。
- **决策**：
  1. `bcprov` / `bcutil` / `bcpkix` 三个 BouncyCastle 构件钉在同一个 `version.ref`（`gradle/libs.versions.toml`），`bcpkix` 改为直接依赖。
  2. 新增 `scripts/release_keep_check.sh <apk>`：解出 `classes*.dex`，用 build-tools 的 `dexdump` 断言 jcifs-ng / sshj 按反射或按名称到达的 13 个入口点（BouncyCastle Provider 与 `*$Mappings`、MD4 / SHA256 / HMac / KDF、`BcPEMDecryptorProvider`、`Argon2BytesGenerator` 的类与 `<init>` 描述符，以及 `jcifs.util.Crypto` / `SSHClient` / `HostKeyVerifier` 的类存在）在 R8 之后仍在；任何缺失或无法检查（缺 dexdump、不是 APK、没有 dex）都以 1 退出（fail-closed）。`scripts/release.sh` 在 `assembleRelease` 成功后、归档与打 tag 之前调用它。
  3. 删除 `app/proguard-rules.pro` 中匹配不到任何类的过期规则（eddsa keep / dontwarn、`sun.security.x509.X509Key`）。
  4. 门禁**不**加入 release 变体单测；R8 之后的产物由 `assembleRelease` 自带的 `lintVitalRelease`、keep-rule 检查和 `SMOKE_TESTS.md` 第 2 条（必须在 release 构建上重跑）覆盖。
  5. `app/lint.xml` 新增唯一一条局部豁免：`TrustAllX509TrustManager` 仅对 `bcpkix-jdk18on` 这个 jar（其 `org.bouncycastle.est.jcajce.JcaJceUtils$1` 是 EST 客户端工具里 `checkServerTrusted` 为空的 `X509TrustManager`；本应用只用 sshj 密码认证与 TOFU，不走 EST、无 `X509TrustManager` / `SSLContext` 用法）。app 源码里的同类问题照常报出（已用探针文件验证）。
- **结果**：release 运行时 classpath 上只剩 1.87 一条 BC 版本（`dependencyInsight` 确认 sshj 解析到 1.87）；R8 输出在删除过期规则前后 `Missing class` 0 → 0、dex 字节一致；`lintDebug` 73 → 72 类告警。keep-rule 检查在一次性签名的 release APK 上 13/13 通过，并对五种人为破坏（类改名、构造器描述符改动、仅类名条目改名、构造器被裁剪、非 APK 输入）逐一以 1 退出。
- **放弃的方案**：
  - 把 `testReleaseUnitTest` 加进门禁——任务不存在；即便改成 `testBuildType = "release"`，单测跑的仍是未混淆类，覆盖不到 R8 输出，反而让 debug 变体失去单测。
  - 把 BC 全部降到 1.84——`bcprov` / `bcutil` 的 1.87 是为安全修复引入的，不该倒退。
  - 用纯 bash `read` 循环解析 dexdump 输出——实测每个 dex ≥ 18 s（awk 0.19 s），3.6M 行文本不值得落盘。
  - 按 issue 全局关闭 `TrustAllX509TrustManager`——会把 app 源码里真实出现的同类问题一起吞掉。
- **影响文件**：`app/build.gradle.kts`、`gradle/libs.versions.toml`、`app/proguard-rules.pro`、`app/lint.xml`、`scripts/release_keep_check.sh`、`scripts/release.sh`、`docs/release.md`、`SMOKE_TESTS.md`、`docs/specs/architecture.md`、`docs/specs/conventions.md`
- **残余风险**：入口点清单是手工维护的——升级 BouncyCastle / sshj / jcifs 或改 `app/proguard-rules.pro` 后必须同步核对清单，并重跑 `SMOKE_TESTS.md` 第 2 条；本检查只证明入口点 survived R8，不证明 SMB/SFTP 登录与 TOFU 流程可用。`dexdump` 输出格式随 build-tools 变化时 awk 模式可能失配（届时条目报 MISSING → fail-closed 退出，不会静默放行）。

## ADR-019 `PlayerScreen` 以 `createPlayer` 接缝钉在 JVM 测试之后，并按组合根拆分

- **状态**：已采纳
- **日期**：2026-12-08
- **背景**：
  - `player/PlayerScreen.kt` 有 1023 行：组合根、引擎监听器、手势监听器、进度轮询、ON_STOP 观察者、窗口 / 方向 effect、全部布局与 effect 都在一个函数体里。
  - 屏幕内部的接线（EOF 自动切下一个、手动切换、ON_STOP 保存、释放前保存、返回键、设置面板的返回拦截）没有任何 JVM 测试——`ExoPlayer` 在组合函数内部构建，Robolectric 上无法替换；既有单测只钉住 `PlayerViewModel` 与纯函数（`PlayerScreenSwitchAutoplayTest` 的 R5 用例用局部变量重新实现接线，钉的是辅助函数而不是调用点）。
  - 拆分的前提是先有「拆前拆后都通过」的行为测试，否则每一步都是盲改。
- **决策**：
  1. 公开签名 `PlayerScreen(viewModel, videoItemId, onExit)` 不变；新增 `internal` 重载多一个 `createPlayer: (Context) -> ExoPlayer`，`ExoPlayer.Builder` 链原样搬到公开重载里，函数体只做 `remember { createPlayer(context) }`。
  2. 新增 `PlayerScreenWiringTest`（Robolectric + `createAndroidComposeRule<ComponentActivity>()` + relaxed `mockk<ExoPlayer>` + 由 `MutableStateFlow` 支撑的 `mockk<PlayerViewModel>`）：按**行为**找出屏幕的监听器（`onIsPlayingChanged(true)` → `viewModel.setPlaying(true)`），13 个用例只断言 ViewModel / ExoPlayer 的调用、顺序与次数，不断言结构或文案。
  3. 文件按「组合根 + 无状态子文件」拆分：`PlayerScreen.kt` 只持有会话状态（`PlayerSessionState`：`currentMediaId` / `pendingAutoplay` / `isExiting`）、引擎对象（全部 keyless `remember`）、`togglePlay` / `switchToVideo` / `doExit` 与子调用；布局（`PlayerLayout.kt`）、反馈 effect（`PlayerFeedbackEffects.kt`）、换媒体 effect（`PlayerMediaSwitch.kt`）是无状态子文件，状态全部上提，按固定顺序无条件调用。
  4. 不变量显式冻结：每个 `LaunchedEffect` / `DisposableEffect` 的 key 集合不变（含按整个 `VideoItemEntity` 为 key 的换媒体 effect、按 `ev.seq` 为 key的错误 snackbar）；五个 `DisposableEffect` 的调用顺序不变（窗口保存并释放 → 注销监听器 → 生命周期观察者 → 手势绑定 → 预览提取器释放）；`rememberSaveable` 留在原位（保存键是位置性的）；错误遮罩仍是根 `Box` 的最后一个子节点。
  5. 四处复制粘贴的手动切换块先去重为一个局部闭包 `switchToVideo(targetId, overlay)`（语句顺序不变，NEXT 的 500 ms 守卫留在调用点），再拆分。
- **结果**：`PlayerScreen.kt` 1023 → 910 行；435 行位于四个新文件；单测 1460 → 1477（接线 13 + `resolveSeekSource` 4），全部在 `check.sh` 的 JVM 门禁内；detekt debug baseline 748 → 703 条（随 main 上其他阶段一并下降），新文件零告警；`androidTest` 源集仍可编译。
- **放弃的方案**：
  - 只靠 instrumented 测试覆盖接线——需要设备，进不了本地门禁，回归要等到发版前才发现。
  - 经 Hilt 注入 `ExoPlayer` 工厂以便替换——为了可测性改动生产依赖图，且 `ExoPlayer` 的生命周期本来就属于这个组合。
  - 直接按「布局 / 手势 / 生命周期」重写——没有行为测试的重写无法证明等价；所以先加接缝与测试，再做纯搬迁。
  - 把切换逻辑收进 `PlayerViewModel`——切换要读 `exoPlayer.playWhenReady` 与前台状态，属于组合层；且会改变已被测试钉住的调用顺序。
- **影响文件**：`player/PlayerScreen.kt`、`player/PlayerLayout.kt`、`player/PlayerFeedbackEffects.kt`、`player/PlayerMediaSwitch.kt`、`player/PlayerSessionState.kt`、`player/AuroraPlayerUi.kt`（两个测试 tag 与 `modifier` 参数）、`app/src/test/java/cn/vectory/syncplayer/player/PlayerScreenWiringTest.kt`、`app/src/test/java/cn/vectory/syncplayer/player/PlayerSeekSourceTest.kt`、`app/detekt-baseline-debug.xml`、`docs/specs/architecture.md`
- **残余风险**：JVM 上观察不到的仍是设备残余——沉浸式 / 亮度 / 系统栏 / 方向恢复、进程重建后的 `rememberSaveable`、后台轮询真正停止、真实 `setMediaItem` / EOF 时序与恢复位置精度、手势命中、解码器释放；发版前必须跑 `SMOKE_TESTS.md` 第 7、8 条与 `connectedDebugAndroidTest`。手势监听器、引擎监听器、轮询、ON_STOP 与窗口 effect 仍在 `PlayerScreen.kt` 里（Stage 9 第二部分，需要设备门禁）。接线测试用 mock 的 `ExoPlayer`，钉住的是「屏幕对播放器做了什么」，不是播放器本身的行为。
- **后续（2026-12-08，Stage 9 第二部分）**：手势监听器与绑定（`PlayerGestureBinding.kt`）、引擎监听器与注册、进度轮询、ON_STOP 观察者、窗口 / 方向 effect（`PlayerLifecycleEffects.kt`）按同样规则迁出，`PlayerScreen.kt` 累计 1023 → 677 行；新增 `PlayerGestureListenerTest`（19）与 `PlayerEngineListenerTest`（12）；设备门禁 `connectedDebugAndroidTest` 53 条通过。脚本化冒烟发现一个存量缺陷并已修复：窗口亮度覆写在退出播放器后残留——`PlayerWindowEffect` 的 dispose 原本只在进入时已有覆写的情况下恢复，而播放器正常进入时窗口没有覆写，亮度手势写入的覆写因此一直留到进程结束；现在无条件写回进入时的值（`PlayerWindowEffectTest` 3 条锁定，`SMOKE_TESTS.md` 第 7 条新增第 6 步，模拟器复验退出后覆写消失）。仍需设备的残余缩小为：进程重建、真实播放时序、锁屏路径、加密外卡媒体。

## ADR-020 sync 读路径全面经存储端口（Stage 7b）

- **状态**：已采纳
- **日期**：2026-12-08
- **背景**：ADR-013 之后不变量 7「sync 只经端口触存储」仍剩三处读路径直连 `MediaFileStore`：`StorageManagementViewModel.usableSpace()`；`SyncEngine` → `SyncDownloadPipeline` 的 `mediaFileStoreLazy` 直通（Stage 8 分段后管线内只剩一处从未参与任何分支的死读取）；`ScanStorageProbe` 的可选 `storagePort`（只用于卷恢复），探针本体直接读 `MediaFileStore.probeFinalized` 并把 `StorageAccessFailure` 映射成精确错误码。
- **决策**：
  1. `StorageManagementViewModel.usableSpace()` 改读 `storagePort.usableSpace(SyncVolumeTarget.INTERNAL)`；`Unavailable` 或 0 字节时显示占位符，不再显示字节数。
  2. 删除 `SyncDownloadPipeline` 的构造参数 `mediaFileStoreLazy` 及那处死读取。这是对 ADR-017「对外签名（构造参数）不变」的有意后续变更；`executeSyncLocked` 的九个参数不变，`NonCancellable` 仍为六处。
  3. `SyncStoragePort` 新增 ref 级成员 `probeFinalized(ref: StorageRef, expectedSize: Long): MediaProbeState`（不读 DB；卷不可用 → `IO_ERROR`；store 抛出的非取消异常在端口边界折叠为 `IO_ERROR`，仅 `CancellationException` 传播）；按 id 的同名成员改由它表达，对外结果不变。`ScanStorageProbe` 的 `storagePort` 改为必填，去掉 `Lazy<MediaFileStore>`；其 catch 保留 `Exception → STORAGE_IO_TRANSIENT` 作为不合规端口替身的 fail-closed 兜底。
- **取舍**：扫描期 store 异常不再映射为精确码（`STORAGE_UNAVAILABLE` / `STORAGE_IO_TRANSIENT` / `KEY_UNAVAILABLE`），而是与其它探测失败一样以 `IO_ERROR` → `STORAGE_ERROR` 中止 dryRun 并清空两份计划（E8 结果不变：绝不推导 `DELETE_LOCAL`）。换来的是探针零 store 依赖、端口契约不泄漏 store 的异常类型。用户在「拔卡后 dryRun」这类场景看到的文案因此更笼统。
- **结果**：新增 15 个单测（设置页可用空间 3、管线 2、端口与探针 9、按 id 探测共用守卫 1）；五条 arch 规则存量均为 0；detekt 基线只减不增（debug 712 → 708，单测 243 → 237）。
- **放弃的方案**：
  - 保留探针对 store 的直连、继续映射精确码——端口之外仍有一处 store 依赖，不变量 7 对扫描路径不成立。
  - 给端口加一个返回精确码的探针成员——把 `MediaFileStore` 的异常类型带进端口契约，所有实现与替身都要跟着认识它。
  - 为恪守 ADR-017 保留管线构造参数——为一个从未被读取的参数保留一条依赖边。
- **影响文件**：`settings/StorageManagementViewModel.kt`、`sync/SyncDownloadPipeline.kt`、`sync/SyncEngine.kt`、`sync/SyncStoragePort.kt`、`sync/DualVolumeSyncStoragePort.kt`、`sync/ScanStorageProbe.kt`、`app/src/test/java/cn/vectory/syncplayer/sync/LegacySyncStoragePort.kt` 及对应测试、`docs/specs/sync.md`
- **残余风险**：缩略图写路径仍直连 `MediaFileStore.writeThumb`（两个 extractor 的 `writeThumbRouted`），端口尚无写成员，迁移前不变量 7 对它不成立；本阶段没有设备冒烟（建议拔卡后做一次 dryRun、看一眼设置页可用空间）。
- **带出的问题**：待执行行在 `markRunning` 之后、管线 `try` 之前失败时会停留在 `RUNNING`（RunKey 路径只发布回执），另立项按缺陷五步法处理。

## ADR-021 环境债清偿：死偏好项停止声明、未用字符串删除、机械告警清零，security-crypto 1.1.0 留守

- **状态**：已采纳
- **日期**：2026-12-08
- **背景**：Stage 10 盘点出四类只增不减的环境债：`UserPreferencesRepository` 里五个早已无人读写的偏好项；44 个没有任何引用的字符串资源；主代码 37 条、测试代码 13 条机械编译告警（可空接收者、多余的 `!!` / 强转 / 无用表达式、缺少 opt-in）；以及 d0f5100 升到 `security-crypto 1.1.0` 后出现的弃用告警（Jetpack Security 库整体已在上游弃用，lint 的 `GradleDependency` 也没有更新的版本可报）。此前「留守 1.1.0」只写在 `docs/specs/conventions.md` 的残余风险里，没有决策记录。
- **决策**：
  1. **死偏好项只停止声明**：`long_press_speed`、`max_concurrent_downloads`、`connection_timeout`、`analyze_on_download`、`double_tap_action` 的键、Flow、getter/setter 与 `floatPreferencesKey` 导入一并删除，不加启动清理，也不写迁移代码。`Keys` 上方的注释列出这五个已退役的原始键名，并写明不得以不同类型复用同名键（类型不一致会在读取时抛异常）。
  2. **未用字符串按清单删除**，只删声明；只出现在注释里的名字保留在注释里。
  3. **机械编译告警在 `player` 包之外清零**，规则：可空接收者不得用 `?.` 把今天会执行的分支悄悄变成空操作——要么由上下文契约证明非空并用 `checkNotNull(x) { "诊断" }`，要么仅在空分支本来就是空操作时用 `?.`；缺少 opt-in 时用最窄的 `@OptIn`；多余的 `!!`、强转、无用表达式直接删。改动一律保持行为不变。
  4. **留守 `security-crypto 1.1.0`**：`EncryptedSharedPreferences` / `MasterKey` 仍是凭证与主密钥的唯一封装；三处生产声明与两个测试类加 `@Suppress("DEPRECATION")` 并写明理由。迁移到 Keystore 自管存储是单独的安全设计任务，不在本决策内。生产的 `@Deprecated syncComplete` 形状不动（见其 KDoc），读取它的两个测试类同样标注为有意为之。
  5. **lint 只清机械子集**：`EmptySuperCall`（删掉 `ViewModel` 里空的 `super.onCleared()`）、`UseKtx`（`SharedPreferences.edit { }`）、`AutoboxingStateCreation`。`ModifierParameter`、`SwitchIntDef`、`ConfigurationScreenWidthHeight`、`UsableSpace`、`OldTargetApi` 与各版本提示不在本次范围，也不改任何 lint 配置。
- **结果**：编译告警 主 37 → 14、测试 13 → 1，剩余全部在 `player/**`（随 player 包内的改动处理）；lint 问题 75 → 25，`UnusedResources` 44 → 0，`UseKtx` 5 → 3、`EmptySuperCall` 4 → 1、`AutoboxingStateCreation` 2 为 player 包残留；detekt debug 基线 701 → 694（删 8 条、re-key 1 条：`MediaVolumeRegistry.storageVolumeMeta` 去掉多余的 `open` 后签名变化），单测基线 237 不变；单测 148 套 / 1529 条 / 0 失败；`arch_check` 五条规则均为 0。
- **放弃的方案**：
  - 启动时清理残留的偏好键——为无人读取的键写一次迁移写入，没有收益；残留值会被 Preferences DataStore 忽略。
  - 把可空接收者一律改成 `?.`——告警消失了，但今天实际执行的分支变成空操作，是行为变更。
  - 现在替换 `security-crypto`——库被弃用不等于现有用法失效（minSdk 34 上 `EncryptedSharedPreferences` 正常工作），换存储方案要先设计密钥迁移，属于独立的安全任务。
  - 为过 lint 而加 `lint.xml` 忽略或 `@Suppress`——治标，告警对应的事实没有变。
- **影响文件**：`data/repository/UserPreferencesRepository.kt`、`app/src/main/res/values/strings.xml`、`sync/SyncSpaceChecker.kt`、`browser/SearchScreen.kt`、`crypto/{DecryptingFdCallback,MediaCryptoMaster}.kt`、`navigation/QueueNavigationCoordinator.kt`、`storage/MediaVolumeRegistry.kt`、`sync/SyncPreviewViewModel.kt`、`data/repository/SyncSourceRepository.kt`、`di/DatabaseModule.kt`、`MainActivity.kt`、`browser/{BrowserViewModel,SearchViewModel}.kt`、五个测试文件、`app/detekt-baseline-debug.xml`、`docs/specs/conventions.md`
- **残余风险**：`player/**` 里还有主代码 14 条、测试 1 条编译告警和 6 条机械 lint 问题，这次没有碰（当时另一个任务正在重构该包）；留守的 `security-crypto` 不会再有上游修复，设备或系统行为变化时需要重新评估。


## ADR-022 缩略图写入经存储端口（Stage 7c）

- **状态**：已采纳
- **日期**：2026-12-09
- **背景**：ADR-020 之后不变量 7「sync 只经端口触存储」只剩一条例外：`VideoMetadataExtractor` / `ImageMetadataExtractor` 的 `writeThumbRouted` 持有 `Lazy<MediaFileStore>` 并直接调用 `MediaFileStore.writeThumb`（外部已提交行走 `writeThumb(ref, bytes)`，其余走 by-id）。端口契约没有缩略图写成员。
- **决策**：
  1. `SyncStoragePort` 新增两个抽象成员 `writeThumb(id: Long, bytes: ByteArray)` 与 `writeThumb(ref: StorageRef, bytes: ByteArray)`，没有默认实现；`DualVolumeSyncStoragePort` 的实现是纯委托 `store.writeThumb(...)`——不捕获、不重试、不翻译、不记录路径。
  2. 两个 extractor 的构造参数 `Lazy<MediaFileStore>` 换成必填的 `storagePort: SyncStoragePort`（第九、第十个消费者）；`writeThumbRouted` 的行→ref 路由逐字保留（`videoRepository.getById`：`CancellationException` 重抛、其余异常按 null；外部卷 + `CTR_V2` + iv + generation 齐全 → ref，否则 by-id），只把调用目标从 store 换成端口。
  3. 大小上限校验（`CryptoScheme.THUMB_MAX_PLAIN`）与 tmp→原子 rename 两阶段提交只留在 `MediaFileStore.writeThumb`，端口层不复制、不弱化。
- **取舍**：端口成员沿用「异常原样传播」，没有像 `probeFinalized` 那样在端口边界折叠成结果类型。原因：缩略图写失败的既有语义就是「非致命 miss」——调用方已把 `IOException` 吞成 miss、`CancellationException` 继续传播，有单测钉住；折叠成结果类型会迫使两个调用方重写分支，且测试替身都要跟着认识新的结果类型。代价是端口的异常面孔取决于 store（`IOException` / `StorageAccessFailure`），调用方只能按「非取消即 miss」处理——它们本来就是这么做的。
- **结果**：sync 包内除端口实现（`sync_port_impl`）外不再引用 `MediaFileStore`；新增 `DualVolumeSyncStoragePortThumbWriteTest`（5 个：按 id / 按 ref 各恰好委托一次且实参为同一对象、失败原样重抛、取消原样传播）；两个 extractor 的既有单测改为对端口替身断言，断言条数与语义不变；两个不会走到写缩略图的测试替身（`SyncDownloadPipelineVolumeTest` 的 `FakeSyncStoragePort`、`VolumeSpaceReservationTest` 的 `StaticSpacePort`）以 `error(...)` 实现新成员，断言它们确实不会被调用。
- **放弃的方案**：
  - 把行→ref 路由下沉进端口（端口只收 id）——端口要读 `VideoRepository` 才能路由，两个 extractor 的路由差异（P1-11 的 datasetId 来源）得进契约；路由留在调用方改动更小。
  - 给端口成员加默认实现（`error(...)`）——ADR-013 已定「端口成员必填、无默认实现」，默认实现会让新消费者悄悄漏实现。
  - extractor 直接注入 `DualVolumeSyncStoragePort`——破坏「面向契约编程」，单测要构造真实实现。
- **影响文件**：`sync/SyncStoragePort.kt`、`sync/DualVolumeSyncStoragePort.kt`、`sync/VideoMetadataExtractor.kt`、`sync/ImageMetadataExtractor.kt`、`app/src/test/java/cn/vectory/syncplayer/sync/{ImageMetadataExtractorTest,VideoMetadataExtractorTest,LegacySyncStoragePort,SyncDownloadPipelineVolumeTest,VolumeSpaceReservationTest,DualVolumeSyncStoragePortThumbWriteTest}.kt`、`docs/specs/sync.md`、`docs/specs/storage-security.md`
- **残余风险**：没有设备冒烟（缩略图生成依赖真实 `ContentResolver` 与外部卷的加密写；建议插卡后触发一次元数据重建并确认缩略图可见）。ADR-020 的残余风险条目（缩略图写路径直连）到此关闭。

## ADR-023 RunKey 运行在管线接管前失败：清行，不回退成 PENDING

- **状态**：已采纳
- **日期**：2026-12-09
- **背景**：ADR-020 带出的问题。RunKey 路径 `consumeAndExecute(key)` 在管线返回后走 `finalize`、取消走 `cancelCleanup`，通用异常分支只发布回执。于是在 `markRunning` 之后、管线自身 `try` 之前（`prepareRun` 的关系读取、存储空间预检、预检失败分支的 `updateLastSync`）抛出非取消异常时，该关系的 `pending_sync_action` 行永久停留在 `RUNNING`；失败来得更早（行身份读取）时则停留在 `PENDING`。当时没有用户可见的症状：回执照常是 FAILED / PARTIAL_FAILED，预览页由回执驱动而不读这张表，服务在无任务后自行停止，下一次确认同一关系时 `replaceForRelation` 会替换旧行。但这是一次「已终结的运行留下未结清的行」的状态不一致，且引擎层留着一条无 RunKey 的重放路径：`consumePendingTaskLocked` 会把 `RUNNING` 行重置成 `PENDING` 并重新交出只含下载的计划（生产未接线，`SyncService` 的 `consumeAndExecute = { null to false }`）。
- **决策**：
  1. RunKey 运行的每种终态都结清本次运行接手的行：成功 / 失败走 `finalize`，取消与**任何非取消异常**走 `cancelCleanup`，顺序为清理 → 发布回执 → 上抛原始异常。行身份校验不通过时不动表里的行（它们不属于这次运行）。
  2. 失败后**不**把行回退成 `PENDING`：运行已不可重试——key 已出队、计划已被 `plan.consume` 消费、预览已移除——没有任何入口能再带着原始 RunKey 执行这些行。破坏性行绝不在没有 RunKey 的情况下执行；用户与其它失败一样，在预览页重新扫描并确认。
  3. legacy 关系路径（`consumeAndExecute(relationId: Long)`）不改：生产没有调用方，也没有用户可见缺陷的证据。
- **结果**：新增 `SyncEngineRunKeyFailureTest` 5 条用例，修复前 3 条失败（行残留为 `RUNNING`；`RUNNING` 与 `PENDING` 两种残留都会被无 RunKey 的关系路径重新交出），修复后 5 条通过；全量单测 149 套 / 1534 条 / 0 失败；`arch_check` 五条规则均为 0；detekt 与 lint 基线未动。
- **放弃的方案**：
  - 失败分支把行重置成 `PENDING`（复用 `resetRunningToPending`）——生产里没有任何入口会执行它，只是把残留从 `RUNNING` 换成 `PENDING`；在引擎层反而重新武装了无 RunKey 的重放路径。
  - 失败分支改调 `finalize(relationId, false)`——它让 DAO 异常上抛，会用「清行失败」替换原始异常，调用方拿到的不再是真实失败原因；`cancelCleanup` 在窄 `NonCancellable` 段里逐项吞 DAO 异常，原始异常照常上抛。
  - 把 `prepareRun` 挪进管线的 `try`——只覆盖 `prepareRun` 之内的失败，`markRunning` 之前的失败仍会留下 `PENDING` 行，而且属于管线重构，超出本缺陷的范围。
  - 顺手修「预检失败后 `updateLastSync` 抛异常，回执里的错误码变成 `UNKNOWN`」——先于本修复存在、与残留行无关，另立项。
- **影响文件**：`sync/SyncEngine.kt`、`docs/specs/sync.md`、`DECISIONS.md`、`app/src/test/java/cn/vectory/syncplayer/sync/SyncEngineRunKeyFailureTest.kt`
- **残余风险**：清理自身因 DB 故障失败时行仍可能残留；此时没有任何入口会执行它，只能靠下一次确认同一关系时的替换、删除关系（外键级联）或 `deleteAll` 清掉。`Error`（OOM、链接错误）不走任何分支，行同样会停留。预检失败后 `updateLastSync` 抛异常时回执错误码为 `UNKNOWN` 的问题未处理。

## ADR-024 终态 lastSync 快照写入是 best-effort，不改变运行结果

- **状态**：已采纳
- **日期**：2026-12-09
- **背景**：ADR-023 放弃项中「另立项」的缺陷。`SyncDownloadPipeline` 经 `SyncRelationRepository.updateLastSync`（单次 DAO 调用，无 try/catch）写 relation 的 `lastSync` 快照，五个调用点的保护程度不同（行号指 `main@f979546`）：

  | 调用点 | 行号 | 修复前的保护 | 写入抛异常时 |
  |---|---|---|---|
  | 预检 `VolumeResult.Insufficient` | 297-303 | 无 | 异常逃出 `executeSyncLocked`（`prepareRun` 在其 `try` 之外）；FAILED 进度不发布，`SyncEngine.consumeAndExecute` 的通用分支发布 `UNKNOWN` 回执，真实原因 `INSUFFICIENT_SPACE` 丢失 |
  | 预检 `VolumeResult.Unavailable` | 313-319 | 无 | 同上，`STORAGE_UNAVAILABLE`（或卷错误码）丢失 |
  | `Run.finishRun` | 428 | 无（在 `try` 内） | **全部成功**的运行落入 catch-all：`recordSyncFailure` + `runFailure = UNKNOWN`，返回 `false`，`clearOldLogs` 被跳过 |
  | `Run.finishFatal` | 483-491 | 无（在 `catch (e: Throwable)` 内） | 处理器自身抛出的异常逃出管线，同步日志不写 |
  | `Run.finishCancellation` | 448-460 | 已正确（`withContext(NonCancellable)`，原始 CE 胜出，其余异常忽略） | 范本 |

  快照的读者只有关系列表卡片与预览页的错误码回读（`SyncPreviewViewModel.readRunErrorCode`），没有任何同步决策依赖它；文件与条目行在写入之前已经提交。
- **决策**：`lastSync` 快照是**簿记**，不是结果的一部分。四个调用点改经 `recordOutcomeBestEffort`：写入抛出的非取消异常只经 `SyncSafeLog` 记安全日志（类名 / 码），运行结果不变——预检分支照常发布 FAILED 进度并返回 `false`、回执保留预检码；`finishRun` 照常 `clearOldLogs` 并返回 `!hadFailures`；`finishFatal` 照常写同步日志并返回 `false`。写入抛出的 `CancellationException` 原样传播（调用点都不在取消收尾中）。`finishCancellation` 不改。
- **结果**：新增 `SyncDownloadPipelineTerminalBookkeepingTest` 8 条用例，修复前 4 条失败（另 4 条 CE 优先用例修复前即通过，作回归锁）；三处既有测试的故障注入点从快照写入后移到其后仍受保护的 `clearOldLogs`（下游路径不变）；全量单测 151 套 / 1547 条 / 0 失败；`arch_check` 五条规则均为 0。
- **放弃的方案**：
  - 继续外抛——即本缺陷：已提交的成功运行被报成失败，预检码被 `UNKNOWN` 替换。
  - 重试——调用点都在终态（部分位于 `catch (e: Throwable)` 内），数据库故障时没有有界的重试预算，重试耗尽后仍需要同一个降级分支。
  - 当作结果的一部分（先写快照再提交文件）——把展示用的派生值变成数据提交的前置条件，数据库故障会连带阻断下载。
- **影响文件**：`sync/SyncDownloadPipeline.kt`、`app/src/test/java/cn/vectory/syncplayer/sync/{SyncDownloadPipelineTerminalBookkeepingTest,SyncEngineProgressTest,SyncOutcomePersistenceTest}.kt`、`docs/specs/sync.md`、`DECISIONS.md`
- **残余风险**：数据库故障时 relation 卡片的「上次同步」可能陈旧；预览页的错误码从同一快照回读，写入失败时该页只能显示通用失败文案（回执里仍是真实码）。管线 catch-all 内的 `recordSyncFailure` 与删除路径 `SyncDeleteExecutor` 里同类的未保护写入未在本 ADR 处理。

## ADR-025 失败处理分支内的簿记写入同样是 best-effort（关闭 ADR-024 残余项）

- **状态**：已采纳
- **日期**：2026-12-09
- **背景**：ADR-024 只把成功 / 预检 / 致命路径的四处 `lastSync` 快照写入改为 best-effort，并在残余风险里点名两处同类写入未处理（管线 catch-all 内的 `recordSyncFailure`、`SyncDeleteExecutor`）。实测修复前还有 6 处簿记调用无保护，会把已经定下的结果推翻（位置以 `main@f0ceaea` 为准）：

  | 簿记点 | 位置 | 写入抛 `Exception` 时 |
  |---|---|---|
  | 旧日志清理 `clearOldLogs` | 管线 `Run.finishRun`，成功 / 部分失败快照之后 | **全部成功**的运行落入 catch-all：快照改写为 FAILED + `UNKNOWN`，多一条 `SYNC`/`FAILED` 历史行，返回 `false` |
  | 失败处理器的快照 | 管线 `recordSyncFailure`、执行器通用失败分支（均在 `catch` 块内） | 异常逃出 `executeSyncLocked` / `executeDeleteRunLocked`：真实错误码丢失，引擎回执落成 `UNKNOWN`，同步日志不写 |
  | 失败处理器的历史行 | 管线 `recordSyncFailure`、`Run.finishFatal`；执行器通用失败分支（均在 `catch` 块内） | 同上（快照可能已写成 FAILED + 真实码，回执仍是 `UNKNOWN`） |

  这些写入都发生在结果定下之后（文件与条目行已提交，或失败原因已确定），没有任何同步决策依赖它们。注入 `IOException` 与 `SyncException` 两种故障，16 条红测全部复现。
- **决策**：ADR-024 的规则延伸到上表全部簿记点。`recordOutcomeBestEffort` 泛化为 `bestEffort(label) { … }`，成为管线全部终态簿记的唯一入口；执行器新增同语义的私有 `bestEffort`。ADR-024 的四个调用点与 `Run.finishFatal` 的快照写入只是机械地包进同一个 helper（仓库调用、日志标签 `lastSync bookkeeping` 不变）；`finishCancellation`、执行器取消分支与 `Throwable` 处理器原有的 best-effort 块逐字节不改。只吞 `Exception`：CE 原样传播（CE-first），`Error` 照常外抛或落入 `catch (e: Throwable)` 兜底分支。
- **放弃的方案**：
  - 保留 `recordOutcomeBestEffort`、另加一个 helper——`SyncDownloadPipeline` 已到 detekt `TooManyFunctions` 上限（11），再加一个函数即触发门禁。
  - 提高 `allowedFunctionsPerClass` 或加 `@Suppress`——门禁只应收紧。
  - 把新 helper 放进 companion object 或文件顶层、`recordOutcomeBestEffort` 只做转发（保住 ADR-024 调用点原文）——两种写法都实测 `:app:detektDebug` 失败：`TooGenericExceptionCaught` 基线按「文件$类$捕获名」豁免存量，新作用域里的 `catch (e: Exception)` 是新增违规，只能靠加基线或 `@Suppress` 通过。
- **后果**：正面——回执、进度终态与快照里的错误码一致且真实，全部成功的运行不再被簿记故障改判。代价——数据库故障时失败的同步日志行可能缺失，只在调试日志里留一条安全日志。不变量：失败处理器里的簿记失败绝不遮蔽本轮真正的错误码。
- **结果**：新增 `SyncDownloadPipelineFailureBookkeepingTest` 14 条、`SyncDeleteExecutorFailureBookkeepingTest` 8 条、`SyncEngineFailureBookkeepingTest` 2 条，修复前 16 条失败、8 条 CE 优先 / 基线用例修复前即通过；三处既有用例只挪故障注入点、锁定的契约不变——`unexpected failure after COMPLETED write keeps counters in terminal FAILED` 与 `unexpected error after completion writes FAILED with UNKNOWN code`（原名 `unexpected exception …`）的注入物由 `clearOldLogs` 抛 `RuntimeException` 改为抛 `OutOfMemoryError`（只吞 `Exception`，`Error` 仍落入 `catch (e: Throwable)` 兜底分支 `finishFatal`），`sync exception in catch-all persists its error code` 的注入点改到 lane 判定 `storagePort.isExternalVolume`（成功路径上不再有语句把 `Exception` 抛进 catch-all；失败先于成功快照，断言下标由 `outcomes[1]` 改为 `outcomes.single()`）；全量单测 154 套 / 1571 条 / 0 失败；`arch_check` 五条规则均为 0。
- **影响文件**：`sync/SyncDownloadPipeline.kt`、`sync/SyncDeleteExecutor.kt`、`app/src/test/java/cn/vectory/syncplayer/sync/{SyncDownloadPipelineFailureBookkeepingTest,SyncDeleteExecutorFailureBookkeepingTest,SyncEngineFailureBookkeepingTest,SyncEngineProgressTest,SyncOutcomePersistenceTest}.kt`、`docs/specs/sync.md`、`DECISIONS.md`
- **残余风险**：(1) 执行器成功 / 部分失败分支的快照与 `clearOldLogs`（同一个 `try`）在 `reviewCode == null` 时仍外抛：两端文件已删成功后若这两次写入失败，本轮仍会被通用失败分支改判为 FAILED + `UNKNOWN`（数据库持续故障时该分支自己的写入现在静默失败）。`git log -L` 显示这段保护由 d385c05 引入、只覆盖带 review code 的运行；建议后续拆成两次独立的 best-effort 调用并补红测。(2) 管线逐文件失败路径 `recordDownloadFailure` 的 `DOWNLOAD`/`FAILED` 审计行仍无保护：它抛异常会逃出 `downloadOne` 的失败处理分支，把一次单文件失败升级为整轮 catch-all 失败。(3) 以上两处均未在本 ADR 处理。

## ADR-026 player 编译告警清零：预取通道改用会话 Job 的子作用域启动，不加 Suppress

- **状态**：已采纳
- **日期**：2026-12-09
- **背景**：ADR-021 把告警清理限定在 `player/**` 之外，当时留下主代码 14 条、测试 1 条编译告警和 6 条机械 lint 问题。逐条来源：`player/preview/SeekPreviewEngine.kt` 13 处冗余 `!!`；`player/SeekPreviewExtractor.kt` 预取通道用已弃用的重载 `scope.launch(active) { … }`（以 `Job` 为第一个参数，弃用说明写明"将来升级为错误"）；`player/AuroraPlayerUi.kt` 两处 `mutableStateOf` 装箱原始类型（`AutoboxingStateCreation`）、两处 `Uri.parse`（`UseKtx`）；`player/PlayerViewModel.kt` 空的 `super.onCleared()`（`EmptySuperCall`）；`PlayerViewModelProgressScrubTest` 用已弃用的 8 参数 `Player.PositionInfo` 构造器。另有一条构建告警：`app/build.gradle.kts` 的 `-Xannotation-default-target=param-property` 在 Kotlin 2.4 已是默认值。
- **决策**：
  1. 预取通道改为 `val passScope = CoroutineScope(scope.coroutineContext + active); passScope.launch { … }`：保留调用方的调度器，通道仍是会话 Job（`active`）的子协程——`endSession` 的取消与等待照旧能收回在途通道。不用 `@Suppress("DEPRECATION")`：该重载将升级为错误级弃用，压制只是把问题推迟。
  2. 其余按机械规则处理：删冗余 `!!`；`mutableIntStateOf(0)` / `mutableFloatStateOf(…)`；`Uri.parse(x)` → `x.toUri()`；删除空的 `super.onCleared()`（保留其后的 `progressSaveChannel.close()`）；测试改用现行 9 参数构造器（已弃用的 8 参数版内部就是以 `MediaItem.EMPTY` 委托给它）。
  3. `di/StorageModule.kt` 的 `UseKtx` **保留**：该处需要 `commit()` 的 `Boolean` 结果，KTX 的 `edit(commit = true)` 返回 `Unit`，语义不同。
  4. 删除冗余的编译器参数（`9f9fdcd`）。
- **放弃的方案**：`@Suppress("DEPRECATION")`（见上）；把预取通道挂到独立作用域（`GlobalScope` 或模块级 scope）——通道必须随会话结束一起终止，独立作用域会让它泄漏到会话之外；直接提高 lint / 编译告警的豁免——门禁只收紧不放松。
- **后果**：`player/**` 编译告警主代码 14 → 0、测试 1 → 0；lint `UseKtx` 3 → 1（`StorageModule.kt:51` 有意保留）、`AutoboxingStateCreation` 2 → 0、`EmptySuperCall` 1 → 0；detekt 基线条数不变（debug 694 / unit test 237），未新增任何豁免。行为不变的保证来自 `SeekPreviewExtractorReleaseTest` 新增的 5 条钉子测试：`endSession` 收回在途通道；通道抛出会取消自己的会话 Job；预取解码失败只降级为一条日志；通道体运行在注入的调度器上；通道在体开始前被取消会释放通行门。竞态套件以 `--rerun-tasks` 连跑 3 遍（每遍 62 条）全绿。
- **结果**：提交 `0663867`（删冗余 `!!`）、`deed964`（机械 lint）、`81a3f85`（测试构造器）、`e55addf`（预取通道子作用域），均以 `9f9fdcd` 为基线变基后合入 `main`。
- **影响文件**：`player/preview/SeekPreviewEngine.kt`、`player/SeekPreviewExtractor.kt`、`player/AuroraPlayerUi.kt`、`player/PlayerViewModel.kt`、`app/src/test/java/cn/vectory/syncplayer/player/{SeekPreviewExtractorReleaseTest,PlayerViewModelProgressScrubTest}.kt`、`app/build.gradle.kts`、`docs/specs/conventions.md`
- **残余风险**：(1) 通道体自身抛出（双重故障）会取消会话 Job，本次会话内后续预取静默失效——既有行为，本次只钉住不修改，需要单独的设计决定（例如给通道挂 `SupervisorJob` 或在通道体内兜底）。(2) 预取通道没有真机验证，依据是单测与三遍重跑；`SMOKE_TESTS.md` 的拖动预览条目仍待下次真机冒烟。(3) coroutines-test 会把一次 `runTest` 期间未捕获的协程异常留到下一次 `runTest` 再抛出——"通道抛出"用例必须自己接住该异常，否则会串到相邻用例。

## ADR-027 结果定下之后的簿记写入全部 best-effort：删除成功分支、逐文件审计行与 pending 行结清（关闭 ADR-025 残余项）

- **状态**：已采纳
- **日期**：2026-12-09
- **背景**：ADR-025 在残余风险里留下两处同类写入（执行器成功 / 部分失败分支的簿记、管线逐文件失败路径的审计行），本次复查又发现第三处：引擎在运行结果定下之后结清 `pending_sync_action` 行的 `finalize`。逐处注入 `IOException("db")` 与 `SyncException` 两种故障复测，修复前三处都会推翻已经定下的结果（位置以 `main@7e8bca7` 为准）：

  | 簿记点 | 位置 | 写入抛 `Exception` 时 |
  |---|---|---|
  | 删除成功 / 部分失败分支的 `lastSync` 快照与 `clearOldLogs`（同一个 `try`） | `SyncDeleteExecutor.executeDeleteRunLocked`，结果已构建之后 | `reviewCode == null` 时异常外抛到通用失败分支：**两端全部删成功**的一轮被改判为 FAILED + `UNKNOWN`（实测 `BothEndsDeleteResult(SUCCESS, RunCounts(done=1, code=null))` 变成 `FAILED, UNKNOWN`，`updateLastSync` 先后收到 SUCCESS 与 FAILED/UNKNOWN 两个快照）。保护由 d385c05 引入，只覆盖带 review code 的运行 |
  | 逐文件失败路径的 `DOWNLOAD`/`FAILED` 审计行 | `SyncDownloadPipeline.recordDownloadFailure`，失败计数之后 | 异常逃出 `downloadOne` 的失败分支：该 lane 被终止、同 lane 其余文件不再处理，整轮落入 catch-all——实测 `RunCounts(done=1, failed=1)` 变成 `RunCounts(done=0, failed=1, notStarted=1, code=UNKNOWN)`；审计行抛 `SyncException` 时真实错误码被顶替成 `DATABASE_ERROR`，本该保留的 review code `SCAN_INCOMPLETE` 丢失 |
  | RunKey 运行结束后的 pending 行结清 `finalize` | `SyncEngine.consumeAndExecute(key)` 两处、relation-only drain 循环尾 | 异常落入外层 `catch (e: Exception)` 并原样上抛：**全部成功**的运行回执落成 PARTIAL_FAILED + `UNKNOWN`；review 结果的回执丢了 `reviewRequired`、码变 `UNKNOWN`；drain 的 `lastTask`/`lastSuccess` 被异常顶掉，行停在 RUNNING |

  三处写入都发生在结果定下之后（文件与条目行已提交、失败原因已确定或回执已构建），没有任何同步决策依赖它们。ADR-025 残余风险 (1)、(2) 至此关闭。
- **决策**：ADR-024 / ADR-025 的规则延伸到上表三处——结果定下之后的簿记写入只做 best-effort：CE 优先、只吞 `Exception`、不吞 `Error`。
  1. 执行器成功 / 部分失败分支：两次写入拆成互不依赖的 `bestEffort(LASTSYNC_BOOKKEEPING)` 与 `bestEffort("old-log pruning")`（标签与管线 `Run.finishRun` 一致），去掉 `reviewCode` 条件；返回值沿用此前已经构建好的 `allOk` / `outcome`，不重算。执行器新增常量 `LASTSYNC_BOOKKEEPING`，通用失败分支的标签字面量改为同一常量（文案不变）。
  2. 管线 `recordDownloadFailure`：只把 `DOWNLOAD`/`FAILED` 审计行包进既有的 `bestEffort("download history bookkeeping")`；计数、离线卷登记与 review code 更新的顺序不变，审计行之后的失败日志照常记录。不新增函数（`SyncDownloadPipeline` 已在 detekt `TooManyFunctions` 上限）。
  3. 引擎新增私有 `finalizeDecidedRun(relationId, success)`：`finalize` 抛 `Exception` 时只记一条安全日志（`SyncSafeLog.failure("pending-row finalize", …)`）并改走 `cancelCleanup`——与通用失败分支同一条路，行只清除、不复位为 PENDING——返回「行是否已结清」；CE 原样传播。`consumeAndExecute(key)` 的两处 `finalize` 改走它，回执与返回值不变。relation-only drain 以返回值作为循环条件，结清失败即停止：否则下一轮 `consumePendingTaskLocked` 的 `resetRunningToPending` 会把 RUNNING 行复位后再次取走，同一批动作被重复执行。`markRunning`（结果尚未产生）、`readExactRows` 校验与 `catch (e: CancellationException)` 分支不动。
- **放弃的方案**：
  - 保留 `reviewCode == null` 时外抛（d385c05 的写法）——结果已定且两端文件不可恢复，簿记失败没有任何可重试的东西；外抛只会把成功改判为 FAILED，而通用失败分支自己的写入在数据库故障时同样失败。
  - 执行器成功分支保留一个 `try`、只删条件——快照失败会连带跳过旧日志清理，与管线 `finishRun` 的两次独立调用不一致。
  - 把 `recordDownloadFailure` 整个函数体包进 `bestEffort`——计数与 review code 更新是这个文件结果的一部分，不是簿记；只有审计行是。
  - 让 `SyncPendingTaskManager.finalize` 自己吞异常、或只改 RunKey 路径——drain 需要知道行是否已结清才能决定是否继续循环，`lastTask`/`lastSuccess` 也必须保住；且「结果已定」是调用点的性质，不是 `finalize` 的。
  - `finalize` 失败后重试——DAO 故障期间的同步重试只会拖长已经结束的运行；残留行没有任何入口会执行（见 `docs/specs/sync.md` 待执行行的终态）。
- **后果**：正面——两端都删成功的删除不再被簿记故障改判；单文件失败保持为单文件失败，同 lane 的后续文件照常处理，review code 与真实错误码保留；全部成功的运行回执不再因清行故障落成 PARTIAL_FAILED + `UNKNOWN`。代价——数据库故障时同步日志可能缺一条 `DOWNLOAD`/`FAILED` 历史行、relation 卡片的「上次同步」可能陈旧、旧日志清理可能跳过，只在调试日志里留一条安全日志；pending 行在 `finalize` 与 `cancelCleanup` 都失败时可能残留为 RUNNING（与修复前相同，没有任何入口会执行它）。不变量不变：簿记失败绝不改判结果、绝不替换真实错误码、不吞 CE 与 `Error`。
- **结果**：新增 `SyncDeleteExecutorFailureBookkeepingTest` 5 条、`SyncDownloadPipelineFailureBookkeepingTest` 4 条、`SyncEngineFailureBookkeepingTest` 5 条，修复前 9 条失败（2 + 3 + 4），其余 5 条 CE 优先 / 钉子用例修复前即通过；全量单测 154 套 / 1590 条 / 0 失败；`arch_check` 五条规则均为 0；detekt 基线条数不变（debug 694 / unit test 237），未新增 `@Suppress`。提交 `9a95cae`（执行器成功分支）、`fb343e6`（逐文件审计行）、`659b368`（pending 行结清）。
- **影响文件**：`sync/SyncDeleteExecutor.kt`、`sync/SyncDownloadPipeline.kt`、`sync/SyncEngine.kt`、`app/src/test/java/cn/vectory/syncplayer/sync/{SyncDeleteExecutorFailureBookkeepingTest,SyncDownloadPipelineFailureBookkeepingTest,SyncEngineFailureBookkeepingTest}.kt`、`docs/specs/sync.md`、`DECISIONS.md`
- **残余风险**：(1) 执行器 `finally` 里 `client?.disconnect()` 的异常只在轮次带 review code 时被吞，其余情况（含两端全部删成功）替换本该返回的结果——与上文成功分支的保护同由 d385c05 引入。本次只调查、不改：两种生产客户端的 `disconnect()` 自己吞掉全部 `Exception`（SMB 记安全日志；SFTP 关通道失败仍断开 SSH，之后只传播 CE），这条路径对 `Exception` 不可达，只对 `Error` / CE 潜在。引擎级探针（桩 `disconnect()` 抛 `IllegalStateException`）实测两端删成功后异常外抛、返回值为 `null`；按 `SyncPreviewViewModel` 的 `catch (e: Throwable)` → `toErrorCode()` 读码，界面会报 FAILED + `UNKNOWN`（读码结论，未实测）。既有用例 `SyncRemovalIntentTest.postRenameFailureStopsTheBatchAndKeepsBothLocalRows` 只钉住带 review code 的分支。建议后续把 `finally` 收窄为 CE-first 的 best-effort（`Exception` 只记安全日志、不替换已定结果）。(2) 调用点审计（`sync/` 下 `syncLogRepository.log(`、`updateLastSync(`、`clearOldLogs(`、`pendingTaskManager.finalize(`、`cancelCleanup(`、`markRunning(` 的全部调用点）：结果定下之后的写入现已受保护，或位于各自带 CE-first 保护的路径（逐文件 `DOWNLOAD`/`SUCCESS` 审计行在条目行提交之后，探针实测它抛异常不改变结果；`DELETE_BOTH` / `DELETE_LOCAL` 审计行经 `logDeleteResult` / `logMirrorRemoval`）。两处例外不在本次允许修改的文件内，未改：`SyncRemoteScanner.dryRunLocked` 的 E8 失败分支里 `SCAN`/`FAILED` 历史行无保护——探针实测它抛 `IOException` 时异常逃出 `dryRunLocked`，真实的扫描错误码（`SCAN_INCOMPLETE`）丢失、预览页只能显示 `UNKNOWN`（列表已先行清空，E8 不受影响）；`SyncPreviewViewModel` 无变更扫描分支的 SUCCESS 快照无保护——探针实测它抛异常时一次无变更的扫描显示为 `ScanFailed(UNKNOWN)`。(3) `abandonPendingRun` 里的 `finalize` 属于清理路径（运行结果并未产生），调用方已有兜底，未改。

## ADR-028 收尾三处全部 best-effort：删除执行器 finally 的断开异常、扫描失败汇总行、预览页无动作快照（关闭 ADR-027 残余项）

- **状态**：已采纳
- **日期**：2026-12-09
- **背景**：ADR-027 残余风险 (1)、(2) 留下三处「结果已定、收尾写入却没有保护」的位点，本轮各配红测复测后补齐（位置以 `main@afc78b5` 为准）：

  | 位点 | 位置 | 修复前 |
  |---|---|---|
  | 执行器 `finally` 里的断开异常 | `SyncDeleteExecutor.executeDeleteRunLocked`，结果在 try/catch 里定下之后的收尾 | `catch (e: Exception)` 先 `cancellation?.let { throw it }`，再 `if (reviewCode == null) throw e`（d385c05 引入）：只有带 review code 的轮次记安全日志，其余轮次被断开异常替换。实测桩 `disconnect()` 抛 `IllegalStateException("transport")` 后，不带 review code 的全部成功、通用失败两种轮次都没有返回本该返回的结果，异常一路外抛到 `SyncEngine.executeConfirmedDelete` 的调用方（带 review code 的轮次修复前后都保留结果） |
  | 扫描器 E8 失败分支的 `SCAN`/`FAILED` 汇总行 | `SyncRemoteScanner.dryRunLocked`，清空两计划并发 FAILED 进度之后 | 无保护：汇总行抛 `IOException` / `SyncException` 时异常逃出 `dryRunLocked`，真实的扫描错误码（`SCAN_INCOMPLETE`）丢失，预览页只能显示 `UNKNOWN` |
  | 预览页无动作扫描的 SUCCESS 快照 | `SyncPreviewViewModel.scanPreview` 的 `plan.summary.isEmpty` 分支 | 无保护：`updateLastSync` 抛异常时落入外层 `catch (e: Exception)`，界面变成 `ScanFailed`，而「无动作」这一扫描结论早已定下 |

  三处的共同点：结果（删除结果 / 扫描失败 / 无动作）在写入之前已经定下，没有任何同步决策依赖这些写入。ADR-027 残余风险 (1)、(2) 至此关闭。
- **决策**：ADR-024 / ADR-025 / ADR-027 的规则延伸到 `finally` 里的清理与失败分支里的收尾写入——只做 best-effort：CE 优先原样传播、只吞 `Exception`、`Error` 照常外抛，绝不替换已定结果或真实错误码。
  1. 执行器 `finally`：`catch (e: Exception)` 收窄为纯 best-effort——保留 `cancellation?.let { throw it }`（本次运行自己的取消优先），删除 `if (reviewCode == null) throw e`，其余只记 `Log.w(TAG, SyncSafeLog.failure("DELETE_BOTH disconnect", e))`。`catch (e: CancellationException) { throw cancellation ?: e }` 不动。
  2. 扫描器：新增与执行器同形的私有 `bestEffort(label) { … }`，只包汇总行这一处写入。E8 顺序不变：清空两计划 → 发 FAILED 进度 → 记汇总行 → `scanError = wrapSyncException(e)`（无条件执行）。CONFIRMING 边界之前的 `flushScanLogs()` 参与产出扫描结果（flush 失败走 E8 是设计行为），不动。
  3. 预览页：只把无动作分支的 `updateLastSync` 包进 CE-first 的内联守卫（`DebugLogger.w(TAG, SyncSafeLog.failure("lastSync bookkeeping", e))`）。其后的代次检查、状态写入与外层两个 catch 的语义不动。

  **对 `Exception` 生产不可达及其依据**（只针对第 1 点）：`RemoteFileClient.disconnect()` 的两个生产实现自身吞掉全部 `Exception`——`SmbFileClient.disconnect()` 用 CE-first 的 `catch (e: Exception)` 记安全日志，`finally { cifsContext = null }`；`SftpFileClient.disconnect()` 在 `NonCancellable` 下分别守卫 `sftp?.close()` 与 `ssh?.disconnect()`，之后只重新抛出记录下来的 CE。所以执行器 `finally` 里能出来的只可能是 CE（关闭调用自身被取消）或 `Error`，两者本次都不吞。第 1 点因此**不改变任何生产行为**，只是让「已定结果不被清理失败替换」在执行器里自洽，并去掉对测试替身 / 未来客户端实现的隐患。第 2、3 点写的是数据库，生产可达（数据库故障时触发）。
- **放弃的方案**：
  - 保留「只在带 review code 时吞」（d385c05 的写法）——结果是否被断开异常替换取决于一个与结果无关的附带条件，而暴露面恰好是两端全部删成功的轮次。
  - `catch (Throwable)` 或连 `Error` 一起吞——违反「只吞 `Exception`、`Error` 照常外抛」。
  - 把 `disconnect()` 抛出的 CE 也记为簿记失败——CE 永远先传播；本次运行自己的取消与断开自身抛出的 CE 都必须照常外抛（各有钉子用例）。
  - 扫描器复用执行器的 `bestEffort`、或把它提成两个类共用的工具——为两个调用点引入一处跨文件依赖；预览页只有一处写入，抽 helper 同样没有收益。
  - 顺带改扫描器 `dryRunLocked` / `dryRunDeleteReviewLocked` 的 `finally { client?.disconnect() }`——与本决策第 1 点同类，但不在本轮三处之内，改它需要各自的红测与复核；记入残余风险 (1)，不在这里顺手扩大范围。（已由 ADR-029 关闭；之后 Sol 第 8 轮又把簿记抛出的取消纳入同一边界——扫描器 `fecf080`、执行器 `3748c6b`。）
- **后果**：正面——执行器里「已定结果不被清理失败替换」不再依赖 review code；扫描失败的汇总行写不进去时，真实的扫描错误码照常带回预览页；无动作扫描的 SUCCESS 快照写失败时界面仍是无变更。代价——数据库故障时同步日志可能缺一条扫描失败的汇总行、一次无变更的扫描不更新 relation 卡片的「上次同步」，只在调试日志里留一条安全日志。不变量不变：收尾 / 簿记失败绝不改判结果、绝不替换真实错误码、不吞 CE 与 `Error`；E8 顺序不变。
- **结果**：新增 12 条用例——`SyncDeleteExecutorFailureBookkeepingTest` 6 条、`SyncRemovalIntentTest` 1 条（引擎级）、`SyncRemoteScannerTest` 3 条、`SyncPreviewViewModelTest` 2 条；修复前 7 条失败（4 + 2 + 1），其余 5 条（4 条 CE / 取消优先钉子 + 1 条带 review code 的钉子）修复前即通过。全量单测 154 套 / 1602 条 / 0 失败；`arch_check` 五条规则均为 0；detekt 基线条数不变（debug 694 / unit test 237），未新增 `@Suppress`。提交 `1ec7e48`（执行器 finally）、`8130adc`（扫描失败汇总行）、`19d099c`（预览页无动作快照）。
- **影响文件**：`sync/SyncDeleteExecutor.kt`、`sync/SyncRemoteScanner.kt`、`sync/SyncPreviewViewModel.kt`、`app/src/test/java/cn/vectory/syncplayer/sync/{SyncDeleteExecutorFailureBookkeepingTest,SyncRemovalIntentTest,SyncRemoteScannerTest,SyncPreviewViewModelTest}.kt`、`docs/specs/sync.md`、`DECISIONS.md`
- **残余风险**：(1) 扫描器里同类的清理点没有改：`dryRunLocked` 与 `dryRunDeleteReviewLocked` 的 `finally { client?.disconnect() }` 没有守卫，`withCompleteRoot` 的 `finally` 对断开失败原样重抛（`throw cancellation ?: e`）。断开抛 `Exception` 时，前两处替换已经构建好的 `DryRunResult`（预览页显示 `ScanFailed` + `UNKNOWN`），后一处被 `SyncEngine.removeMirrorCopies` 接住：剩余条目全部记为 held、错误码改成 `UNKNOWN`。依据同上，对 `Exception` 生产不可达；以上后果都是读码结论，本轮没有做探针与红测，留待下一轮按同一套做法处理。(2) 第 1 点的不可达性来自对两个生产客户端的读码：`RemoteFileClient.disconnect()`「不得抛 `Exception`」的契约没有写进接口文档，也没有测试枚举全部实现来守住。将来新增一个会抛的客户端时，现在的行为是只记一条安全日志（符合本决策），但「不改变生产行为」这句话届时不再成立。(3) `abandonPendingRun` 里的 `finalize` 仍属于清理路径（运行结果并未产生），调用方兜底未改（沿自 ADR-027 残余风险 (3)）。

## ADR-029 扫描器收尾断开全部 best-effort：干跑与镜像清理的 finally 不再替换已定结果（关闭 ADR-028 残余风险 (1)）

- **状态**：已采纳
- **日期**：2026-12-09
- **背景**：ADR-028 残余风险 (1) 记下的三处清理点，本轮各配红测复测（位置以 `main@ccd9a0b` 为准；桩 `disconnect()` 抛 `IllegalStateException("transport")`）：

  | 位点 | 位置 | 修复前（实测） |
  |---|---|---|
  | 干跑 `finally` 里的断开异常 | `SyncRemoteScanner.dryRunLocked`，`DryRunResult` 在 try/catch 里定下之后的收尾 | 裸调用 `client?.disconnect()`：成功的扫描与 E8 失败分支都一样，断开异常逃出 `dryRunLocked`，替换已经构建好的 `DryRunResult`——两个计划丢失，失败扫描的真实错误码（实测 `AUTHENTICATION_FAILED`）丢失 |
  | 回收站清理计划扫描 `finally` 里的断开异常 | `SyncRemoteScanner.dryRunDeleteReviewLocked`，同上 | 同上：成功与失败两种分支的 `DryRunResult` 都被断开异常替换 |
  | 完整远端根扫描 `finally` 里的断开异常 | `SyncRemoteScanner.withCompleteRoot`，块结果 / 块异常定下之后的收尾 | `catch (e: Exception) { throw cancellation ?: e }`：未取消的运行把断开异常原样外抛，块结果丢失；被 `SyncEngine.removeMirrorCopies` 的兜底接住后回执的错误码改成 `UNKNOWN`（实测：单条目的全部成功回执从 `code = null` 变成 `UNKNOWN`，已移除的条目照常计数，尚未处理的条目记为 held） |

  三处的共同点同 ADR-028：干跑结果 / 块结果在进入 `finally` 之前已经定下，没有任何同步决策依赖断开是否成功。另有一处取消语义上的缺口：两处干跑在「扫描已被取消、断开又抛普通异常」时，断开异常同样替换本次运行的 `CancellationException`（实测 `CancellationException("stop")` 被 `IllegalStateException("transport")` 顶掉）。ADR-028 残余风险 (1) 至此关闭。
- **决策**：ADR-028 的规则延伸到扫描器的三处收尾断开——新增私有 `suspend fun disconnectQuietly(client: RemoteFileClient?, label: String, cancellation: CancellationException? = null)`（`suspend`，因为 `RemoteFileClient.disconnect()` 自身是 suspend；守卫与执行器 `finally` 同形），三处 `finally` 改为调用它：

  1. `dryRunLocked`：`finally { disconnectQuietly(client, "SCAN disconnect") }`；`dryRunDeleteReviewLocked`：`finally { disconnectQuietly(client, "DELETE_REVIEW disconnect") }`。两处 try/catch 主体一行不改；`client` 的可空性与「`connect` 失败后仍然尝试断开」的现状不变（`client` 为 null 时什么都不做，与原 `client?.disconnect()` 相同）。
  2. `withCompleteRoot`：`finally { disconnectQuietly(client, "MIRROR_REMOVAL disconnect", cancellation) }`——保留 `throw cancellation ?: e`（本次运行自己的取消优先）与只吞 `Exception`，普通断开异常从「原样外抛」改为只记安全日志。
  3. CE 语义不变：断开自身抛出的 `CancellationException` 原样传播（不吞、不记日志）；`Error` 照常外抛；E8 顺序不变。

  两处干跑不传 `cancellation`（它们的 catch 直接重抛 CE，没有记录本次运行的取消）：扫描已被取消、断开又抛普通异常时，断开异常只记一条安全日志，随后 try 块里的 `CancellationException` 继续传播——结果同样是取消，只是多一条 `… disconnect failed` 日志；`withCompleteRoot` 在这种情况下保持原样，不记日志。

  **对 `Exception` 生产不可达及其依据**（同 ADR-028）：`RemoteFileClient.disconnect()` 的两个生产实现自身吞掉全部 `Exception`——`SmbFileClient.disconnect()` 在 `NonCancellable` 下用 CE-first 的 `catch (e: Exception)` 记安全日志，`finally { cifsContext = null }`；`SftpFileClient.disconnect()` 在 `NonCancellable` 下分别守卫 `sftp?.close()` 与 `ssh?.disconnect()`，之后只重新抛出记录下来的 CE。所以三处 `finally` 里能出来的只可能是 CE 或 `Error`，两者都不吞。本决策**不改变任何生产行为**，只是让「已定结果不被清理失败替换」在扫描器里自洽，并去掉对测试替身 / 未来客户端实现的隐患。至此 `app/src/main` 里 `RemoteFileClient.disconnect()` 的全部调用点（扫描器 1 处、执行器 1 处、下载管线 3 处、关系编辑页 2 处）都带 CE-first 守卫。
- **放弃的方案**：
  - 让客户端实现保证不抛——两个生产实现已经这么做了，但「不得抛 `Exception`」只是实现细节，没有类型或测试的约束（ADR-028 残余风险 (2)）；测试替身与将来的新客户端仍可能抛，调用方的收尾不该依赖它。
  - 在接口上声明 throws——Kotlin 没有受检异常，KDoc 上的声明不产生任何约束；即便声明了，`finally` 里外抛的后果（替换已定结果）也不是调用方想要的。
  - 把断开挪出 `finally`——断开必须在每条路径上执行（成功、E8 失败、取消、`connect` 失败），挪出去要么漏路径，要么在每个调用方重复 try/finally；问题不在 `finally` 本身，而在 `finally` 里的异常会顶掉已经定下的结果。
  - 复用扫描器已有的 `bestEffort(label) { … }`——形状几乎相同，但它不接收「本次运行的取消」：`withCompleteRoot` 在「运行已取消、断开抛 CE」时必须保持「本次运行的取消优先」（`throw cancellation ?: e`），`bestEffort` 做不到；给它加参数又会动到已有的调用点。
  - 把 `disconnectQuietly` 提成扫描器与执行器共用的工具——为三处调用引入一处跨文件依赖，执行器那处不在本轮范围内（同 ADR-028 的取舍）。
  - `catch (Throwable)` 或连 `Error` 一起吞——违反「只吞 `Exception`、`Error` 照常外抛」。
  - 把断开抛出的 CE 也记为收尾失败——CE 永远先传播，不进日志。
- **后果**：正面——扫描器里「已定结果不被收尾断开替换」自洽：干跑的两个计划与真实的扫描错误码、`withCompleteRoot` 的块结果（以及引擎镜像清理的回执）不再被断开异常顶掉。代价——没有新增的用户可见代价（对 `Exception` 生产不可达，不改变任何生产行为）；测试替身 / 未来客户端抛 `Exception` 时，调试日志里多一条安全日志。不变量不变：收尾 / 簿记失败绝不改判结果、绝不替换真实错误码、不吞 CE 与 `Error`；E8 顺序不变。
- **结果**：新增 12 条用例——`SyncRemoteScannerDisconnectTest` 11 条（干跑 4、回收站清理计划扫描 4、`withCompleteRoot` 3；单独成类是因为 `SyncRemoteScannerTest` 已贴着 detekt `LargeClass` 的上限）、`SyncEngineFailureBookkeepingTest` 1 条（引擎级：`consumeAndExecute` 的全部成功回执在镜像清理收尾断开失败后仍是 `SUCCESS` + `RunCounts(done = 1)`，错误码不是 `UNKNOWN`、不记 held）。修复前 8 条失败（扫描器 7 + 引擎 1），其余 4 条 CE / 取消优先钉子修复前即通过。全量单测 155 套 / 1616 条 / 0 失败；`arch_check` 五条规则存量均为 0；detekt 基线条数不变（debug 694 / unit test 237），未新增 `@Suppress`。提交 `81d4244`（扫描器 finally 与两条测试类；本文档随后提交）。
- **影响文件**：`sync/SyncRemoteScanner.kt`、`app/src/test/java/cn/vectory/syncplayer/sync/{SyncRemoteScannerDisconnectTest,SyncEngineFailureBookkeepingTest}.kt`、`docs/specs/sync.md`、`DECISIONS.md`
- **残余风险**：(1) 沿自 ADR-028 残余风险 (2)：`RemoteFileClient.disconnect()`「不得抛 `Exception`」的契约没有写进接口文档，也没有测试枚举全部实现来守住；新增一个会抛的客户端时，现在的行为是只记一条安全日志（符合本决策），但「不改变生产行为」届时不再成立。(2) 两处干跑在「已取消 + 断开抛普通异常」时会多记一条 `SCAN` / `DELETE_REVIEW disconnect failed` 安全日志（`withCompleteRoot` 不记），且断开自身抛 CE 时传播的是断开的 CE 而非本次运行的 CE——当时为不动 try/catch 主体而保持。**已关闭**（Sol 第 8 轮，`fecf080`）：两处干跑把扫描体与 E8 簿记抛出的取消记入同一边界并传给收尾断开，本次运行的取消优先；取消之后的断开失败不再记日志（与 `withCompleteRoot` 一致）。(3) `abandonPendingRun` 里的 `finalize` 仍属于清理路径（运行结果并未产生），调用方兜底未改（沿自 ADR-027 / ADR-028 残余风险 (3)）。

## ADR-030 缩略图路由 fail-closed 与 by-id 写入的大小上限和两阶段提交

- **状态**：已采纳
- **日期**：2026-12-09
- **背景**：Sol 第 7 轮审阅指出缩略图写入的两个问题（位置以 `main@ccd9a0b` 为准）：

  | 问题 | 位置 | 修复前 |
  |---|---|---|
  | 缩略图路由不是 fail-closed | `sync/ImageMetadataExtractor.kt`、`sync/VideoMetadataExtractor.kt` 的 `writeThumbRouted(id, bytes)` | `videoRepository.getById(id)` 的普通异常被折成 `null`；只有「外部卷 + `CTR_V2` + iv + generation 齐全」走 `writeThumb(ref, bytes)`，其余一切（行取不到、行已删、外部卷未提交 / 列缺失、内部行）都走 `writeThumb(id, bytes)`——它写的是**内部明文**路径 `thumbs/<id>`。于是外部卷条目在行查询瞬时失败或元数据不完整时，缩略图以明文落进内部存储 |
  | by-id 写入缺少文档已承诺的大小上限与两阶段写 | `storage/MediaFileStore.kt` 的 `writeThumb(id, bytes)` | 直接 `FileOutputStream` 写最终路径：无大小上限、无 tmp→rename，写入中途失败会留下截断的缩略图。而 `SyncStoragePort.writeThumb(id, …)` 的 KDoc、`docs/specs/storage-security.md` 与 ADR-022 决策 3 都写的是「大小上限校验与 tmp→rename 两阶段提交都在 `MediaFileStore.writeThumb` 内」；只有按 ref 的重载做到了 |

  修复前的明文缩略图没有任何读方：`MediaContentProvider.openThumb` 只对内部卷行打开 `thumbFile(id)`，外部卷行一律按 ref 读加密缩略图——所以它只是一个明文孤儿文件，不是越权披露。

  **调用时机**（读码结论）：生产里触发元数据提取的只有两条路径——下载管线的 `finishDownload`（传输、finalize、CAS 提交都成功之后才调用 `extractMetadata`）与元数据重建页（只遍历 `probeRemoval == EXISTS` 且元数据列缺失的行，并在 `storageOperationMutex` 下重读行）。两条路径下 PENDING / 未提交行都到不了 `writeThumbRouted`，「未提交行回退到 by-id」在实际流程里不可达；**行查询瞬时失败**则是真实可达的故障模式。本决策对两者一视同仁（防御性）。
- **决策**：
  1. **路由 fail-closed 三态**（两个 extractor 的 `writeThumbRouted` 逐字同构）：行取不到——查询抛普通异常或返回 `null`——记一条安全日志并返回，不写；行在外部卷：`CTR_V2` + iv + generation 齐全 ⇒ 按 ref 写，否则 ⇒ 记安全日志并返回；行在内部卷 ⇒ by-id。按 ref 写失败对外是 `StorageAccessFailure(IO_TRANSIENT)`（cause 为 store 抛出的 `IOException`，含 rename 未发生；Sol 第 9 轮 MINOR 补记）。安全日志是 `SyncSafeLog.thumbRouteUnavailable(id, reason, e)`，只含行 id、原因枚举（`ROW_UNREADABLE` / `ROW_MISSING` / `METADATA_INCOMPLETE`）与异常类名，不含路径 / 文件名 / 底层 message。**收紧（Sol 第 8 轮，`a841342`）**：明文分支只认确切的 `volumeId == VolumeIds.INTERNAL && storageFormat == PLAIN`（与 `RemovalContract` 的行分类同一口径）；未知卷 ID、内部卷但非 PLAIN 等其余组合记 `ROUTE_MISMATCH` 后不写——此前「行存在且不是外部卷」一律被当作内部卷，异常卷 ID 也会落进内部明文路径。行查询处的 `CancellationException` 先放行、原样传播。
  2. **by-id 写入补齐大小上限与两阶段写**：`MediaFileStore` 新增两个私有函数——`requireThumbSize(plain)`（`require(plain.size <= CryptoScheme.THUMB_MAX_PLAIN)`）与 `writeThumbTo(volume, rel, bytes)`（写 `rel.tmp` → `atomicRename` 到 `rel`），两个 `writeThumb` 重载共用这一段落盘实现。by-id 重载经内部卷 `FileVolume(VolumeIds.INTERNAL, root)` 写 `MediaPaths.thumbRelPath(id)`，与 `thumbFile(id)` 同根、同相对路径，**最终路径逐字节不变**，读方（`thumbFile` / `thumbUri` / `checkThumbExistence` / `deleteThumb`）不动。
  3. **按 ref 的重载只做提取方法**：`requireThumbSize` 仍是 `storageIo { … }` 的第一条语句，异常分类、校验顺序（先于 `requireVolume`）与加密分支都不变。
  4. **上限按明文计**：`requireThumbSize` 校验的是调用方交来的缩略图明文，CTR_V2 的密文（明文 + 29 字节的头 / nonce / tag）不参与比较——与 `CryptoScheme.encryptThumb` 内置的那条校验同值，基线接受的缩略图修复后不会被拒绝。
  5. **路由决策留在调用方**：`SyncStoragePort.writeThumb` 的两个重载仍是纯转发、异常原样传播；`MediaFileStore` 不知道行→ref 的对应关系。by-id 重载的异常不分类：超限抛 `IllegalArgumentException`，打开 / 写入失败抛 `IOException`。
  6. **对现有磁盘上的缩略图不做迁移**：`thumbs/<id>` 与外部卷加密缩略图的路径、格式、读方都不变；历史上已经落盘的明文孤儿不清理（见残余风险 (1)）。
- **放弃的方案**：
  - 保留 by-id 兜底（「拿不到行就当内部卷」）——这正是问题本身：它把「不知道归属」当成「归属内部卷」。缩略图可再生，不写的代价只是这一轮缺一张缩略图。
  - 让端口返回结果类型（已写 / 未路由），把行→ref 的判断挪进 `SyncStoragePort`——路由要读的是媒体库行（`volumeId` / `storageFormat` / iv / generation`），而两个 extractor 本来就注入了 `videoRepository`；给端口加结果类型要改接口和全部测试替身，换来的只是把同一个三分支挪个位置，还破坏「端口成员是纯转发」这条不变量。调用方对「不写」也没有第二种处理（记日志后返回），`Unit` 就是最小契约。
  - 直接删掉 by-id 重载——内部卷缩略图的读方都按 id 找，by-id 是与它们成对的写入口；删掉它要连带改读方与全部内部卷调用点，超出本轮范围。
  - 内部卷也构造 `StorageRef(format = PLAIN)` 去走按 ref 的重载——最终路径确实相同，但按 ref 的重载会先 `requireVolume`（卷未登记即 `VOLUME_UNAVAILABLE`）并把异常经 `storageIo` 归类成 `StorageAccessFailure`，by-id「异常原样传播」的契约会变，还给一条明文写入加上它不需要的卷注册表依赖。
  - 把大小上限校验放进 `writeThumbTo`、按落盘字节计——CTR_V2 下会按密文计，明文在 (1 MiB − 29, 1 MiB] 的缩略图会从「基线接受」变成「拒绝」。
- **后果**：正面——外部卷的内容不再有任何路径以明文落进内部存储；by-id 写入中途失败时既有缩略图保持原样，不再出现截断文件；文档与代码一致。代价——(a) 行查询瞬时失败 / 行被并发删除 / 外部卷行元数据不全时，该条目这一轮没有缩略图（修复前会写出一个错位或明文的文件）；(b) 内部卷缩略图超过 1 MiB 时不再写出，而是抛 `IllegalArgumentException`，两个 extractor 都把它当作既有的「缩略图写入失败」：图片是提取失败（与 `IOException` 同一路径），视频是局部 best-effort miss（元数据列照常提交），管线调用点只记一条安全日志。按代码估算正常缩略图触不到上限：两边都先缩到 ≤ 640px 再以 JPEG q90 编码，远小于 1 MiB；可能触顶的只有视频在 `getScaledFrameAtTime` 返回 null 后回退整帧的那条路（读码估算，未实测，见残余风险 (3)）。
- **结果**：路由部分新增 17 条用例——`ImageMetadataExtractorTest` 7 条、`VideoMetadataExtractorTest` 9 条、`SyncSafeLogTest` 1 条；修复前 12 条失败（每个 extractor 的 6 条「不写」），另 4 条（外部已提交 ⇒ 恰好一次 by-ref、内部卷 ⇒ 恰好一次 by-id、行查询的 CE 原样传播 ×2）修复前即通过，钉住既有行为；改写 `VideoMetadataExtractorTest.scaled frame null falls back to getFrameAtTime and still writes thumb`（原先把行 stub 成 `null` 并期望 by-id 写入，改为内部卷行）。提交 `d00224f`。by-id 写入部分新增 10 条用例——`MediaFileStoreTest` 4 条（落在 `thumbFile` 且无 tmp 残留、覆盖既有缩略图、写入失败时 final 不变、超限先于任何磁盘写入被拒）、`MediaFileStoreRefTest` 4 条（by-ref 的 3 条同款行为钉子 + 1 条「上限按明文计」）、两个 extractor 各 1 条（by-id 抛 `IllegalArgumentException` 按既有非致命路径处理）；修复前 2 条失败（超限被拒、写入失败时 final 不变），其余 8 条是行为钉子（修复前即通过）；变异验证：把上限校验改成按密文计时 `thumbViaRefCapCountsPlaintextNotCiphertext` 失败。全量单测 154 套 / 1632 条 / 0 失败（基线 `ccd9a0b` 实测 154 套 / 1604 条，本决策的两个提交合计新增 27 条）；`arch_check` 五条规则均为 0；detekt 基线 diff 为空，未新增 `@Suppress`。提交 `af059a2`。
- **影响文件**：`sync/ImageMetadataExtractor.kt`、`sync/VideoMetadataExtractor.kt`、`sync/SyncSafeLog.kt`、`sync/SyncStoragePort.kt`、`storage/MediaFileStore.kt`、`storage/MediaPaths.kt`、`app/src/test/java/cn/vectory/syncplayer/sync/{ImageMetadataExtractorTest,VideoMetadataExtractorTest,SyncSafeLogTest}.kt`、`app/src/test/java/cn/vectory/syncplayer/storage/{MediaFileStoreTest,MediaFileStoreRefTest}.kt`、`docs/specs/sync.md`、`docs/specs/storage-security.md`、`DECISIONS.md`
- **残余风险**：(1) 修复前已经落盘的明文孤儿缩略图（外部卷行的 `thumbs/<id>`）没有清理：没有索引能定位它们，要清理得把 `thumbs/` 目录清单与媒体库行做一次关联；它们不会被读到（`openThumb` 只对内部卷行打开 by-id 路径），删除行时是否顺带删掉 `thumbs/<id>` **未验证**。(2) 被 fail-closed 跳过的条目（行查询瞬时失败）不会自动补图：重建页只把元数据列缺失的行列为待重建，缩略图缺失但元数据列齐全的行不在列表里（读码结论）；是否还有别的补图入口**未验证**。(3) 内部卷视频在 `getScaledFrameAtTime` 返回 null 的回退路径上，若整帧 JPEG（q90）超过 1 MiB，修复前写出超限缩略图、修复后不写——与外部卷的基线行为一致，但相对内部卷是行为变化；真实片源是否会触发**未实测**。(4) ~~`writeThumbTo` 忽略 `atomicRename` 的返回值~~——已关闭（Sol 第 8 轮，`ba1d734`）：rename 未发生时尽力删 tmp 并抛 `IOException`（固定文案，不含路径），by-ref 入口经既有 `storageIo` 归为 `StorageAccessFailure(IO_TRANSIENT)`；外部卷上 rename 未发生可能是持久性故障却被归为瞬态——缩略图目前没有重试方，将来加缩略图重试时需重新审视。(5) tmp 路径按 id 固定（`thumbs/<id>.tmp`），同一个 id 的两次并发写入会共用它。管线的元数据提取在配置锁之外、各 lane 并发，但每个 action 对应不同的行 id，tmp 路径互不相同；重建页全程持有 `storageOperationMutex`。同一个 id 的并发写入只可能来自跨入口重叠（管线与重建页同时处理同一行）；两条生产入口共用 `SyncEngine.storageOperationMutex`——`executeSync` 与 drain 路径都在锁内跑完各 lane 才释放，`MetadataRebuildViewModel` 的两个入口也在这把锁内——因此同一行不会被两边同时处理（读码结论）。(6) detekt 单测基线里有两条 `UnusedImport` 条目（`MediaFileStoreTest.kt` 的 `java.io.IOException`、`MediaFileStoreRefTest.kt` 的 `CryptoScheme`）因本轮新用例用到了这两个 import 而过期，基线文件不许手改，未动；同文件旧债 `SwallowedException`（`AccessDeniedException`）不在本轮范围。

## ADR-031 收尾断开不得遮蔽在飞的 Error 与簿记取消：扫描器与删除执行器统一为「在飞异常合流」

- **状态**：已采纳
- **日期**：2026-12-09
- **背景**：Sol 第 8、9 轮审阅连续指出同一类缺口（位置以 `main@4c2b937` 为准）：
  1. 扫描体 / E8 簿记抛出的 `Error` 没被记为在飞——`finally` 里断开抛出的 CE 成为唯一外抛的异常（`dryRunLocked`、`dryRunDeleteReviewLocked`、`withCompleteRoot` 三处同形）。
  2. 执行器两个失败处理器里的 `FAILED` 进度发布不在任何取消捕获边界内——发布器的注入时钟抛 CE 时，断开的 CE 顶替它；兜底分支 / 成功分支的簿记抛出 `Error` 同样没被记下；运行已取消 + 断开抛 `Error` 时执行器把 `Error` 吞掉（`throw cancellation ?: e`）。
  3. 先到者优先：运行已取消后 E8 簿记再抛 CE，第 8 轮的修复让后者顶替了原始取消。
- **决策**：
  1. **在飞异常（primary）**：本次运行自己的 `CancellationException`，或运行体 / 簿记 / 失败处理抛出的 `Error`、`CancellationException`。普通异常不算——失败分支会接住它并定下结果。
  2. **合流规则**（两处私有 `survivorOf(primary, later)` 逐字同构）：`later` 是 `Error` 而 `primary` 不是 ⇒ `later` 接任、原 primary 挂为它的 suppressed；其余先到者优先——`primary` 继续传播、`later` 挂 suppressed（两个都是 `Error` 时较早的胜出）；同一实例不做自我抑制。
  3. **收尾断开**：`primary` 为空 ⇒ 行为不变（断开的 CE 原样传播、普通异常只记一条安全日志、`Error` 外抛）；`primary` 非空 ⇒ 断开抛出的任何异常都挂为它的 suppressed、不另记日志，逃出函数的仍是合流后的那一个。
  4. **实现取舍**：扫描体改为先跑进 `Result`（`runCatching`）、逃出的异常在同一位置原样交还给原有的 `catch (CancellationException)` / `catch (Exception)` 分支——不为记下 `Error` 而把 200 余行扫描体（含 6 行基线内的超宽行）整体缩进；detekt `TooGenericExceptionCaught` 不允许新增 `catch (Error)` / `catch (Throwable)`，所以用 `runCatching` 收集后立即重抛，捕获与重抛之间没有任何挂起点。执行器用局部 `publishTerminal()` / `bookkeeping()` 把进度发布与簿记纳入同一边界；兜底分支把 `Error` 转成 FAILED 结果后清空 `primary`（结果已定，它不再在飞）。
  5. **不共用 helper**：`survivorOf` / `isInFlight` 在扫描器与执行器各有一份私有副本（取舍同 ADR-029：两处收尾互不依赖，共用要把私有函数提升为包级 API 并补一轮契约测试）。
  6. **范围外**（读码评估，未改、未加测试）：`SyncDownloadPipeline.kt:148/652/726` 断开时失败已被接住并定了结果，没有可被替换的在飞异常；`SyncRelationEditViewModel.kt:318/395` 唯一在飞的是 launch 自己的取消，被替换后不可观测。
- **放弃的方案**：
  - 在 `finally` 前新增 `catch (e: Error) { primary = e; throw e }`——最小 diff，但触发 detekt `TooGenericExceptionCaught`，要么新增 `@Suppress` 要么动基线。
  - 提出一个包级 `CleanupDisconnect` helper 统一五处断开——管线与关系编辑页没有可被替换的在飞异常，改它们写不出红测。
  - 断开的 `Error` 也只挂为 suppressed（primary 无条件优先）——`Error` 不再外抛，违背「`Error` 照常外抛」，且与修复前「运行已取消 + 断开抛 `Error`」的既有行为相反。
- **后果**：正面——收尾断开在任何组合下都不再遮蔽正在传播的异常；E8 顺序、失败分支的返回值、无在飞异常时的日志条数不变。代价——(a) 扫描体多一层 `runCatching`，要读到 `outcome.getOrThrow()` 才能看到原有的 try/catch 全貌；(b) 有异常在飞时断开失败只出现在该异常的 suppressed 里，没有单独的安全日志（`Error` 会随顶层日志带出；CE 的 suppressed 无人打印）；(c) 执行器「运行已取消 + 断开抛 `Error`」由吞 `Error` 变为 `Error` 外抛、原始取消挂 suppressed。
- **结果**：新增 `SyncRemoteScannerDisconnectErrorTest` 10 条（修复前 9 条失败）、`SyncDeleteExecutorInFlightExceptionTest` 11 条（修复前 9 条失败，见下方勘误），成功快照回归用例补 `coVerify(exactly = 1) { client.disconnect() }`；提交 `a0d9e89`、`3cbb274`、`96ad2e0`、`f40051a`；门禁 157 套件 / 1680 条 / 0 失败（此前为 155 / 1659）。
- **影响文件**：`sync/SyncRemoteScanner.kt`、`sync/SyncDeleteExecutor.kt`、`sync/SyncStoragePort.kt`（KDoc）、`docs/specs/sync.md`、`docs/specs/storage-security.md`、`app/src/test/java/cn/vectory/syncplayer/sync/{SyncRemoteScannerDisconnectErrorTest,SyncDeleteExecutorInFlightExceptionTest,SyncDeleteExecutorFailureBookkeepingTest}.kt`。
- **残余风险**：(1) `runCatching` 写法只靠注释约束「捕获后立即重抛」；将来有人在捕获之后、重抛之前插入挂起调用，就会在已取消协程里继续执行，没有测试能守住。(2) 管线与关系编辑页的断开点没有新增测试，「没有可被替换的在飞异常」是读码结论。(3) 执行器「运行已取消 + 断开抛 `Error`」修复前吞 `Error` 的行为没有单独的旧代码红测，由合流断言覆盖。(4) 未做设备冒烟（`SMOKE_TESTS.md`），只有 JVM 单测。
- **勘误与范围更正（2026-12-09，Sol 第 10 轮审阅 + Astra 设计）**：
  1. 事实更正：`4c03d2c` 的执行器兜底只捕获 `CancellationException` 与 `Exception`，断开抛出的 `Error` 本就外抛；`3cbb274` 新增的是把原始取消保留在 `suppressed` 里（背景 2 末句与残余风险 (3) 里「吞 `Error`」的表述不准确）。旧代码红测数更正为扫描器 9/10、执行器 9/11。
  2. 决策 1 的「在飞异常」范围过窄：把在飞限定为取消与 `Error` 不够——失败处理器（FAILED 发布、历史行、快照、诊断）自己抛出的普通异常同样会逃逸并顶替原始失败（Sol 第 10 轮 MAJOR 1、2）。正确的规则：**primary 是「若省略本次收尾，调用方本来会收到的异常」；失败处理器正常返回才算异常已转成结果**；处理器抛普通异常 ⇒ 保留原失败并把新异常挂为 suppressed；处理器抛取消 ⇒ 中止转换；任何一方是 `Error` ⇒ 最早的 `Error` 胜出。
  3. 决策 5（不共用 helper）与决策 6（范围外）被推翻：共用收尾边界 `sync/CleanupBoundary.kt`（`handling` / `finish` / `withCleanup`）已落地；决策 6 的「管线与关系编辑页没有可被替换的在飞异常」是读码结论，Sol 第 10 轮用组合测试证伪（下载 lane `finally` 的 `close()` 可吞掉前一次断开的 `Error`；关系编辑页两个 `finally` 吞 `Error`）。
  4. 当前覆盖范围：扫描器 `dryRunLocked` / `dryRunDeleteReviewLocked` / `withCompleteRoot` 已迁入共用边界（`194aac6`、`856a633`、`96596ae`、`c26361f`；`CleanupBoundaryTest` 逐格覆盖 80 种异常组合）。**尚未迁入**：删除执行器的 `finally` 与兜底、下载 lane 收尾、两个重连点、`SyncRelationEditViewModel` 的两个 launch——四处是已知残余风险，待办与修复设计见 `todo.md` §8、`docs/analysis/20261209-cleanup-boundary-design.md`。批次 1 合入前只有主代理审查与全量门禁，没有 Sol 独立审阅。
  5. 行为变化：扫描失败后 FAILED 发布自身失败时，逃出扫描入口的异常由「发布异常」改为「原 `SyncException`」（发布异常与断开异常依次挂在 suppressed），调用方读到的仍是真实扫描错误码；有异常在飞时断开失败不再单独写 WARN（只出现在 suppressed 里）。
  6. 取舍：为不改写 detekt 基线里按文本匹配的 6 条超宽行，`dryRunLocked` / `dryRunDeleteReviewLocked` 的 lambda 体保持原缩进（没有相对 `withCleanup` 再缩进一级），待超宽行重构时一并重排。
- **正式补记（2026-12-10，收尾断开第 2–4 批落地后；只追加，不改写上文）**：决策 1–6 与勘误 2–4 记录的是批次 1 之前与之中的判断，下面把其中已被推翻或改写的部分写成正式规则。规范正文在 `docs/specs/sync.md`「收尾断开规则」（共同规则与各站点段），跨层摘要是 `ARCHITECTURE.md` 不变量 14；本补记只记取舍，与规格不一致时以规格为准。
  1. **primary（取代决策 1，承接勘误 2）**：primary 是逃出整个入口（主体与它的失败处理分支）的异常，不限于取消与 `Error`。进入 catch 只表示开始处理；处理器正常返回或交回带码的失败结果之后，原异常才在相应边界被消费，不再在飞。被失败处理分支成功转成结果的失败不在飞。
  2. **合流规则（取代决策 2）**：分两段。① 处理器尚未完成时，必需终态发布或诊断的失败与原失败合流：最早的 `Error` 优先接任，原失败连同它已有的 suppressed 挂为它的 suppressed；原运行自己的取消保留，从处理块逃出的普通失败挂在它下面；处理器抛出的取消中止普通业务失败的转换并接任，原失败挂在它下面；其余保留原异常，后来者按发生顺序追加 suppressed。② 进入收尾后，断开与逃出整个入口的异常再次合流：唯有最早的 `Error` 可接任，其余保留 primary、收尾异常按序追加 suppressed、不另记断开日志。「同一实例不做自我抑制」只比较单次合流的两个对象：不跨合流去重，不检测 suppressed 环，调用方不得让两个异常互相 suppressed。取消快照自身的普通写失败不参与①：删除执行器吞掉它（快照的取消挂在原始取消之下、原取消保留，`Error` 接任）；下载的 `finishCancellation` 不在 `handling` 里、另有策略（快照的取消重抛原始取消，普通失败吞掉，`Error` 从管线入口的取消 catch 块里逃出，不经 `finishFatal`）。
  3. **没有 primary 时（修正决策 3 的「行为不变」）**：收尾自身的取消与 `Error` 独立传播；普通断开 / 关闭失败尝试一次安全 WARN，保留已定结果以 WARN 分支正常返回为条件——日志后端再抛取消 / `Error` 时它照常逃出并携带关闭失败。
  4. **实现（取代决策 4 的 `Result` 写法与决策 5，承接勘误 6）**：扫描体不再「先跑进 `Result`」，而是 `CleanupBoundary.withCleanup` 的 lambda；两份私有 `survivorOf` / `isInFlight` 删除，改为共用 `sync/CleanupBoundary.kt`（`internal object`，`handling` / `finish` / `withCleanup`），各站点只接线、不持有私有的合流实现。决策 5 的代价（共用要把私有函数提升为跨文件共用并补契约测试）已经付出：`CleanupBoundaryTest` 逐格覆盖异常组合。
  5. **覆盖范围（取代决策 6 与勘误 4 的「尚未迁入」）**：扫描器 `dryRunLocked` / `dryRunDeleteReviewLocked` / `withCompleteRoot`（批次 1，`194aac6..c26361f`）；删除执行器的三个失败分支与外圈断开（`d7a6a4a`）；下载 lane 的出口关闭与失败丢弃（`fb89df1`）与两个重连点（`906aa87`）；关系编辑页的两个 launch（`0fa9758`）。决策 6 的「管线与关系编辑页没有可被替换的在飞异常」不成立（见勘误 3）。
  6. **第 2–4 批新增的取舍**（设计 [`docs/analysis/20261209-cleanup-boundary-design.md`](docs/analysis/20261209-cleanup-boundary-design.md)，规则见 `docs/specs/sync.md` 下载 lane 段）：
     - 逐文件动作交上的取消在 lane 出口关闭开始之前就取消 worker scope，出口再对最终胜出的取消补发一次（幂等）；留到出口才取消，会留出关闭等待期间兄弟 lane 照常提交的窗口。
     - lane 的失败处理分支整体在 `handling(e)` 内、正常返回之后才丢弃 client；丢弃前先解除 lane 对该实例的所有权，否则丢弃的 `Error` 会被出口关闭的取消顶成取消。
     - lane 的四处收尾调用一经开始就在 `NonCancellable` 里做完（取舍见 ADR-032）。
     - 重连断开的登记簿按引用身份比较；两处判活（每次 `client.connect` 之前、`downloadOne()` 正常返回之后）。
     - SFTP 半建连：`connect` 以任何异常退出（含 `Error`）时，对已取得的未发布句柄在 `ioDispatcher` 上尝试一次断开。
  7. **审阅与证据**：批次 1 经 Sol 第 5、6 轮（`4ec6cfb` / `d883631` 之后 APPROVE）；第 2–4 批经 Sol 第 7–11 轮与 Astra 建议（`b2fe739`）修订，报告在 `docs/reviews/2026-12-10-sol-r7/` 至 `-r11/`。合入 `main` 的修复与固化提交：`5ad3062`、`6fdfe0b`、`f8e8405`、`77b6e47`、`29ab3f7`、`6bcc891`、`2a21725`、`bd75cfc`、`166dfff`。回归用例（`main` @ `6bf1a30`）：`CleanupBoundaryTest` 80、`CleanupBoundaryEdgeTest` 13、扫描器四套 74、`SyncDeleteExecutorCleanupBoundaryTest` 9、`SyncDeleteExecutorInFlightExceptionTest` 11、`SyncEngineDeleteFallbackTest` 2、`SyncDownloadPipelineCleanupTest` 21、`SyncDownloadPipelineClientReleaseTest` 11、`SyncDownloadPipelineOwnershipTest` 1、SFTP 建连清理两套 29、`SyncRelationEditViewModelCleanupBoundaryTest` 8；全量门禁 171 套件 / 1889 条 / 0 失败。
  8. **残余风险与未验证项**：(1) 设备冒烟未做，证据全部来自 JVM 单测与替身；(2) 真实 SSH 句柄的物理回收、SMB 已认证 CIFS context 的物理回收（主动关闭已做，见 ADR-034）未验证；(3) `CleanupBoundary` 的胜者选择不跨合流去重、不检测 suppressed 环；(4) 挂起式 close 永不返回时 lane 出口一直等待（ADR-032 已采纳的代价）；(5) 扫描体 lambda 未相对 `withCleanup` 再缩进一级（`todo.md` §8 R9）；(6) 扫描失败结果「在处理块内构造」没有可注入的失败点，暂无测试钉住。

### ADR-031 补记的适用范围

2026-12-11 据第 12 轮复核追加。采用共用边界是为了保住失败转换的原因、删除回执的计数和关闭时的异常顺序。2026-12-10 补记记录落地时的判断，以下限定该补记中的四处措辞。

- 第 1 条的“消费”指 handling 实际向调用方交回结果。以 CE 进入时，即使处理块正常结束，仍重抛原 CE。第 3 条的“正常返回”包括 WARN 后端抛普通异常后放弃该条记录。阶段选择及各站点的静默快照见[收尾断开规则](docs/specs/sync.md#收尾断开规则)。
- 第 6 条选择先摘下会话，是为了避免对该次丢弃再做出口 close。丢弃 Error 被后来的 close CE 遮蔽是迁移前缺少出口合流时的复现。会话回交后的释放义务、取消和致命入口的交付条件见[下载 lane 与入口终态](docs/specs/sync.md#下载-lane-与入口终态)。
- 第 8 条的 SMB 清字段限于 connect 的 CE、SyncException 和其他 Exception 三个 catch 对 cifsContext 的赋值。Error 越过这些分支。失败握手的局部认证 context 缺少主动关闭，实际回收继续由 [R10](todo.md) 验证。SFTP 句柄的物理释放仍缺设备证据。[适配器的半建连](docs/specs/sync.md#适配器的半建连)

2026-12-11 追加。上段「失败握手的局部认证 context 缺少主动关闭」自 [ADR-034](#adr-034-smb-适配器对未发布的-cifs-context-采用与-sftp-相同的半建连释放) 起不再成立：主动关闭已做，物理回收仍未验证，由 [R10](todo.md) 跟踪。

2026-12-11 更正（审阅第 1 轮，只追加）。上段的「主动关闭已做」应读作「已接入一次 `close()` 尝试」：适配器只保证尝试一次，摘 hook、关闭传输池与断开能否执行到以库的正常执行为条件，negotiate 阶段遗留 socket 的 fd 是否回收未验证；物理结果以规格[适配器的半建连](docs/specs/sync.md#适配器的半建连)为限。

2026-12-11 追加。收尾断开的唯一执行规格入口为[收尾断开规则](docs/specs/sync.md#收尾断开规则)。共同规则与各站点在此定义异常选择、结果交付及簿记条件。规格速查、流程图、组件与簿记表、架构图及 ADR 索引只列入口、阶段、职责与指针。跨层不变量保留安全义务，设计正文保留理由与带输入的验证依据，修订索引按提交记录当时事实。现行行为的审阅以规则段及其对应实现为准。

### ADR-031 扫描体 lambda 缩进的重排

2026-12-11 据 `todo.md` §8 R9 追加。只改格式，不改行为。上文决策 4 与勘误 6 记下的「扫描体不整体缩进」到此结束，原文保留不动。

- **缩进**：`dryRunLocked` / `dryRunDeleteReviewLocked` 传给 `CleanupBoundary.withCleanup` 的 lambda 体相对调用语句再缩进一级，体内部的 `try / catch` 整块随之右移（`dryRunLocked` 的 lambda 带标签 `scan@{ … }`）。`dryRunDeleteReviewLocked` 的调用在函数自己的 `try` 之内，lambda 体多出 8 列，收尾的 `}.also { planReturned = true }` 随 `return` 语句停在第 12 列。函数签名、参数和外层 `finally` 的缩进不变。
- **超宽行**：改前 6 行超过 120 列。`dryRunLocked` 3 行：SCANNING 发布、CONFIRMING 发布、`rowEvidence.add(…)`；`dryRunDeleteReviewLocked` 3 行：入口的 `?: return DryRunResult(…)` 守卫、SCANNING 发布、CONFIRMING 发布。缩进加深后 `deleteAuthorizations.add(…)` 也越界。7 行都在调用括号处断行，没有提取局部变量，没有加尾逗号。改后全文件最长 120 列。
- **不变项**：Kotlin 词法器给出的代码 token 序列（类型与文本，不含空白、注释、行号）改前改后相同（3064 个）；注释只删掉 `dryRunLocked` 上方说明旧缩进取舍的末句。测试没有增删改。
- **基线**：只删除本文件 5 条已无对应行的 `MaxLineLength` 条目（`?:`、SCANNING、CONFIRMING、`rowEvidence.add(…)`、FAILED 的单行写法），没有新增条目，`detekt.yml` 未动。决策 4 的「6 行」是行数：两处 SCANNING、两处 CONFIRMING 文本相同，各共用一条基线；FAILED 的单行写法在改前的代码里就已没有对应行（两处 FAILED 发布早已各占 4 行）。
- **后果**：正式补记第 8 条残余风险 (5) 关闭。本文件另有 5 条基线条目在改前的代码里就已没有对应告警（`NestedBlockDepth` 2、`ReturnCount` 2、`ThrowingExceptionFromFinally` 1），没有动。提交 `1e69035`，证据见[开发报告](docs/reviews/2026-12-11-r9-scan-indent/01-dev-report.md)；扫描器四套用例仍为 74 条，门禁 171 套件 / 1892 条 / 0 失败。
2026-12-11 据 `todo.md` §8 R13 追加（删除执行器）。只改格式，不改行为。上文「本文件另有 5 条基线条目在改前的代码里就已没有对应告警……没有动」记录的是 R9 当时的状态，到此结束，原文保留不动。

- **缩进**：`SyncDeleteExecutor.executeDeleteRunLocked` 传给 `CleanupBoundary.withCleanup` 的带标签 lambda（`run@{ … }`）体相对调用语句再缩进一级，体内部的 `try / catch / finally` 整块右移 4 列；lambda 收尾的 `}` 与 `return` 语句对齐，与本小节的扫描器规则相同。函数上方说明旧缩进取舍的末句（「执行体很长，带标签的 lambda 与 try 保持原缩进，不为包住它而整体改行。」）一并删除。
- **超宽行**：改前本文件没有超过 120 列的行。缩进加深后 `removeSyncLocalCopy(…)` 的调用有 1 行越界（121 列），在调用括号处断成 6 行，每个实参一行；没有提取局部变量，没有加尾逗号。
- **不变项**：代码 token 序列（类型与文本，不含空白、注释、行号）改前改后相同（2541 个）；注释 token 少 1 个，就是删掉的那一句。测试没有增删改，门禁 184 套件 / 1996 条 / 0 失败，与基线相同。
- **基线**：删除 `SyncRemoteScanner.kt` 5 条在改前就不抑制任何告警的条目（`NestedBlockDepth` 2、`ReturnCount` 2、`ThrowingExceptionFromFinally` 1），`app/detekt-baseline-debug.xml` 从 685 条减到 680 条。证据：换成空基线重跑 `:app:detektDebug`，该文件报出 17 条告警，没有一条属于这三种规则。没有新增条目，执行器的条目一条未动，`config/detekt/detekt.yml` 未动。
- **提交**：`5bd4227`（缩进，只改 `sync/SyncDeleteExecutor.kt`）、`56ac5df`（基线）。行号漂移清单与词法器比对见[开发报告](docs/reviews/2026-12-11-r13-executor-indent/01-dev-report.md)。

## ADR-032 下载 lane 的客户端收尾一经开始就在 NonCancellable 里做完

- **状态**：已采纳
- **日期**：2026-12-10
- **背景**：Sol 第 7、8 轮对收尾断开第 2–4 批的审阅（位置以 `main@6bcc891` 为准）：
  1. 第 7 轮 MAJOR 4 的修复（`5ad3062`）让 lane 在出口关闭开始之前就取消 worker scope，于是出口关闭开始时 Job 可能已被取消。
  2. lane 出口先摘下对客户端的所有权再 `close()`；`RemoteFileClient` 允许挂起的 close / disconnect 没有约定实现必须屏蔽取消。会挂起的实现在已取消 Job 的第一个挂起点抛 CE，挂起之后的释放执行不到，而所有权已摘下、不会再有关闭尝试——连接泄漏。
  3. 失败丢弃断开与两个重连点的断开同样可能在已取消的 Job 下运行（协程已取消、底层调用才以普通异常收场）。
  4. 不带屏蔽时，挂起点交出的 CE 副本（cause 为工作 CE）会被出口的 `CleanupBoundary.withCleanup` 追加到工作 CE 的 suppressed，形成 cause / suppressed 环。
- **决策**：
  1. lane 对客户端的四处收尾调用（出口关闭、失败丢弃断开、`connectWithRetry` 的重连断开、下载重试前的重连断开）一经开始就必须做完：经文件级私有的 `releaseClient` 在 `withContext(NonCancellable)` 里执行（同一调度器、不派发）。
  2. 收尾自己抛出的异常（普通异常、CE、`Error`）在保护区外以**同一对象**重抛，仍交给 `CleanupBoundary` 合流；ADR-031 的合流规则与出口对最终胜出 CE 的取消（幂等）都不变。
  3. 约束落在调用方（管线）而不是接口：`RemoteFileClient` 的实现不必自己屏蔽取消；两个生产适配器的 `disconnect()` 本就用 `ioDispatcher + NonCancellable`，行为不变。
- **放弃的方案**：
  - 把「不可取消」写进 `RemoteFileClient` 的接口契约——接口已经允许挂起，逐个实现补屏蔽要改两个适配器，并且无法用管线测试钉住；调用方屏蔽一次覆盖四处。
  - 在已取消的 Job 下先检查取消再关闭——取消之后的关闭恰恰是必须执行的，这个检查只会把泄漏变成确定行为。
  - 一步 `withContext(NonCancellable) { release() }`、在块内直接抛——异常要作为协程的异常完成跨过 `withContext` 边界回到调用方，栈恢复（断言开启的 JVM，单元测试默认如此）会把它复制成另一个对象，按身份的合流与断言都会失效；`runCatching` 让完成值是普通结果、重抛发生在调用方的栈帧里。
  - 在 `CleanupBoundary` 里做 suppressed 环检测——环的来源是 CE 副本，去掉来源比给通用 helper 加全图遍历更小；调用方不得构造互相 suppressed 的输入（见修复设计 §8）。
- **后果**：正面——已取消的 lane 也能释放客户端，异常图不再成环。代价——(a) 收尾不可取消，也就不可打断：挂起式 close 若永不返回，lane 出口会一直等待（与迁移前在未取消 Job 下等待 close 的风险相同）；(b) helper 放在文件级而不是类成员——作为成员时类函数数到 12，detekt `TooManyFunctions`（上限 11）失败；(c) E5 重连点没有「协程已取消 + 普通异常」的测试形态（`Attempt.writeAndCommitAttempt` 的失败分支先 `delay` 退避，已取消的 lane 在那里就抛 CE、走不到断开），已有用例覆盖的是取消落在断开开始之后、首次挂起之前。
- **结果**：新增 `SyncDownloadPipelineClientReleaseTest` 6 条（修复前 6 条全部失败：释放计数 0 / `cycle through CancellationException`）；提交 `073914c`（合入 `main` 为 `6bcc891`）；`main` 合入门禁 169 套件 / 1866 条 / 0 失败（此前为 167 / 1844，含同轮的 `29ab3f7`）。
- **影响文件**：`sync/SyncDownloadPipeline.kt`、`app/src/test/java/cn/vectory/syncplayer/sync/SyncDownloadPipelineClientReleaseTest.kt`、`docs/specs/sync.md`、`ARCHITECTURE.md`、`docs/analysis/20261209-cleanup-boundary-design.md`。
- **时序澄清（2026-12-10，Sol 第 9 轮 MINOR 3 + Astra 建议 `b2fe739`；只追加，不改写上文）**：背景 3 所说的「已取消的 Job」有两种来路——失败丢弃和建连重试可由已取消后交回的普通失败直接触发断开。E5 的下载失败先退避，在退避期间已交付的取消会跳过断开；通过退避后，断开期间仍可能收到取消。决策 1 的屏蔽只保护已经开始的释放，不保证断开之后的建连重试 / 下一文件一定被取消跳过；下一轮产品代码为此在 `connectWithRetry` 的每次 `client.connect` 之前、`Lane.consume` 的 `downloadOne()` 正常返回之后各加一次判活，规格见 `docs/specs/sync.md`「收尾断开规则」下载 lane 段。ADR-031 的正式补记（`todo.md` §8 R6）待 Sol 复审清零后另行安排，届时指向 `docs/specs/sync.md`「收尾断开规则」的共同规则与当前覆盖站点。

### ADR-032 退避的交付窗口

2026-12-11 追加。后果 (c) 中“走不到断开”限于 E5 的 delay 实际交付 CE 的路径。delay 正常返回后，在发起断开之前或断开期间仍可能收到取消。保护已开始的释放可以让会话完成所有权交接，恢复业务还需检查原 Job。2a21725 已在每次 client.connect 之前和 downloadOne 正常返回之后实现这两处检查。上一段所列 ADR-031 正式补记已于 6ca87eb 追加。窗口、调用顺序与入口结果见[下载 lane 与入口终态](docs/specs/sync.md#下载-lane-与入口终态)。

## ADR-033 浏览排序只有一个定义：平铺与目录模式共用全序比较器，DAO 不再按浏览模式排序

- **状态**：已采纳
- **日期**：2026-12-10
- **背景**：Sol 审阅（`docs/reviews/2026-12-10-sol-image-sort/01-image-sort-review.md`，位置以 `main@29ab3f7` 为准）指出同一批文件在两种浏览模式下按时长 / 大小排序的相对顺序不同：
  1. 平铺模式把时长 / 大小排序交给 SQL（`VideoItemDao.getFlatItemsFiltered` 的 `ORDER BY CASE WHEN :sortCol = …`，没有次级键）：并列项沿用物理行序（≈入库先后），重建媒体库会换位；`NULL` 在升序里排最前。
  2. 目录模式在 `BrowseItemBuilder` 里用 Kotlin 排：缺失值经 `?: 0L` 并入数值 `0`（`0` 是真实数值），并列项沿用 DAO 的 `NOCASE` 名称序。
  3. 「图片还是视频」两处判定不同：平铺的 SQL 过滤读落库的 `mediaType`，目录模式按扩展名（落库值由写入时的文件名分类得到，两处是两份规则；现有库里是否已有不一致的行没有设备数据）；平铺模式也没有「其他文件 → 图片 → 视频」分组。
- **决策**（1–4 为用户已定的 D1 / D2 与实现默认值，5–7 为实现取舍）：
  1. **排序只有一个定义**：浏览顺序只由 `browser/BrowseItemBuilder.kt` 决定，两种模式共用同一份全序比较器（`nameThenPathThenId` + 按轴选择的 `mediaComparator`）；DAO 查询不再承担排序契约。
  2. **D1 分组**：平铺模式也按「其他文件 → 图片 → 视频」分组，分组位置不随排序方向变化；其他文件固定自然升序（实现默认值——D1 只规定分组与组间位置，没有规定组内方向；见残余风险 (6)）。
  3. **D2 标签**：「按时长排序」的标签不改（`strings.xml` 不动），图片按拍摄时间（`dateTaken`）排、视频按 `duration` 排；大小轴两模式都比 `fileSize`。
  4. **默认值**：(a) 缺失值最小——升序在最前、降序在最后，`0` 与负值是真实数值（升序：缺失 < 负 < 0 < 正）；(b) 数值轴（时长 / 大小）的并列项在两个方向都按自然文件名升序，再按 `relativePath`、再按 `id`；(c) 文件名轴的降序是升序的严格反转；(d) 图片 / 视频的判定两模式都按扩展名。
  5. **并列次级键的取舍**：数值轴的并列项在两个方向都按名称升序——沿用目录模式修复前的可观察行为，并保证数值降序时名称不被倒置；只有文件名轴做严格反转（该轴上名称就是主键）。目录模式的 `distinctBy { relativePath }` 保留的是排序后的第一行，同一 `relativePath` 的重复行在两个方向下可能保留不同的 `id`，去重后的路径序列也可能不同（如 `a@1, a@2, b@3`：升序为 a, b，降序为 b, a；既有行为，未改）。
  6. **`sortCol` 与 DAO 的 `CASE` 排序一并移除**：`VideoItemDao.getFlatItemsFiltered` / `VideoRepository.getFlatItemsFiltered` 去掉 `sortCol` 参数，查询以 `ORDER BY relativePath, id` 结尾——只保证结果确定，KDoc 写明不是排序契约。理由：排序归 builder 之后 SQL 排序是死代码，留着就是第二份会再次漂移的定义；保留为「预排序」则 SQL 端多排一次、builder 再排一次，白付代价；只补注释不删代码则约束只存在于注释里，没有测试守得住。
  7. **比较器约束**：主键先比（`compareValues`），自然序比较器只在并列时使用；降序用交换参数实现，不做取反（对可能返回任意负整数的 `Comparable` 取反会溢出；`Long.compareTo` 在本 JDK 上只返回 -1 / 0 / 1，取反在本域是等价变异，见复审报告 §4）。不改 Room schema（仍为 v6），不动 `sync/`、`strings.xml` 与 Compose UI。
- **放弃的方案**：
  - 保留 SQL 排序、只补「不是排序契约」的注释——改动最小，但两份定义并存，漂移没有任何机制阻止。
  - SQL 排序保留为「预排序」——多付一次排序，结果仍由 builder 决定。
  - 数值降序 = 升序的严格反转——并列项的名称被倒置，与目录模式修复前的行为相反。
  - 修 `mediaType` 的落库值而不改判定规则——范围在 `sync/` 扫描管线之外，且 SQL 与 Kotlin 仍是两份规则。
- **后果**：正面——顺序是条目集合的函数，与物理行序、入库先后无关；重建（主键重排）只影响文件名与路径都并列的行，以及目录去重保留的那一行。两模式同一分组、同一份比较器（行集合不同，适用范围见 `docs/specs/conventions.md` 的「Browse 排序约定」）。行为变化——(a) 平铺模式在所有轴上都分组；(b) 目录模式里缺失时长 / 拍摄时间的条目从「`0` 那一组」移到最前（升序）/ 最后（降序），平铺模式缺失值仍最小；(c) 并列项改按文件名自然升序，不再按入库先后；(d) 平铺列表的时长 / 大小排序改在 Kotlin 里排，SQL 不再按浏览模式排序（仍保留 `ORDER BY relativePath, id` 的确定性排序，其执行代价未单独评估）。
- **结果**：新增 `BrowseSortOrderTest` 9 条、`BrowseSortTwoModeConsistencyTest` 6 条（真实 Room + 真实 DAO 查询、两模式），15 条在修复前全部失败；3 条既有用例改为新契约（修复前同样失败，未删弱断言）；提交 `aa6f993`（代码与测试；合入 `main` 为 `c5fd441`），文档与本 ADR 为 `2a1b344`；开发分支门禁 170 套件 / 1875 条 / 0 失败（此前为 168 / 1860），`main` 合入门禁 171 套件 / 1881 条 / 0 失败；`arch_check` 通过（存量 0 / 白名单 0 / 新增 0）。第二轮复审（`docs/reviews/2026-12-10-image-sort-fix/02-sol-review.md`）：MAJOR 0 / MINOR 2 / NIT 2 / 需产品决定 2，两个原 MAJOR 关闭；两项 MINOR 是规格与 ADR 的表述过宽（两模式一致性的适用范围、持久化类型的影响面），已据此修正本 ADR 与两份 spec。
- **影响文件**：`browser/BrowseItemBuilder.kt`、`browser/BrowserContentCoordinator.kt`、`data/local/dao/VideoItemDao.kt`、`data/repository/VideoRepository.kt`、`docs/specs/conventions.md`、`docs/specs/storage-security.md`、`app/src/test/java/cn/vectory/syncplayer/browser/{BrowseSortOrderTest,BrowseSortTwoModeConsistencyTest,BrowseItemBuilderTest,BrowserContentCoordinatorTest}.kt`、`app/src/test/java/cn/vectory/syncplayer/data/local/DatabaseV6Test.kt`。
- **残余风险**：(1) 平铺列表的 `MEDIA_ONLY` 闸门仍读落库的 `mediaType`：落库值与扩展名不一致的行会被筛掉（落库为 UNKNOWN / OTHER 的图片、视频）或被接纳（落库为 VIDEO / IMAGE 的非媒体文件）；`UNWATCHED` 与星级闸门不读它（读码结论，无设备数据）。(2) `getRecursiveFolderStats` 的视频 / 图片计数按落库 `mediaType`；子目录视频数与文件夹拼图候选先经 SQL 类型闸门、再按视频扩展名过滤——两者都可能与列表分组不一致。目录 "(N)" 不带类型闸门，与列表同口径。(3) 未做设备冒烟（`SMOKE_TESTS.md`）；大列表排序耗时只有 JVM / Robolectric 探针（仅 builder，不含数据库查询与设备 GC：3,000 行六模式中位 1.8–6.6ms、10,000 行 8.6–19.9ms、20,000 行 22.0–43.0ms，见复审报告 §2）。(4) `VideoRepository.getDescendantFilterStats` 的 KDoc 原写「占位行默认 VIDEO 且从不更正」，与当前写入路径（占位行显式写 `syncMediaKind`）不符，已随第二轮复审改为「落库值不是浏览侧的分组规则」。(5) 编号取 033：开发分支基线 `29ab3f7` 的末尾是 ADR-031，而 `main@8c98c97` 已有 ADR-032；合入时本文件末尾冲突，按 ADR-032 在前、ADR-033 在后解决。(6) 两项产品口径待用户确认（当前实现取默认值）：文件名降序是否也覆盖其他文件组；数值轴降序时并列项是否保持名称升序（即降序不是升序的严格反转）。
- **第 4 轮澄清（2026-12-10，Sol 第 3 轮复审剩余 MINOR / NIT + Astra 建议 `740c142`；只追加，不改写上文）**：按本 ADR 的字段与条目编号引用旧句；新句同时落在 `docs/specs/conventions.md`「Browse 排序约定」与 `docs/specs/storage-security.md`「Room v6」，逐句代码对照见 `docs/reviews/2026-12-10-image-sort-fix/04-dev-docs-report.md`。
  1. **背景 3（两处判定）**：旧句「两处是两份规则」不准确。修复前，平铺 SQL 的媒体筛选读落库值，时间轴也据此选 `dateTaken` 或 `duration`；平铺 builder 尚未按文件类型分组。目录当场按扩展名分类。写入端与浏览端本来就共用 `MediaKind.fromFileName` 这一份扩展名清单，差异发生在读取已存值与按文件名重新分类之间。
  2. **决策 5（并列次级键）**：当前 P2 默认只翻转数值主键，同值行在两个方向都按自然名、路径、ID 升序。修复前目录并列项沿用 DAO 名称升序的方向，具体名称次序由 SQLite `NOCASE` 改为自然序。文件名降序在去重前分别反转图片组与视频组的全部决胜键。
  3. **决策 5（目录去重）**：目录沿用排序后按路径保留首行的规则。旧句把重排主键与切换方向放在同一句里，二者是两个独立变量，分开表述。固定方向、其余输入和文件属性，只重分 ID：前置键全平的同路径代表行可以换掉，路径序保持相同。固定行与 ID，仅切换时间方向：以 `a@1, a@2, b@3`（`@` 后为拍摄时间）为例，升序保留 `a@1, b@3`，降序保留 `b@3, a@2`，路径序与保留的记录同时变化。
  4. **残余风险 (1)（平铺媒体条件）**：旧句「`UNWATCHED` 与星级闸门不读它」只对了播放条件，漏了入口同时启用的媒体条件。平铺 `MEDIA_ONLY` 与 `UNWATCHED` 同用落库 VIDEO / IMAGE 条件；`UNWATCHED` 再交集未播放条件（没有记录，或 `position`、`duration` 均为零且未完成）；所有筛选都叠加所选星级条件。启用媒体条件时，落库 OTHER 的 `legacy.jpg` 被排除，落库 VIDEO 的 `sidecar.nfo` 在播放和星级条件也通过时进入其他文件组。
  5. **残余风险 (2)（统计与显隐）**：递归视频数与图片数按落库类型。直属子目录视频统计与任意深度拼图均先过 SQL 类型条件，再取视频后缀：前者供 `UNWATCHED` 判断是否隐藏全部已播放的非空视频叶目录（`position > 0` 或已完成），后者供拼图选材。目录 "(N)" 独立按后代路径取候选，按扩展名、播放和星级逐行计数，与直属文件共用谓词，先于列表去重。落库值与扩展名不一致的行会改变子目录行的计数与拼图，并在 `UNWATCHED` 下改变它在上一级的显隐；这是可复现的筛选兼容性边界，只涉及落库值与扩展名不一致的行。
  6. **残余风险 (4)（占位行类型）**：Repository 的后代计数 KDoc 已更正为「落库值不是浏览侧的分组规则」。现行媒体表新行由下载占位按文件名显式分类；既有行的存储提交与元数据提取只做列更新，原类型保留。字段可显式赋值，SQL 列默认 UNKNOWN。误标影响来自测试注入，实际存量没有设备数据。
  7. **残余风险 (6)（产品口径）**：D1 / D2 已由用户确认。P1（文件名降序是否也覆盖其他文件组）暂用六种模式下其他文件组按自然名、路径、ID 升序；P2（数值降序时并列项是否保持名称升序）暂用两向并列均按同一升序决胜。Sol 与 Astra 的审阅建议是确认后让文件名降序也覆盖其他文件组、P2 保持现状；这只是建议，用户尚未答复，行为没有变，两份规格只写现行默认。技术验收按现行默认，用户的选择另作带日期的追加记录。
- **第 5 轮补记 · 错型行的前提（2026-12-11，Sol 第 4 轮复审 M1；只追加，不改写上文）**：第 4 轮澄清第 5 条末句把计数、拼图与显隐写成同一个前提，实际各有前提。落库值与扩展名不一致时，视频后缀行能否通过落库类型闸门可能改变；对直属子目录，入选行变化可改变视频数，并按该行的播放和回收站状态影响对应计数；只有已知叶目录在「至少一个入选视频且全部已播放」的判定发生翻转时，`UNWATCHED` 的子目录行显隐才随之变化；任意深度的候选只有改变排序后保留的前九个视频 ID 才会改变拼图。新句落在 `docs/specs/storage-security.md`「Room v6」第 3 项，代码对照见 `docs/reviews/2026-12-10-image-sort-fix/06-dev-round5-report.md`。
- **第 5 轮补记 · 并列次序与第 4 轮澄清的归因（2026-12-11，Sol 第 4 轮复审 M2 / N1；只追加，不改写上文）**：按本 ADR 的字段与条目编号引用旧句；代码对照见 `docs/reviews/2026-12-10-image-sort-fix/06-dev-round5-report.md`。
  1. **背景 1（并列项的次序）**：旧平铺 SQL 的 `ORDER BY` 只有四个可选的数值主键，未指定数值并列时的次级键，并列次序不在查询的保证之内，「沿用物理行序（≈入库先后）」只是当时的观察。首轮样本沿当时的扫描顺序输出，同一库内重复查询的 ID 序列不变；反向插入重建后并列项换位（`docs/reviews/2026-12-10-sol-image-sort/01-image-sort-review.md` 疑点 1、附录 A5，Robolectric SDK 34、SQLite 3.32.2）。按原顺序重建的复核（桌面 SQLite 3.46.1）并列项未换位。重建只是可能换位，旧句的「重建媒体库会换位」不是规则。
  2. **第 4 轮澄清第 3 条（目录去重）**：该条同时参照决策 5 的排序方向和后果段的主键重排。
  3. **第 4 轮澄清第 4 条（平铺媒体条件）**：该条所述的播放与星级谓词均独立于落库类型，实际平铺 `UNWATCHED` 入口还会开启落库媒体类型谓词。
- **第 7 轮补记 · 目录文件与后代计数**。残余风险 (2) 的「与列表同口径」及第 4 轮澄清第 5 条的「与直属文件共用谓词」，限指相同文件事实与目录筛选下的接纳结果。后代计数与直属文件各自组合条件。R11 的现行显示规则、计数单位、去重范围和产品默认以 [Browse 排序约定](docs/specs/conventions.md#browse-排序约定浏览排序) 为准；查询与落库事实见 [Room v6](docs/specs/storage-security.md#room-v6)。

### ADR-033 默认值的取代指引

2026-12-11 追加（只追加，不改写上文旧句）。本 ADR 决策 2（其他文件固定自然升序）、决策 4(b) 与决策 5（数值轴并列项在两个方向都按名称升序）、残余风险 (6) 及第 4 轮澄清第 2、7 条中的默认口径，以及目录模式下时长 / 大小降序时文件夹组保持自然升序的既有行为，均自 [ADR-035](#adr-035-浏览排序的降序是升序的严格反转数值轴并列项其他文件组与文件夹组随方向倒序) 起由新口径取代（各项口径由谁裁定见 ADR-035 的背景）；旧句保留为当时的决策记录。现行规则见 [Browse 排序约定](docs/specs/conventions.md#browse-排序约定浏览排序)。

## ADR-027 补记：已出队 RunKey 的致命异常与页面复核

2026-12-11 设计裁决。引擎拥有确认计划、行快照与管线交付结果，可以在释放运行所有权前向原页面交付复核依据。选择由引擎尽力收尾并原样传播致命异常。沿用 ADR-027 对已定结果与真实错误码的保护，接受补发成功回执时页面仍须重新复核的代价。低内存下再次发布或清行可能失败。页面继续按完整 key 接收回执，服务继续按 pass 故障处理。适用阶段与交付规则见[待执行行的终态](docs/specs/sync.md#待执行行的终态runkey-运行)。

2026-12-11 第二次裁决。已出队 RunKey 进入紧急分支后，由持有原 Error 的引擎保护其身份直到解锁结束，使服务能以原对象作为 pass 故障的 cause。为此只在 keyed 消费入口显式管理原锁。解锁的次生失败只作尽力诊断。许可交接后恢复任务丢失可能阻塞等待者及后续取锁，重复解锁会干扰已交接的所有权。异常胜者与等待者的适用条件见[待执行行的终态](docs/specs/sync.md#待执行行的终态runkey-运行)。

## ADR-034 SMB 适配器对未发布的 CIFS context 采用与 SFTP 相同的半建连释放

- **状态**：已采纳
- **日期**：2026-12-11（同日第 2 轮修订：背景 2–4、决策 3–4、后果、结果与残余风险的表述按审阅第 1 轮更正，决策本身不变；同日第 3 轮修订：背景 2、决策 1 / 4 / 5 / 6、后果与残余风险 (2) 的表述按审阅第 2 轮更正，决策本身不变）
- **背景**：取证报告 `docs/reviews/2026-12-11-r10-smb-context/01-dev-report.md`（代码位置以 `main@32d52a8` 为准；库侧结论读自 jcifs-ng 2.1.10 的字节码，本机没有 sources jar）指出 `SmbFileClient.connect` 泄漏的是：
  1. 工厂交回 context 之后，任何失败出口（三个 catch 与 `Error`）都不 `close()` 本次新建的 context。
  2. 少关这一次留下的东西：一个已注册的 shutdown hook，以及它强引用的对象图——`BaseContext`（hook 就是这个父 context 对象本身）、`PropertyConfiguration` 与传输池。本次认证器 `NtlmPasswordAuthenticator`（持有用户凭据）由包装对象 `CIFSContextCredentialWrapper` 持有，包装不在父 context 里留反向引用：只有池里已有 transport 指回这个包装时，它们才被 hook 可达（字节码结论，不依赖设备上的 GC 结果）。进程存活期内不可回收；`close()` 是唯一摘掉这个 hook 的入口。
  3. TCP 已连上但 negotiate 失败时，还多一条不经这条关闭路径主动关闭的 TCP socket（等待方把 transport 置为错误态，断开对错误态直接返回，读线程也已结束）。
  4. 「上次成功、本次失败」时字段被清成 `null` 只发生在三个 catch（CE、`SyncException`、普通 `Exception`）；原握手 `Error` 越过它们（反例见决策 5，有用例钉住）。字段清空后，上一个已发布的 context 同样关不到。现有 8 处调用点每次运行都从工厂取新 client。下载的同一 client 有两处先断开再建连，都调用同一个 `connectWithRetry`：建连白名单重试（`sync/SyncDownloadPipeline.kt:174`）与已成功建连后的 E5 下载重试（`sync/SyncDownloadPipeline.kt:778–782`）；来源页经 `testConnection()` 自己断开（`settings/SyncSourceEditViewModel.kt:255`）。两个重连点的共同先行条件：每次建连前先判活（`sync/SyncDownloadPipeline.kt:161`）；断开都经 `CleanupBoundary.finish(null, …)` 下的 `releaseClient { client.disconnect() }`，普通断开失败只记一条安全 WARN 并继续，断开抛 CE / `Error` 时不再建连。静态结论不变：现有调用方式不会在存有旧已发布会话时直接建连，这一步走不到。

  SFTP 侧对同一问题已有解法（ADR-031 补记第 6 条：`connect` 以任何异常退出时，对已取得的未发布句柄在 `ioDispatcher` 上尝试一次断开）。
- **决策**：
  1. **照搬 SFTP 的半建连规则**：`connect` 用局部变量记下工厂交回、尚未发布到字段的 context；在字段发布之前以任何异常退出（三个 catch，以及越过它们的兜底出口）且该变量非空时，对它尝试一次 `close()`。
  2. **至多一次**：清理函数先把这个局部变量取走再置空；会话发布到字段后立刻清空它。之后 `disconnect()` 关的是字段里的 context，不会重复。
  3. **在 `ioDispatcher` + `NonCancellable` 下释放**：`withContext(NonCancellable) { withContext(ioDispatcher) { runCatching { close() } } }`，与 SFTP 同一写法——外层 `NonCancellable` 保证调用方已取消时释放照样做完；两步 `withContext` 让回程不因取消而中断；`close()` 的结果以 `Result` 带回调用方帧里再抛，异常对象不跨调度器边界。`close()` 是同步调用（库正常执行到相应步骤时依次摘 hook、关闭传输池并逐条断开，已登录且断开条件成立时可能发 logoff 并等响应），所以放在 `ioDispatcher` 上。
  4. **传播哪个对象由进入清理的握手出口与释放结果共同决定**，穷举表见规格[适配器的半建连](docs/specs/sync.md#适配器的半建连)（SFTP 与 SMB 共用同一条控制流，表对两段都适用）。对象身份的承诺只限于对应的出口与释放结果：`close()` 抛普通异常、WARN 正常返回时，CE、`SyncException` 与 `Error` 三个出口保持原对象；普通握手异常出口在清理后先判活——已取消则交付 Job 的 CE，否则按适配器的分类规则交付：SMB 构造新的 `SyncException`（cause 为原异常），本来就不是原对象；SFTP 先找 cause 链中的结构化异常，命中则重抛该实例，落空才新建。释放自身抛出的 CE / `Error`，或安全 WARN（`SMB partial connection cleanup`，只带固定标签、错误码字段和异常简单类名）自身抛出异常时，`SyncException` 与普通握手异常出口直接传播该对象，原握手异常没有自动挂入（普通握手异常出口的判活与分类被跳过）；CE 出口遇到释放的 CE、或 WARN 抛出的 CE 时仍是握手 CE，不挂接，其余对象直接传播。越过三个 catch 的任何 `Throwable`（握手 `Error`，或既非 `Exception` 也非 `Error` 的裸 `Throwable`）在 pending 非空时经 `CleanupBoundary.handling` 合流，入口条件与规格兜底行相同：握手 `Error` 胜出，释放或 WARN 抛出的异常与它为不同对象时挂在它下面；非 `Error` 的兜底对象只在释放或 WARN 抛出的是 `Error` 时被接任，其余情形保留，并尝试把异对象挂为 suppressed。
  5. **字段语义不变**：三个 catch 仍清空实例的 `cifsContext`，兜底出口（越过三个 catch 的 `Throwable`）不清——留在字段里的上一个已发布会话仍由 `disconnect()` 关闭。
  6. **兜底出口只在确有未发布 context 时才进清理**，清理本身不清字段；工厂没交回 context 就抛出时本次释放零次。
- **放弃的方案**（取证报告 §5 的选项 B–E）：
  - 只覆盖三个 catch——`Error` 路径继续泄漏，且与 SFTP 不对称；只适合作分步落地的第一步。
  - 在 `finally` 里释放——已取消协程下 `finally` 里的挂起照样抛 CE，仍要 `NonCancellable`；释放异常会盖住原异常，仍要 try/catch。绕一圈等于选项 A，但更难读、偏离 SFTP 的形状。
  - 不关、接受泄漏——每次失败永久留下 hook 与父 context 强引用的对象图，negotiate 阶段还留一条 socket，且与 SFTP 口径不一致。
  - 每个 client 一个长寿命 `BaseContext`——改动面大：`disconnect()` 不能再关它、错误态 transport 要靠下次 `connect` 清、与「一次运行一个 client」的调用点语义不符。
- **后果**：正面——工厂已交回 context 时，握手失败后会对本次新建的 context 尝试一次 `close()`（经 `ioDispatcher`，在取消保护内）；适配器只保证尝试这一次，尝试失败时 hook 与对象图是否回收没有验证。库正常执行到相应步骤时才依次摘 hook、关闭传输池并逐条断开，摘 hook 先于池关闭，前一步抛出时后一步没有开始。代价——(a) `connect` 多一个局部清理函数，探测的 if/else 原样搬进私有的 `probeSession`（门禁 LongMethod 的上限是 60；`connect` 从签名到闭括号之间排除注释和空行、仍计入局部函数的代码行数是 60，按规则口径扣除局部函数 `cleanupPending` 的 18 行后实测为 42，SFTP 的 `connect` 同法为 60 − 19 = 41）；(b) 已取得 pending 的失败路径多一次经 `ioDispatcher` 的调度，与调用方同调度器时不实际换线程；(c) 已登录且断开条件成立时 `close()` 可能发 logoff 并等响应，服务端不应答时受 `responseTimeout` / `soTimeout`（各 5000 ms）约束，底层断开永久挂起时没有完成时限；(d) 释放抛普通异常时尝试写一条安全 WARN；WARN 自身抛出时按决策 4 及规格的胜者表处理，记录是否写出未确认。释放直接抛 CE、`Error` 或裸 `Throwable` 时跳过这次 WARN。成功路径、错误码映射与 `disconnect()` 的关闭次数不变。
- **结果**：`SmbConnectContextReleaseTest` 28 条：换回 `main@32d52a8` 的生产代码时 23 条失败、5 条对照通过；修复后 28 条全绿。提交在开发分支 `t3/e0f97c5e` 上：`197f6e9`（取证用例翻成 25 条红测）、`3a692cf`（修复）、`f03ea0b`（补 3 条「释放自身抛 `Error`」的用例）；主线对应的提交是 `c01d829`、`6720083`、`235761b`。门禁数字在 `f03ea0b` 的代码上量得：`./scripts/check.sh` 通过（`exit 0`），176 套件 / 1940 条 / 失败 0，Lint 0 错误 / 11 警告；`arch_check` 通过（存量 0 / 白名单 0 / 新增 0）。2026-12-11 第 2 轮修订（审阅第 1 轮）只动注释、用例与文档，`connect` 的控制流不变：专项增为 30 条（新增 2 条「工厂交回 context 之前失败 × 字段里留有旧会话」的对照，另在 4 条既有用例里各补 1 处断言）；本轮门禁数字见修复报告「第 2 轮修订」。修复报告见 `docs/reviews/2026-12-11-r10-smb-context/02-fix-report.md`。
- **影响文件**：`sync/smb/SmbFileClient.kt`、`docs/specs/sync.md`、`ARCHITECTURE.md`、`app/src/test/java/cn/vectory/syncplayer/sync/smb/SmbConnectContextReleaseTest.kt`。
- **对旧表述的更正**：ADR-031 补记的适用范围里第 8 条的说明「失败握手的局部认证 context 缺少主动关闭，实际回收继续由 R10 验证」、`docs/analysis/20261209-cleanup-boundary-design.md` §8 第 3 条「SMB 未发布 context 继续在 R10 跟踪」与 `todo.md` §8 R10 行都是带日期的记录。第一句的「缺少主动关闭」自本 ADR 起不再成立（物理回收仍未验证）；后两处是否关闭由待办的维护者决定，本 ADR 不改写它们。
- **残余风险**：(1) negotiate 阶段失败留下的那条 socket 不经这条关闭路径主动关闭，其 fd 是否随对象回收而释放未验证。(2) 底层连接是否已物理关闭没有设备证据，结论来自 JVM 单测、替身与库字节码。(3) 字段清空后上一个 context 关不到的形态仍在，只是现有 8 处调用点都走不到。(4) 设备冒烟未做。

2026-12-11 追加（R10 第一次 Astra 咨询）。ADR-034 记录为 SMB 采用 SFTP 半建连释放方案的理由。ADR-031 补记及本条决策 4、后果 (d) 中的传播描述保留为决策历史；两个适配器现行的句柄所有权、关闭尝试与异常胜者以规格[适配器的半建连](docs/specs/sync.md#适配器的半建连)为准。真实连接的物理回收仍待设备取证。

## ADR-035 浏览排序的降序是升序的严格反转：数值轴并列项、其他文件组与文件夹组随方向倒序

- **状态**：已采纳
- **日期**：2026-12-11
- **背景**：
  1. [ADR-033](#adr-033-浏览排序只有一个定义平铺与目录模式共用全序比较器dao-不再按浏览模式排序) 落地时，残余风险 (6) 留下了两个待用户确认的产品口径，当时按默认值实现（决策 2、4(b)、5 及第 4 轮澄清第 2、7 条）：P1（文件名降序时其他文件组保持自然升序）、P2（时长 / 大小降序时并列项仍按自然文件名 → `relativePath` → `id` 升序）。
  2. 2026-12-11 用户裁定 P1、P2 都倒序（11:24），并对「三种降序模式下其他文件组都倒序」的推广回复同意（11:40）；编排者据此立下统一规则「降序 = 对应升序的严格反转」，P1 按同一规则推广到时长 / 大小两个数值轴。
  3. 开发实现前核查基线 `main@5ea285d` 的 `browser/BrowseItemBuilder.kt:275–281` 发现，目录模式的 `sortedFolders` 在 `DURATION_DESC` / `FILE_SIZE_DESC` 下走 `else` 分支保持自然升序，且 `BrowseItemBuilderTest.kt:898–908` 锁定了该行为，与任务书「四个分组各自反转」的表述矛盾。开发停机上报后，编排者于 2026-12-11 19:10 裁定按上述规则延伸（方案 A）：三种降序模式下文件夹组也按自然文件名倒序，「降序 = 升序反过来」对四个分组全部成立。这一条是编排者按用户已确认的规则做的延伸，用户没有单独裁定过文件夹组（截至本段写入时）。2026-12-11 22:17 补记：编排者把「时长 / 大小降序时文件夹组也倒序」单独列给用户，用户回复「全部同意」，这一条自此也是用户裁定。
- **决策**：
  1. **统一规则**：六种排序模式、分组与组间位置不变（目录模式：可见文件夹 → 其他文件 → 图片 → 视频；平铺模式：其他文件 → 图片 → 视频）。三种升序模式的现行规则一字不改；三个轴的降序都是对应升序在**去重前**的行序的**严格反转**——文件夹组、其他文件组、图片组、视频组各自反转，组间位置不变（目录模式随后仍按 `relativePath` 去重，保留该方向下首次出现的行）。各分组比较器的现行定义以规格 [Browse 排序约定](docs/specs/conventions.md#browse-排序约定浏览排序)「并列次级键与降序」一条为入口。
  2. **按组落实**（全部收口在 `browser/BrowseItemBuilder.kt`）：
     - 数值轴（时长 / 大小）降序：主键降序、缺失值排最后（不变）；并列项按自然文件名 → `relativePath` → `id` 逐级降序（`keyedComparator` 在 `descending == true` 时同时对主键和 `nameThenPathThenId` 交换 `(a, b)` 参数）。
     - 其他文件组：平铺与目录两处共用私有函数 `otherFilesComparator(sortMode)`，三种升序模式用 `nameThenPathThenId`，三种降序模式用 `nameThenPathThenId.reversed()`。
     - 文件夹组：目录模式的 `sortedFolders` 在三种升序模式用 `folderNameComparator`（`compareBy(fileNameComparator) { it.name }`），在三种降序模式用 `folderNameComparator.reversed()`。
     - 文件名轴图片组与视频组：保持现行严格反转行为不变。
  3. **取代范围与保留约束**：本决策取代 ADR-033 决策 2（其他文件固定自然升序）、决策 4(b) 与决策 5（数值轴并列项两个方向均按名称升序）、残余风险 (6) 与第 4 轮澄清第 2、7 条的默认值，以及目录模式原 `sortedFolders` 在数值降序下保持名称升序的既有行为。ADR-033 决策 7 的比较器约束仍然成立：所有降序均通过交换比较参数实现（`keyedComparator` 交换 `(a, b)`，其余用 `Comparator.reversed()` 即 `Collections.reverseOrder` 交换参数），不对比较结果取反；不动 DAO、Repository、Compose UI、`strings.xml`、Room schema（仍为 v6）与 `sync/`。
- **放弃的方案**：
  - 保留 ADR-033 默认值——用户已于 2026-12-11 否决。
  - 只改 P1（文件名降序倒排其他文件组）而不推广到时长 / 大小降序——同一句「降序」在一个列表里呈现两种表现，规则分裂。
  - 文件夹组保持名称正序（方案 B）——同一个目录列表里上面文件夹组正序、下面文件组倒序，编排者于 2026-12-11 19:10 按用户已确认的规则不采用（见背景 3）。
- **后果**：
  - 正面：四个分组与三个排序轴共用同一条规则「降序 = 对应升序在去重前的严格反转」，产品语义与代码结构一致。
  - 行为变化（用户可见）：(a) 时长 / 大小降序里并列的条目（含缺失值之间的并列）按自然文件名 → `relativePath` → `id` 倒序；(b) 三种降序模式下其他文件组变为倒序；(c) 时长 / 大小降序时，文件夹组由名称正序变为名称倒序；(d) 目录模式同 `relativePath` 且数值键并列的重复行，在时长 / 大小降序下改为保留反转后的首行（较大 ID）。三种升序模式不变，分组位置不变。
- **结果**：在 `main@5ea285d` 基线上先提交测试（开发分支 `c75a8b4`，主线对应 `17beda3`），三套浏览器排序用例共 74 条在旧实现上 15 条失败（全部为新/改写的降序断言，升序与对照用例 59 条通过）；实现提交（开发分支 `bac716f`，主线对应 `982570c`）落地后 74 条全绿；全量门禁 `./scripts/check.sh` 通过（`exit 0`），177 套件 / 1972 用例 / 0 失败，Lint 0 错误 / 23 警告；`python3 scripts/arch_check.py` 通过（扫描 187 个文件 / 37 个包 / 21 个组件，规则 5 条，存量 0 / 白名单 0 / 新增 0 / 过时 0）。开发报告见 `docs/reviews/2026-12-11-image-sort-p1p2/01-dev-report.md`。
- **影响文件**：`browser/BrowseItemBuilder.kt`、`app/src/test/java/cn/vectory/syncplayer/browser/{BrowseSortOrderTest,BrowseSortTwoModeConsistencyTest,BrowseItemBuilderTest}.kt`、[docs/specs/conventions.md](docs/specs/conventions.md#browse-排序约定浏览排序)、`ARCHITECTURE.md`、`DECISIONS.md`、[开发报告](docs/reviews/2026-12-11-image-sort-p1p2/01-dev-report.md)。
- **残余风险**：(1) 设备冒烟未做（模拟器冒烟由编排者另行安排）；(2) 大列表排序耗时未在设备上测。

## ADR-036 主机密钥变更恢复与同步关系编辑保护

- **状态**：已采纳
- **背景**：2026-12-11 冒烟发现 S1 主机密钥变更显示 UNKNOWN 并重试，S7 未保存的同步关系表单直接丢失；用户 22:17 裁定专属错误码与恢复入口。
- **决策**：本地校验拒绝与 sshj 对应断开原因共同成立时使用 `HOST_KEY_MISMATCH`，不自动重试；数据源编辑页提供显式确认的重新信任入口；同步关系表单有未保存改动时离开前确认。sshj 的原因码也可能来自服务端，故不单凭原因码推断本地拒绝。
- **放弃的方案**：沿用认证失败文案；不匹配时自动清除信任；只保留删除数据源这一恢复路径。
- **后果**：用户可核对新指纹后恢复连接，所有同主机端口的数据源共用信任变化；离开修改过的表单多一次确认。校验仍 fail-closed，服务端发送相同断开原因不会被误报为本地密钥变更。

## ADR-037 SMB 协商失败后的 socket 补关

- **状态** 已采纳。
- **背景** ADR-034 确立了未发布 context 的一次关闭尝试。[冒烟 D 批](docs/reviews/2026-12-12-emulator-smoke-d/01-report.md)记录了认证后路径探测失败的资源回落，也记录了协商失败和挂起取消后的 socket 累积。ADR-031 与 ADR-034 关于设备证据待补的描述保留为当时记录。
- **决策** 接受对 jcifs-ng 2.1.10 单一私有字段的只读反射依赖，在 SMB 适配器内按连接截获失败移除并在关闭时补关。沿用原有超时及异常交付规则。现行契约见[适配器的半建连](docs/specs/sync.md#适配器的半建连)。
- **取舍** 库的公开断开路径不能覆盖这两种失败。只缩短超时无法释放描述符。同包桥接仍依赖库内可能跳过关闭的分支。为这个缺陷维护分叉或更换整套协议库的成本过高。
- **后果** 需要精准保留字段并检查 release DEX。升级时重跑字段契约、失败回调、配置同步与真实回环测试。兼容性检查失败时普通反射故障只尝试安全告警，仍可能出现原泄漏。设备复验按 S14 单独记录，见[取证报告](docs/reviews/2026-12-12-s14-smb-negotiate-socket/01-dev-report.md)及[裁定](docs/analysis/20261212-s14-smb-socket-astra-advice.md)。

## ADR-038 SFTP 握手断开采用客户端阶段与输入流证据

- **状态** 已采纳。
- **日期** 2026-12-12。
- **背景** [E2-02](docs/reviews/2026-12-12-emulator-smoke-e2/01-report.md) 与[回环取证](docs/reviews/2026-12-12-s17-ident-then-close/01-evidence-report.md)表明，identification 和密钥交换的写失败可具有相同异常链。提前结束和完整超长行也可给出相同的异常类型与阶段。
- **决策** SFTP 适配器复用 sshj 的版本读取接口，并在本次连接的输入流上被动记录 EOF。现行分类见[同步规格的重试白名单](docs/specs/sync.md#重试白名单)。
- **取舍** 只靠异常形状会混淆两个阶段，消息文本依赖库实现或系统语言，按字节数无法识别半行，另写解析器会与协议库漂移。接受一层输入流转发及对 sshj 版本读取行为的依赖，保留库对协议解析和连接释放的控制。
- **后果** 升级 sshj 或更换 socket 工厂时复核版本读取、流转发及真实回环契约。适配器不保存对端内容，不引入私有字段反射或额外关闭动作。

## ADR-039 取消远端浏览时保留阻塞握手的原有退出与清理顺序

- **状态** 已采纳。
- **日期** 2026-12-13。
- **决策** 浏览在途时关闭弹窗，在同一调用帧推进浏览代次、取消浏览 Job、复位浏览状态并关闭弹窗。旧目录、
  失败及收尾回程不能覆盖当前状态。连接测试及其结果不受本次关闭影响。作废请求不引入跨线程关闭，保留现行超时、
  分类及重试规则。沿用 [S18 限制](docs/specs/architecture.md#L61)。协程取消不会打断底层阻塞。线程和已取得的 socket
  可能留到当前阻塞操作返回或失败（含超时）及后续清理结束。未发布句柄按半建连规则释放，整个握手没有固定的完成时限。
- **所有权** 沿用 ADR-031 补记与 ADR-034。本次 pending 归 `connect()` 局部持有，`disconnect()` 只处理已发布字段。
  同步库调用退出后，发布前失败由适配器取走已取得的未发布句柄，在 `NonCancellable` 保护下经 I/O 调度器尝试一次释放，
  未取得则零次。浏览的外层断开仍在 Job 内，等主体退出后执行。
  见[半建连](docs/specs/sync.md#L187)与[浏览收尾](docs/specs/sync.md#L227)。
- **异常与信任** 普通握手异常在释放正常返回或普通释放异常的 WARN 正常返回后先判活。已取消则交付 Job 的
  `CancellationException`，活跃才走原分类。释放或 WARN 自身抛出时依[胜者表](docs/specs/sync.md#L199)处理。保留 ADR-038
  的阶段守卫与 [S16 资格](docs/specs/storage-security.md#L148)。未发布尝试须在信任库锁内仍为 `OPEN`、调用方和块内 Job
  均未取消、端点代次匹配，才可校验或首次信任。失格时本地拒绝，不写库、不发变更信号，不计为密钥变更。
- **依据**
  - [F-01](docs/reviews/2026-12-12-emulator-smoke-f/01-report.md#L284) 的 debug `13.6.0-116fc12a` 只隐藏弹窗。
    五轮暂停时仍见目标 TCP，解冻后所采恢复点为零。另一次约 6 s 仅为现场观察，释放时刻、超时原因及补关分支未取证。F
    的原总 fd 判定保留。
  - [E4](docs/reviews/2026-12-12-s19-cancel-abort/01-evidence-report.md#L261) 在 `13126f4f` 的 Linux JVM
    上用实际适配器。SMB NEGOTIATE、SFTP ident、post-ident KEX 静默各 20 对，只取消 Job 与继续两组的 Job
    终结中位数分别相同，为 10001、5007、30003 ms。取消组 60/60 交付取消异常。120/120 对端 EOF 不早于清理开始，
    清理后采到目标 TCP 回基线，恢复后认证重连成功。这是适配器证据，未测页面归属或库内部个体线程退出。
  - [G 设备对照](docs/reviews/2026-12-12-s19-cancel-abort/01-evidence-report.md#L367)与补证轮在含 S18 的压缩 release
    `13.6.0-c6976158` 的同一设备、同一应用进程上核对 SMB 协商与 SFTP ident 静默。冒烟 G 取 SMB-C、SMB-N、IDENT-N，
    补证批取 IDENT-C、IDENT-R、SMB-R，后两轮只签在途重开；冒烟 G 自己的两轮重开不入选，设备 KEX 对照为可选项，未做。
    关闭后界面即时复位，未见旧目录或错误迟到，继续组正常失败；四轮取消与继续的旧连接静默到自然结束后目标 TCP 回落，
    服务恢复后可再浏览；两轮在途重开的新目录归属新请求，旧连接随后自然结束。取消调用由源码确认，设备记录 UI
    与连接时序。无独立标记的 Job 终结、库调用退出、清理完成均未取证。设备结论限于表中实测轮次。
- **取舍** [主动中止探针](docs/reviews/2026-12-12-s19-cancel-abort/01-evidence-report.md#L194) 在 `491e2737`
  上只验证了部分窗口。
  - SMB E1a 跨线程关闭上下文与探测各约 10 s，20 次短窗累计 7 条 TCP 余量。现行取消路径不能取得该 pending。E1b 直关活跃
    socket 在夹具中有效，却要处理发布与归属竞态。ADR-037 仍限本池登记、已断开且仍持有打开 socket 的失败对象，
    补关不扩展到活跃握手。
  - SFTP E2a 在 ident 夹具能解除阻塞，异常与 S13 的复位形状相同，阶段切换和取消分类仍有竞争。E2b 发服务端 ident
    后跨线程断连，20/20 探测截至 8 s 未返回。KEX 事件默认等待 30 s，精确阻塞点和最终退出未取证，不能推定死锁或用 E4
    补推。E3 未验证生产发布、释放合流和信任资格。暂不采用按阶段主动中断。
  - 调短超时会压缩正常慢连接的机会，影响重试，且建连、单次读取和 KEX 等待各有边界，无法按取消动作即时释放。
    没有实测收益支持改变现值。
- **后果** 接受取消后暂占 I/O 线程和连接的代价。若出现可复现的资源累积、重开受阻，
  或协议库提供可验证的中止与所有权契约，重开评估。若出现旧结果覆盖新请求或重开不可用的反例，S18 与本条同时暂停，
  回查浏览归属与收尾，修复后复验。S14 的压缩构建设备签收单独记录，发版仍受它约束。

## ADR-040 破坏性删除整轮持有配置写互斥与会话级隔离区校验的适用条件

- **状态** 已采纳。
- **日期** 2026-12-14。
- **背景**
  - 阶段 1 引入 `DELETE_BOTH` 三路并发（lane 0 + 2 条兄弟 lane）与会话级隔离区检查后，曾尝试把 `SyncEngine.executeConfirmedDeleteWithResult`
    中 `SyncConfigurationWrites.mutex` 的持有范围从「整轮删除」缩到「消费预览 + 校验配置」，并在每条动作的守卫中改用 `configuration.isCurrent()`
    复核；同时以无字段的协程上下文标记 `DeleteQuarantineSessionPrepared` 跳过逐文件空目录检查。
  - 代码复审发现两类结构性竞态与边界漏洞：
    1. 缩锁后「守卫复核通过 → 远端 `rename`/`rm` 真正执行」之间出现无互斥窗口：期间配置写方可将关系改指新远端根，或清除 SFTP
       主机指纹并走新一轮 TOFU，而已连旧根/旧主机的 lane 仍继续删除远端文件。
    2. 无字段的会话标记只证明「处于同一协程作用域」，未绑定到具体远端隔离根；若客户端或调用方实际解析出的隔离目录与准备阶段不一致，
       跳过逐文件空目录检查会破坏 fail-closed 守卫。
- **决策**
  1. **破坏性删除整轮持有配置写互斥（放弃缩短锁窗口的优化）**：`SyncEngine.executeConfirmedDeleteWithResult` 恢复在
     `SyncConfigurationWrites.mutex.withLock` 内包裹整轮执行（消费预览、`verifyPlanSafely`、逐项守卫与 `executeDeleteRunLocked`）。
     守卫继续直接复核 `syncRelationRepository.getById` 与 `matchingSource`，不调用 `configuration.isCurrent()`，也不在守卫内二次取锁。
  2. **会话级隔离区校验绑定单条连接实例（fail-closed）**：
     - 删除协程上下文标记 `DeleteQuarantineSessionPrepared` 及任何跨 lane 传递逻辑；路径字符串相等不作为跨连接复用校验结果的依据。
     - `SftpFileClient` 与 `SmbFileClient` 将「隔离区已校验」维护为连接实例内部标记（初始为 `false`，`connect()` 与 `disconnect()` 重置为 `false`）；
       `prepareDeleteQuarantineSession()` 在该连接实例上执行 `requireEmptyDeleteQuarantine` 空目录校验，仅校验成功时置位，失败抛结构化错误。
     - `SftpFileClient.quarantineAndDelete` 与 `SmbFileClient.quarantineAndDelete` 仅当**本连接实例**内部标记为真时才跳过逐文件空目录检查；
       未校验或校验失败的连接一律回退到逐文件检查（fail-closed，不抛错、不跳过保护）。
     - lane 0 在派发前先执行一次 `prepareDeleteQuarantineSession()` 以快速失败；每条兄弟 lane 建连成功后各自调用一次
       `prepareDeleteQuarantineSession()`，失败按阶段级停派处理（`SCAN_QUARANTINE_BLOCKED`，未通过校验的连接不发起 `rename`/`rm`）。
- **取舍**
  - **放弃缩锁换来的并发配置编辑**：双端删除进行期间，源/关系/卷配置的写操作须等待本轮删除结束。个人使用场景下删除批次极少与配置编辑并发，
    换取的是消除「配置已变但旧连接继续破坏性删除」这一不可逆数据风险，收益明确大于阻塞成本。
  - **每条连接各自前置校验而非跨连接复用**：路径字符串相等无法证明两条独立连接看到的实际目录与残留状态一致；
    改为按连接实例独立维护校验标记并由每条 lane 建连后各自前置校验，宁可多付出每条 lane 建连后的单次空目录检查成本，也绝不让未校验连接跳过隔离区保护。
- **后果**
  - 配置写入与破坏性双端删除完全互斥；若未来要重新缩短锁窗口，必须先具备服务端原子版本/根绑定或可验证的传输层隔离证明，单次 revision 读取不足。
  - 任何未调用或未通过本实例 `prepareDeleteQuarantineSession()` 的连接自动回退到逐文件空目录检查，不降低安全性。
  - 详细执行器契约（前置失败语义、`halted` 停派、审计取消冲刷、`reviewCode` 优先级、异常终态复核码保留与 `allOk` 判定）同步记录于
    [`docs/specs/sync.md`](docs/specs/sync.md#删除执行器)。

## ADR-041 双端删除共同准备阶段、SMB 放弃会话级跳过与外层断开终态交付

- **状态** 已采纳（补充并修正 [ADR-040](#adr-040-破坏性删除整轮持有配置写互斥与会话级隔离区校验的适用条件) 中兄弟 lane 准备时序与 SMB 跳过策略）。
- **日期** 2026-12-14。
- **背景**
  - ADR-040 落地后的第三轮复审暴露出三个结构性问题：
    1. **健康批次自伤**：lane 0 先完成前置校验即开始消费并 `rename` 文件进入 `.sync-player-quarantine/`，较慢的兄弟 lane 建连后才做前置空目录校验，看到 lane 0 尚未 `rm` 的在途文件，误判为残留并触发 `SCAN_QUARANTINE_BLOCKED`，把健康批次打成 `PARTIAL_FAILED`。
    2. **SMB 实例标记不可证明**：`SmbFileClient` 的前置校验、`renameTo`、`delete` 各自构造 `SmbFile`（共享 `CIFSContext`/URL），而 jcifs-ng 2.1.10 的 DFS 解析与请求重试可在不经过适配器 `connect()` 的路径上重建树连接；实例级布尔标记仍为 `true` 时，无法证明后续操作仍落在已校验的实际树连接上。
    3. **外层收尾 `Error` 吞掉复核码**：内层删除已经写出带 `REMOTE_DELETE_FAILED` 与 `uncertain` 计数的终态进度帧和 `lastSync` 快照，随后外层 `CleanupBoundary.withCleanup` 执行 lane 0 `disconnect()` 时若抛 `Error`，回执无法返回，页面通用异常分支只做 `Throwable.toErrorCode()` 退化为 `UNKNOWN`。
- **决策**
  1. **引入共同准备阶段（阶段 A → 阶段 B）**：
     - 阶段 A 并行完成全部 lane 的建连（lane 0 复用执行器既有客户端，兄弟 lane 经 `openSiblingClient` 重试建连）与 `prepareDeleteQuarantineSession()`；准备阶段结束前**不允许任何 lane 领取或执行删除动作**。
     - 阶段 A 任一 lane 遇到不可恢复码（`AUTHENTICATION_FAILED` / `HOST_KEY_MISMATCH` / `PATH_NOT_FOUND` / `ACCESS_DENIED` / `SCAN_QUARANTINE_BLOCKED`）或 lane 0 准备失败 → 阶段级 `FAILED` 且**零删除**；兄弟 lane 可恢复连接失败（重试耗尽）→ 该兄弟不参与本轮，其余就绪 lane 继续；准备阶段取消遵循 CE-first。
     - 阶段 A 全部完成后才进入阶段 B（动作入队并启动 `consumeLoop`），彻底消除「兄弟校验晚于在途 `rename`」的竞态窗口。
  2. **SMB 放弃会话级跳过，永远逐文件校验（SFTP 保留）**：
     - `SmbFileClient` 移除 `deleteQuarantineSessionPrepared` 实例标记及相关清零逻辑；`prepareDeleteQuarantineSession()` 保留作前置快速失败，但 `quarantineAndDelete` 每次都执行 `requireEmptyDeleteQuarantine`（fail-closed，失败抛 `SCAN_QUARANTINE_BLOCKED`，零 `renameTo`/`delete`）。
     - `SftpFileClient` 保持实例级标记（单条 SSH/SFTP 会话与目录绑定可证明，继续在 `connect()`/`disconnect()`/校验入口清零）。
  3. **外层收尾异常仍交付已产出的终态与复核码**：
     - `SyncDeleteExecutor` 在内层已产出终态（进度帧、`lastSync` 快照与 `BothEndsDeleteResult` 均已生成）后，若外层 `CleanupBoundary.withCleanup` 的 `disconnect()` 抛非 `CancellationException` 的 `Error`，记一次安全 `ERROR` 诊断日志并仍返回已产出的回执；仅在尚未产出终态时按不变量 14 继续外抛，断开自身抛出的 `CancellationException` 仍先传播。
     - `SyncPreviewDeleteTasks.start` 的通用异常分支在无法拿到回执时，允许从**可确认属于本轮**的终态进度帧（新帧实例 + `relationId` 匹配 + `!isRunning` + `FAILED`/`PARTIAL_FAILED` + 非陈旧 `startTimeMs`）恢复 `remoteDeleteReviewCode` 与计数，禁止跨轮串味。
- **取舍**
  - **SMB 放弃会话级跳过换取不可绕过的 fail-closed 保证**：在 jcifs-ng 存在 DFS/重试树重建语义的前提下，不依赖无法证明的实例状态；SMB 仍通过 3 路并发获得吞吐收益，SFTP 保留会话级跳过。
  - **阶段 A 栅栏增加少量启动延迟换取确定性**：需等待全部参与 lane 建连与校验完成后才开始首条删除，消除了健康批次误判隔离区残留以及兄弟前置失败前已经部分删除的不可逆副作用。
- **后果**
  - 并发删除的启动行为变为「全准备 → 全派发」，任何准备阶段不可恢复错误均保证零删除与阶段级 `FAILED`。
  - SMB 每个文件都会多一次隔离区空目录列表往返；若未来需要降低 SMB 往返次数，必须先在传输层证明树连接与目录句柄的不可变绑定。
  - 执行器与页面细节同步更新于 [`docs/specs/sync.md`](docs/specs/sync.md#删除执行器)。

## ADR-042 双端删除并发度按协议区分：SFTP 3 路、SMB 固定单 lane

- **状态** 已采纳（修正 [ADR-041](#adr-041-双端删除共同准备阶段smb-放弃会话级跳过与外层断开终态交付) 中 SMB 沿用 3 路并发的设定）。
- **日期** 2026-12-14。
- **背景**
  - ADR-041 因 jcifs-ng 2.1.10 树连接身份不可证明（DFS 解析与请求重试可绕过 `connect()` 重建树连接），让 SMB 放弃会话级隔离区跳过、改为每个文件在 `quarantineAndDelete` 中执行 `requireEmptyDeleteQuarantine`。
  - 在 SMB 仍沿用 3 路并发且共享同一个 `.sync-player-quarantine/` 目录的前提下，阶段 B 存在必然碰撞窗口：lane A 执行 `renameTo` 将文件移入隔离区后、尚未完成 `delete` 之前，lane B 的逐文件空目录检查会观察到该在途隔离文件，误判为残留并抛出 `SCAN_QUARANTINE_BLOCKED`，触发 `DeleteRunState.halt` 将健康批次误停派为 `PARTIAL_FAILED`。
  - SFTP 不受此影响：SFTP 保留连接实例级跳过并配合阶段 A 共同准备，阶段 B 正常路径不再检查共享隔离目录。
- **决策**
  1. **按协议在唯一决策点决定并发度**：在 `sync/SyncDeleteRunState.kt` 引入 `deleteLaneCount(protocol)`（SFTP → `DELETE_MAX_CONCURRENCY = 3`，SMB → `DELETE_SMB_CONCURRENCY = 1`），由 `SyncDeleteExecutor` 在计算 `laneCount` 时唯一求值。
  2. **SMB 固定单 lane，保留全部既有阶段与收尾契约**：SMB 仅创建 1 个远端客户端（lane 0），串行执行远端删除；阶段 A 前置隔离区校验、熔断停派、64 条批量审计冲刷与取消冲刷、`reviewCode` 优先级、进度发布与外层收尾交付规则全部保持不变。
  3. **不在 lane 内判断协议，不在 `SmbFileClient` 内加锁规避**：`SyncDeleteLane` 保持协议无关；`SmbFileClient` 保持共享 `.sync-player-quarantine/` 目录与逐文件 fail-closed 校验语义不变。
- **放弃的方案**
  - **在 `SmbFileClient` 内加跨连接锁串行化 `requireEmptyDeleteQuarantine` + `renameTo` + `delete`**：实际上同样把 3 路退化为串行执行，却多维持 2 条空闲 SMB 连接与额外锁耦合，且模糊了「隔离目录由谁串行」的所有权边界。
  - **为 SMB 恢复会话级跳过**：违背 ADR-041 对 jcifs-ng 树连接不可证明性的安全裁决。
  - **在本轮立即引入每 lane 独立隔离子目录**：需要同步改造远端扫描器、存在性探针与残留守卫对隔离区目录结构的识别规则（避免子目录被误判或漏检），属于阶段 2 的扫描语义变更，超出阶段 1 最小修复范围。
- **后果**
  - 正面：彻底消除 SMB 健康批次并发删除时的自伤窗口——单 lane 内每个文件的 `requireEmptyDeleteQuarantine` 永远早于本文件的 `renameTo` 且晚于上一文件的 `delete`，不会误报 `SCAN_QUARANTINE_BLOCKED`；SMB 同时省去 2 条无效兄弟连接的建连与断开开销。
  - 代价：SMB 远端删除并发度回到 1，不再获得 3 路吞吐加速，相对阶段 1 前的串行实现整体远端耗时基本持平（仅多一次批次级 `prepareDeleteQuarantineSession()` 往返，并保留批量审计落库收益）；SFTP 继续享受 3 路并发与会话级跳过。
  - 后续演进：若未来需要恢复 SMB 并发删除，需采用「每 lane 独立隔离子目录 + 扫描残留守卫适配」，作为阶段 2 的扫描语义变更单独设计与验证，不在本轮实施。
- **影响文件**：`sync/SyncDeleteRunState.kt`、`sync/SyncDeleteExecutor.kt`、`app/src/test/java/cn/vectory/syncplayer/sync/SyncDeleteExecutorProtocolConcurrencyTest.kt`、`docs/specs/sync.md`、`DECISIONS.md`。

## ADR-043 方案 B：每 lane 独立隔离子目录、阶段 A 只读与删除运行 ID 回执绑定

- **状态** 已采纳（演进并取代 [ADR-041](#adr-041-双端删除共同准备阶段smb-放弃会话级跳过与外层断开终态交付) 的 SFTP 会话级跳过；保留 [ADR-042](#adr-042-双端删除并发度按协议区分sftp-3-路smb-固定单-lane) 的按协议并发度上限）。
- **日期** 2026-12-14。
- **背景**
  - 第四轮复审在阶段 1 上指出四个 P1 缺口：
    1. **隔离目录并行 `mkdir` 竞争与阶段 A 写副作用**：多条 lane 在阶段 A 并行准备 `.sync-player-quarantine/` 时，当隔离目录缺失，两条客户端会同时观测到缺失并并发 `mkdir`，服务端返回 `FAILURE`/已存在错误会导致健康批次误报 `SCAN_QUARANTINE_BLOCKED`；且阶段 A 失败时不应产生任何远端目录写入。
    2. **SFTP 会话级跳过掩盖批中外部植入残留**：`deleteQuarantineSessionPrepared` 让 SFTP 在批中跳过逐文件空目录校验，若阶段 A 通过后外部客户端向隔离目录植入未知文件，SFTP 会继续把文件改名进脏隔离区。
    3. **页面回执归属启发式与取消/断开丢失复核码**：`SyncPreviewDeleteTasks.belongsToCurrentDeleteRun` 依赖 `frame !== before && startTimeMs >= ...` 启发式，同毫秒旧帧改写会串味；且 `PARTIAL_FAILED` 发布后外层断开抛 `CancellationException`、或取消后断开抛 `Error` 时，页面拿不到本轮已发布的复核码与计数。
    4. **改名后 `Error` 未计入 `uncertain`**：`SyncDeleteLane` 逐项边界未在 `renameMayHaveRun == true` 且抛出 `Error` 时先登记 `uncertain` 与 `REMOTE_DELETE_FAILED`，导致致命兜底将该项算入 `notStarted`，掩盖潜在远端隔离残留。
- **决策**
  1. **采用方案 B（每运行 + 每 lane 独立隔离子目录）并取消 SFTP 会话级跳过**：
     - 隔离区布局升级为 `<远端根>/.sync-player-quarantine/<runId>/lane-<n>/<scanId>-<随机标识>`（`runId` 每次确认删除运行唯一，lane 序号从 0 起；无 lane 参数的独立调用回落到根下）。
     - 移除 `SftpFileClient.deleteQuarantineSessionPrepared` 与 `SftpQuarantineRequest.sessionPrepared`；SFTP（3 路）与 SMB（沿用 ADR-042 的 1 路）在每个文件改名前均执行 `requireEmptyDeleteQuarantine`，仅校验**本 lane 专属子目录**为空。每 lane 独立子目录彻底消除多 lane 互相看到在途隔离文件的自误判，同时保留逐项 fail-closed 保护。
  2. **阶段 A 严格只读 + 单写者建目录 + lane 复核**：
     - 阶段 A 全部 lane 仅执行只读 `verifyDeleteQuarantineClean()`（递归检查 `.sync-player-quarantine/` 树中无任何文件，零 `mkdir`、零 `rename`、零 `rm`/`delete`）。
     - 阶段 A 全部通过且未停派后，由 lane 0 顺序调用 `ensureDeleteQuarantineLanes(runId, laneIndices)` 创建 `<runId>/lane-<n>/`（每轮唯一路径、单写者，消除并发 `mkdir` 竞争）；随后每条就绪 lane 调用 `verifyDeleteQuarantineLaneEmpty(runId, laneIndex)` 复核本 lane 子目录为空后才进入阶段 B 消费。
  3. **扫描与存在性探针残留守卫递归适配（空子目录不算残留）**：
     - `SftpFileClient` / `SmbFileClient` 的 `listFiles`/`scanFiles` 与 `probePresence` 递归检查 `.sync-player-quarantine/`：**任意层级存在文件或非目录**（包括历史旧版扁平布局下直接位于根目录的文件与 `<runId>/lane-<n>/` 下的文件）均触发 `SCAN_QUARANTINE_BLOCKED` 与 E8；**空子目录**（正常运行留下的空 `<runId>/lane-<n>/`）不算残留，不阻断后续扫描或存在性探测。
  4. **按 `runId` 绑定页面终态回执（P1-C）**：
     - `SyncProgress` 携带 `deleteRunId`；执行器在进入外层断开清理之前已发布带 `deleteRunId` 的终态帧；页面侧 `belongsToCurrentDeleteRun` 改为精确匹配 `frame.deleteRunId == runId`（配合 `relationId`、`!isRunning` 与合法终态相位）。取消分支与通用异常分支均采纳匹配的本轮终态帧（`CANCELLED` / `PARTIAL_FAILED` / `FAILED`），恢复 `remoteDeleteReviewCode` 与计数；`CancellationException` 仍先传播，`CleanupBoundary` 合流规则不变。
  5. **改名后 `Error` 先计 `uncertain` 再重抛（P1-D）**：
     - `SyncDeleteLane` 在逐项捕获非 CE `Throwable` 时，若 `renameMayHaveRun == true`，先登记 `uncertain` 计数、`REMOTE_DELETE_FAILED` 复核码与延迟失败审计行，再原样重抛；`SyncDeleteExecutor` 致命兜底按 `totalActions - done - failed - uncertain` 计算 `notStarted`，不再把已登记 `uncertain` 项误计为 `notStarted`。
- **取舍**
  - **接受每文件多一次本 lane 子目录列表往返换取不可绕过的批中残留拦截**：相对 ADR-041 的 SFTP 会话级跳过，每个文件增加一次本 lane 空目录检查（`lstat`/`ls`），但换来 SFTP 3 路并发下既无自误判又能在批中第一时间拦截外部植入文件。
  - **空 `<runId>/lane-<n>/` 目录不作为残留且不做自动清扫**：沿用「应用不自动清理隔离区结构」的保守原则，通过递归守卫仅对文件/非目录阻断，避免正常运行留下的空子目录导致下一次扫描失败，同时保持对旧版扁平残留与嵌套残留的 100% 检出。
  - **保留 ADR-042 的 SMB 单 lane 并发度**：尽管 SMB 同样切到了 lane 子目录布局，本轮未放开 SMB 并发上限（仍保持 `DELETE_SMB_CONCURRENCY = 1`），控制变更面并避免在未做真机 SMB 并发压测前扩大传输层行为变化。
- **后果**
  - 正面：消除并行 `mkdir` 竞争与阶段 A 写副作用；SFTP 3 路并发在保留吞吐的同时恢复逐项 fail-closed 隔离区校验；取消/断开组合下页面稳定拿到精确归属本轮的复核码与计数；改名后 `Error` 正确体现为 `uncertain` 与 `REMOTE_DELETE_FAILED`。
  - 代价：SFTP 每个被删文件多一次本 lane 空目录检查往返；远端 `.sync-player-quarantine/` 下会累积空 `<runId>/lane-<n>/` 子目录（可由管理员随时安全清空，不阻塞扫描与后续删除）。
- **后续修订（第五轮复审 P1）**
  - **改名不确定标记的发布时机**：`SyncDeleteLane` 以 `withContext(attempt)` 安装本轮 `RemoteDeleteAttempt` 上下文，块内先 `ensureActive()` 再把 `attempt` 赋给异常处理可见的引用、随后调用传输层——取消若在块尚未执行时发生，异常处理看到的引用仍为空，不计 uncertain；`SftpFileClient` / `SmbFileClient` 在切换到 IO 调度器**之前**把 `renameMayHaveRun` 显式置 `false`，仅在 rename 调用前一刻置 `true`。取消若发生在调度器进入前（零网络 IO）不再被误计为 `uncertain`；方向仍是 fail-closed。
  - **子目录创建的错误分类**：仅「路径已存在且非目录」映射 `SCAN_QUARANTINE_BLOCKED`；权限/认证/传输/超时经 `classifySftpException` / `classifySmbException` 映射，未分类归 `REMOTE_DELETE_FAILED`，避免网络断连被误报成「隔离区残留需人工复核」。
  - **隔离区递归扫描与探针的取消传播**：递归守卫与 `probePresence` 的 catch 先 `ensureActive()`（置于类型判断之前），再返回 `SCAN_QUARANTINE_BLOCKED`，避免吞掉取消（红线 2）；扫描深度上限 `MAX_QUARANTINE_SCAN_DEPTH = 16`，超限按 fail-closed 阻断。
  - **SMB 清洁判定的 jcifs 语义适配与枚举完整性**：`SmbQuarantineOps.verifyClean` 不再把 `exists() == false` 当干净——jcifs `exists()` 吞 `UnknownHostException`，须用共享根 `listFiles(".sync-player-quarantine")` 复核；jcifs 零匹配返回**空数组**（`SmbEnumerationUtil.listFiles` 用 `List.toArray`，从不返回 `null`），查询失败抛异常并按 `SCAN_QUARANTINE_BLOCKED` fail-closed。递归清洁检查每层用两次独立枚举（`listFiles()` 与 `list()`）比对名字集合，因为 `DirFileEntryEnumIteratorBase.next()` 会吞掉后续分页的 `CIFSException` 并静默结束枚举；集合不一致或任一枚举失败即阻断。残留风险：若同一目录两次独立枚举都被服务端以相同方式截断，仍可能漏检；该情形只会让历史隔离残留延后暴露（改名目标含 `runId` 与随机标识，不会误删他人文件），下次阶段 A 再次校验时仍会阻断。
- **影响文件**：`sync/SyncDeleteExecutor.kt`（`QuarantinedRemoteDelete` 契约所在）、`sync/sftp/SftpFileClient.kt`、`sync/smb/SmbFileClient.kt`、`sync/SyncRemoteScanner.kt`、`data/model/SyncProgress.kt`、`sync/SyncProgressPublisher.kt`、`sync/SyncDeleteRunState.kt`、`sync/SyncDeleteLane.kt`、`sync/SyncEngine.kt`、`sync/SyncPreviewViewModel.kt`、`docs/specs/sync.md`、`DECISIONS.md`。

## ADR-044 合并扫描与计划模型统一：一次远端枚举互斥产出三类计划

- **状态** 已采纳。
- **日期** 2026-12-14。
- **背景**
  - 阶段 1 之前，镜像干跑（`dryRunLocked`）与双端删除复核（`dryRunDeleteReviewLocked`）是两次独立的远端枚举，各自维护 `toDownload`/`toDelete` 与授权登记；两份预览证据分别保存在 `latestMirrorPreviews[relationId]` 与单例 `latestDeletePreview`。
  - 两份计划互不相知：一个已进回收站、且远端仍是同版本的条目，在镜像干跑里按「本地非 VALID」被推导成 `DOWNLOAD`（把用户刚删掉的东西再拉回来），在删除复核里又是 `DELETE_BOTH`；`removeMirrorCopies` 则按整个 `localRemovals` 快照集删除，无法区分两类删除，存在误删风险。
  - 删除动作可以通过不带 `RunKey` 的 `setPendingTask` 落库，再被 legacy 的 `consumePendingTaskLocked` 消费，绕过确认计划。
- **决策**
  1. **单次枚举、同一 `relativePath` 三类互斥**（`SyncRemoteScanner.dryRunLocked(relationId, reviewPort)`，删除复核与镜像干跑共用）：
     - 对每个远端非目录条目经 `storagePaths.toLocalRelativePath` 找到本地行后**依序**判定：先 `DELETE_BOTH` 候选（`id ∈ getTrashed()`、`storageState == READY`、size 相等、mtime 截断到秒相等），再镜像对比（`DOWNLOAD`/跳过）。候选先过本地 final 探针，`IO_ERROR` 抛 `SyncException(STORAGE_ERROR, SCAN)` 触发 E8；`MISSING`/`SIZE_MISMATCH` **仍是** `DELETE_BOTH`，不进入 `DOWNLOAD`。
     - 远端仍在但版本不符（或非 `READY`）的回收站行不满足 `DELETE_BOTH` 条件，继续走镜像判定（`DOWNLOAD`/跳过）；本地有行（含回收站行）、远端无同路径且 `mediaKind != OTHER` → `DELETE_LOCAL`（完成清理、自愈）。
     - `DELETE_BOTH` 判定先于镜像对比，是保证「互斥」的唯一必要条件：候选行的 `storageState` 往往不是 `VALID`，若先做镜像对比必然同时产出 `DOWNLOAD`。
  2. **模型随计划扩成三组**：`DryRunResult(toDownload, toDelete, error, toDeleteBoth)`；`PendingSyncTask.toDeleteBoth`；`SyncPendingTaskManager` 以 `actionGroup` 0/1/2 分别持久化，`readExactRows` 逐组校验；`ConfirmedMirrorPlan` 把 `localRemovals` 拆成 `localMirrorRemovals`（仅 `DELETE_LOCAL`）与 `bothEndsRemovals`（仅 `DELETE_BOTH`），`PlanRowEvidence` 携带 `deleteAuthorization`，`deleteAuthorizationsMap()` 按动作提供授权映射。
  3. **引擎单入口**：`dryRunReview(relationId)` 收敛为单参，`latestMirrorPreviews` 与 `latestDeletePreview` 合并为 `latestPreviews[relationId]`；`verifyPlan` 对 `DELETE_BOTH` 追加 `matchesRemoval && isTrashed == true && deleteAuthorization != null` 校验；`dryRunDelete` 改读 `result.toDeleteBoth`。
  4. **删除不得绕过确认计划**：`consumePendingTaskLocked` 对含 `toDelete`/`toDeleteBoth` 的行一律拒绝（返回 `null`）；`setPendingTask` 在 `key == null` 且含删除动作时抛 `SyncException(SCAN_INCOMPLETE, SCAN)`。
  5. **E8 与授权收尾统一**：`CleanupBoundary.handling` 顺序清空 `toDownload`/`toDelete`/`toDeleteBoth`/`deleteAuthorizations` 再发布 `FAILED`；扫描入口与 `CancellationException` 分支均先清授权；`planReturned` 守卫在计划未实际交回时于 `finally` 回收授权。SCAN 审计日志先缓冲，进入 `CONFIRMING` 前统一 flush。
- **取舍**
  - **候选先过探针、`MISSING` 仍判 `DELETE_BOTH`**：回收站里的副本缺失不改变「远端仍是同版本」这一事实，更不应触发补下载；探针 `IO_ERROR` 则 fail-closed 整卷停派。
  - **`capturePlanVersion` 非 Ready 即 `STORAGE_ERROR`**：沿用阶段 1 删除复核的既有语义，不因合并而放宽。
  - **回收站行远端缺失仍产 `DELETE_LOCAL`**：远端已无对应文件时不再保留空悬回收站行，由镜像清理完成自愈；远端仍在但版本不符则回退镜像判定（`DOWNLOAD`/跳过）。
  - **不改 UI 与执行编排**：本阶段仅做 `SyncPreviewViewModel` 的编译所需最小适配（DELETE 模式读 `toDeleteBoth`，DOWNLOAD 模式仍只读 `toDownload`/`toDelete`）；双 Tab 与统一执行编排留给阶段 3/4。
- **后果**
  - 正面：消除「已回收站条目被镜像干跑重新下载」与「`removeMirrorCopies` 误删 `DELETE_BOTH` 快照」两类风险；每次预览只做一次远端枚举；删除动作无法再经 legacy 消费绕过确认。
  - 代价：每次干跑多读一次回收站集合（`getTrashed()`）与一次 final 探针；`DELETE_BOTH` 候选的最终探针失败会让整份计划按 E8 清空（保守，但可被用户重试）。
  - 后续演进：阶段 3 统一执行编排（下载与双端删除同轮）、阶段 4 预览页双 Tab 改造。
- **影响文件**：`sync/SyncRemoteScanner.kt`、`sync/SyncEngine.kt`、`sync/ConfirmedMirrorPlan.kt`、`sync/SyncPendingTaskManager.kt`、`sync/SyncPreviewViewModel.kt`（仅签名适配），`docs/specs/sync.md`。

## ADR-045 阶段 3：同步与双端删除统一执行编排

- **状态** 已采纳（取代 [ADR-004](#adr-004-双队列独立实例策略) 的双队列拆分与进程内 `SyncPreviewDeleteTasks` 入口；承接 [ADR-042](#adr-042-双端删除并发度按协议区分sftp-3-路smb-固定单-lane)、[ADR-043](#adr-043-方案-b每-lane-独立隔离子目录阶段-a-只读与删除运行-id-回执绑定) 与 [ADR-044](#adr-044-合并扫描与计划模型统一一次远端枚举互斥产出三类计划)）。
- **日期** 2026-12-14。
- **背景**
  - 阶段 2（ADR-044）已把干跑合并为单次远端枚举并互斥产出 `DryRunResult(toDownload, toDelete, error, toDeleteBoth)`，`PendingSyncTask` 与 `SyncPendingTaskManager` 也已支持 `actionGroup = 0/1/2` 落库，但执行路径仍分裂为两套：
    1. 镜像同步（`DOWNLOAD` + `DELETE_LOCAL` 尾段）经 `SyncPreviewViewModel.submitPlan` → `SyncService` 前台服务 → `SyncServiceDrainCoordinator` → `SyncEngine.consumeAndExecute(key: RunKey)` → `SyncDownloadPipeline`；而 `consumeAndExecute(key)` 在 `markRunning` 前显式拒绝含 `toDeleteBoth` 的任务（`SCAN_INCOMPLETE`）。
    2. 双端删除（`DELETE_BOTH`）仍走进程内单例 `SyncPreviewDeleteTasks`（`@PreviewDeleteScope` 协程）→ `SyncEngine.executeConfirmedDeleteWithResult` → `SyncDeleteExecutor`，需要用户「先删一遍、再同步一遍」，且维护两套独立的进度/终态恢复与取消机制。
  - 需要在不削弱一次性授权、remote-first、隔离区熔断与配置写互斥的前提下，将三类动作收敛到单一 `RunKey` + `SyncService` 执行管线。
- **决策**
  1. **单一执行入口（`RunKey` + `SyncService`）**：
     - 移除 `SyncEngine.consumeAndExecute(key)` 在 `markRunning` 之前对 `toDeleteBoth` 的拒绝分支。
     - `SyncPreviewViewModel.submitPlan` 对所有确认后的计划（仅删除、仅下载/本地清理、或三类混合）统一组装含 `toDownload`、`toDelete`、`toDeleteBoth` 且绑定 `RunKey` + `ConfirmedMirrorPlan` 的 `PendingSyncTask`，落入 `pending_sync_action` 后经 `SyncService.start(context, key)` 串行执行，并统一经 `SyncEngine.runReceipts` 按完整 `RunKey` 接收终态回执。
     - 删除旧进程内删除路径：`SyncPreviewDeleteTasks`、`@PreviewDeleteScope`、`di/PreviewDeleteScopeModule`（及 `PreviewDeleteScopeModuleTest`）与 `SyncEngine.executeDelete` / `executeConfirmedDeleteWithResult`。
     - `SyncEngine.setPendingTask`（无 `RunKey` 且含删除动作拒绝）与 `SyncPendingTaskManager.consumePendingTaskLocked`（legacy 消费拒绝含删除动作的行）维持不变，**绝不恢复任何无 `RunKey` 即可删除的路径**；进程重启后 `SyncService`（`START_NOT_STICKY`）仍不自动重放。
  2. **统一管线顺序与配置锁分段**：
     - `SyncEngine.runPipeline` 按「`DELETE_BOTH`（`executeDeleteBothPhase`）→ `DELETE_LOCAL` → `DOWNLOAD`（后两者由 `SyncDownloadPipeline.executeSyncLocked` 在空间预检通过后顺序执行）」顺序执行。
     - `executeDeleteBothPhase` 沿用 ADR-040：整段持有 `SyncConfigurationWrites.mutex`，先复核 `configuration.isCurrent()`（若配置已漂移则设 `reviewFailed = true`、`decidedCode = SCAN_INCOMPLETE`、上报整轮 `notStarted` 并立即短路，不进入执行器或下载管线），再以 `plan.deleteAuthorizationsMap()`、`ConfirmedRemoteDeleteGuard` 与 `confirmedBothStoragePort` 调用 `SyncDeleteExecutor.executeDeleteRunLocked`。
     - `DELETE_BOTH` 阶段结束后释放 `SyncConfigurationWrites.mutex`；仅当返回 `SyncRunOutcome.SUCCESS` 且存在后续 `toDelete` / `toDownload` 时，才将 `priorDoneCount = deleteOutcome.counts.done` 传入 `SyncDownloadPipeline.executeSyncLocked`（维持 ADR-017 分段持锁，预检通过后先执行 `DELETE_LOCAL` 镜像清理并保留其完整远端快照/目标版本/本地版本复核与 fail-closed 语义，再转入 `DOWNLOAD` 分卷下载）。
  3. **保守短路与三类动作计数归并（`combineDeleteBothCounts`）**：
     - `DELETE_BOTH` 阶段内沿用 `SyncDeleteExecutor` 的阶段 A/B 与熔断语义（`uncertain` / `SCAN_QUARANTINE_BLOCKED` / `AUTHENTICATION_FAILED` / `HOST_KEY_MISMATCH` 停派）。任一失败、部分失败、熔断或配置漂移均**立即短路，绝不启动 `SyncDownloadPipeline`**。
     - `RunCounts` 汇总三类动作：仅 `DELETE_BOTH` 透传执行器计数；全量成功进入下一阶段前暂记后续为 `notStarted`，再由 `SyncDownloadPipeline` 叠加 `priorDoneCount`（下载阶段预检失败、异常或致命兜底时保留已完成数，并与失败 / 不确定 / 被扣住项一起按 `decidedOutcome` 统一映射终态）；取消时未开始动作全记 `notStarted`；`DELETE_BOTH` 至少尝试 1 项后失败/熔断短路时，后续 `DELETE_LOCAL` 归入 `held`、后续 `DOWNLOAD` 归入 `notStarted`（`decidedOutcome` 判 `PARTIAL_FAILED`）；阶段前失败（零动作尝试）整轮全记 `notStarted`（判 `FAILED`）。结构化错误码全程不回退 `Throwable.message`（红线 5）。
      - **失败终态跨渠道同一映射**：执行器通用失败分支（逐项 try 之外逃出的普通异常）与下载管线的 `finishException` / `finishFatal` 都以本轮运行计数调用同一 `decidedOutcome`（已有完成、失败、不确定或被扣住的项 → `PARTIAL_FAILED`，零动作尝试 → `FAILED`），进度相位、`lastSync` 快照与回执共用同一结果；执行器的 `Throwable` 兜底保持 `FAILED`。历史审计行的 `FAILED` 词汇不变（不新增 `PARTIAL_FAILED` 行）。
  4. **单一进度流与取消优先**：
     - `SyncDeleteExecutor.executeDeleteRunLocked` 通过 `DeleteRunOptions(overallTotalFiles, hasFollowUp, runOwner, publishCounts)` 衔接 `SyncProgressPublisher`：统一运行内 `overallTotalFiles = task.actionCount` 覆盖整轮总项数；当 `hasFollowUp == true` 且双端删除全量成功时，`finishDelete` 保持 `isRunning = true`、`phase = SyncPhase.DELETING` 且跳过本阶段终态 `lastSync` 快照与旧日志清理（交由后续下载管线统一落终态），避免双套并行进度或双份终态；失败、熔断或取消时仍按既定规则直接发布终态并写快照。若在跨阶段交接或下载预检中发生取消或普通异常，`SyncEngine.executeQueuedRun` 的 CE / Exception 收尾边界经 `SyncProgressPublisher.finishClaimedRun` 终结仍在运行的进度帧（发布 `CANCELLED` / `PARTIAL_FAILED` / `FAILED`、`isRunning = false` 并保留已完成计数），防止预览页停留在 `DELETING` 拒绝再次扫描。
     - `CancellationException` 在删除阶段、下载阶段与 RunKey 收尾中均优先传播（红线 2）；`SyncEngine.activeRunKey(relationId)` / `activeRunIsDeleteOnly(relationId)` 供预览页同进程重进时重连运行态。
- **取舍**
  - **在 `SyncDownloadPipeline` 内将 `DELETE_LOCAL` 前置于 `DOWNLOAD`**：`removeMirrorCopies` 仅依赖 `plan.localMirrorRemovals` 与 `remoteScanner.withCompleteRoot(scope)` 的完整远端快照/目标版本/本地版本复核，不依赖下载产出的状态；前置后整轮严格遵守 `DELETE_BOTH → DELETE_LOCAL → DOWNLOAD` 的目标顺序，且保留全部复核与 fail-closed 语义（空间预检仍先于变更动作执行，预检失败保持 `held`）。
  - **接受 `DELETE_BOTH` 落 `pending_sync_action` 行**：ADR-004 曾担心落表导致重启重放；自 ADR-023 / ADR-044 起 `pending_sync_action` 的破坏性行已由三道守卫锁定（仅 `RunKey` 消费、内存 `ConfirmedMirrorPlan` 与 `latestPreviews` 一次性身份核验、legacy 入口拒绝），重启后表内残行无法在无 `RunKey` 时被重放，换取的是单队列前台服务托管、统一取消、统一紧急收尾（ADR-027 补记）与零重复入口。
  - **不在阶段 3 改动预览页双 Tab UI**：`SyncPreviewScreen` 与现有 `DOWNLOAD` / `DELETE` 双模式交互保持编译与功能兼容，混合提交的 UI 呈现留给阶段 4。
- **后果**
  - 正面：用户确认一次即可按序完成 `DELETE_BOTH` 与后续镜像同步；消除两套删除入口、两套进度归属与 `PreviewDeleteScopeModule`；双端删除统一获得前台服务托管、RunKey 紧急收尾与 `StaleGenerationSweeper` 世代清扫。
  - 代价：同进程离开再重进已完成的预览页时，不再从内存 `SyncPreviewDeleteTasks.runs` 回显已结束的历史删除卡片（正在运行中的任务仍通过 `activeRunKey` 重连并接收回执）；`SyncPreviewViewModel` 的页面级取消统一走 `SyncService.stop(context, key)`。
  - 残余风险：UI 层在阶段 4 改造前仍按 `DOWNLOAD` / `DELETE` 模式分别投影预览动作，端到端“单次勾选三类混合提交”的完整 UI 流程将在阶段 4 暴露并做真机冒烟；本次验收在 JVM 单测与静态门禁下完成，尚未做真机前台服务跨阶段（`DELETING → DOWNLOADING`）与取消冒烟。
- **影响文件**：`sync/SyncEngine.kt`、`sync/SyncDeleteExecutor.kt`、`sync/SyncDownloadPipeline.kt`、`sync/SyncProgressPublisher.kt`、`sync/SyncPreviewViewModel.kt`、`di/PreviewDeleteScopeModule.kt`（删除）、`docs/specs/sync.md`、`docs/specs/architecture.md`、`ARCHITECTURE.md`、`DECISIONS.md` 及对应单测。

## ADR-046 仓库迁移：GitHub 公开发布，历史重置为单提交

- **状态**：已采纳
- **日期**：2026-12-19
- **背景**：仓库原托管在私有 Gitea。历史里混有内网地址与机器路径（早期发版脚本、CI 配置、agent 工具的项目上下文），并跟踪了只对本人有意义的过程文档（`todo.md`、`docs/{reviews,analysis,ocmar,automatic}`、`.sisyphus/`）。目标是把主远端迁到 GitHub 并公开，同时不泄露内部信息、不打断「版本号由 git 派生」的模型。对全历史的扫描未发现凭据或私钥。
- **决策**：
  1. 公开仓库的历史从 1 个提交重新开始（orphan 提交，树 = 清理后的工作树）；GitHub 的 `main` 强制覆盖，旧 tag 与旧 Release 一并移除。
  2. 远端：`origin` = GitHub；旧 Gitea 保留为私有归档远端（`gitea`），本地另留 `archive/pre-github` 分支。旧历史、148 个 tag 及其 changelog（只存在于 tag 注解）只保留在归档中。
  3. `versionCode` 改为 `versionCodeBase(1303) + rev-list --count HEAD`。1303 是重置前旧历史的提交数（v13.7.1 的 code），新包恒高于任何已安装版本，可直接覆盖安装。
  4. 过程文档不随公开仓库发布；仓库内不写死机器路径（`scripts/env.sh` 沿用环境变量、否则探测常见安装位置）；发版的 Release 步骤改用 GitHub CLI，幂等 / 不自动删附件 / 回读校验 / 不回显 token 的约束不变。
  5. 许可证 Apache-2.0；随包分发的第三方组件列于 `NOTICE`（jcifs-ng 为 LGPL-2.1）。
- **放弃的方案**：
  - `git filter-repo` 保留 1303 个提交：要逐类清洗路径与地址；剪掉只改过程文档的提交后 `rev-list --count` 缩水、versionCode 倒退，仍得引入基线——剩余收益只有「公开提交历史」，对单人项目不值这份风险。
  - 只重写 `main`、保留旧 tag：tag 指向的旧提交会连同旧历史一起留在公开仓库，等于没有清理。
- **后果**：
  - 正面：公开面最小且可审（单提交的树即全部内容）；版本模型不变，只多一个只增不减的基线。
  - 代价：本文件旧条目引用的提交号与过程文档路径在公开仓库中不可解析（见文首「引用说明」）；重置后的第一次发版，自动 changelog 只含初始提交之后的提交，版本说明需手工补充；GitHub 上旧的 Release 资产需另行归档。
  - 需要守住的不变量：`versionCodeBase` 只增不减；`origin` 必须指向 github.com（`release.sh` 从 `origin` 推导发布坐标）；归档分支、归档远端与 bundle 不得推到公开远端。
- **影响文件**：`app/build.gradle.kts`、`scripts/release.sh`、`scripts/env.sh`、`scripts/setup-signing.sh`、`.gitignore`、`docs/release.md`、`README.md`、`LICENSE`、`SECURITY.md`、`NOTICE`
- **修订（2026-12-19 同日）**：私有 Gitea 仓库已删除，旧历史不再保留任何归档——归档远端、本地 `archive/pre-github` 分支与 bundle 均已清除，148 个旧 tag 及其 changelog、GitHub 上旧的 Release（v13.2.0）及其资产随之不存在。上文决策第 2 条中关于归档的表述，以及「后果」里的「旧的 Release 资产需另行归档」与「归档分支、归档远端与 bundle 不得推到公开远端」，自本修订起作废（已无归档可推）。强推覆盖掉的旧提交对象在 GitHub 回收之前仍可能按提交号访问，需联系 GitHub Support 才能立即清除。

## ADR-047 发布签名凭据改读跨应用共享条目 `android/release-shared/*`

- **状态**：已采纳
- **日期**：2026-12-19
- **背景**：`scripts/setup-signing.sh` 自引入起读的是本项目专属前缀 `sync-player/release/*`，但这组条目从未入过密码库。
  实际的 keystore 与口令一直在 `android/release-shared/*`（家族各项目共用的发布签名；已发布包的证书即出自它）。
  `local.properties` 此前是手工写入的，所以发版一直正常，恢复链路（`pass → setup-signing.sh → local.properties`）
  却是断的：ADR-046 之后签名完全依赖这条链路，`local.properties` 一旦被仓库操作误清，就无法再发版。
- **决策**：
  1. `PASS_PREFIX` 改为 `android/release-shared`，与家族其它项目同一约定。「单一凭据源」判定不变：一旦 `pass`
     命中 store-file，四个字段都只从 `pass` 取；否则整体回退平文件，不做逐字段拼接。
  2. 不保留本项目专属条目作为第二来源。签名身份必须与已发布包一致，多一个来源就多一条「悄悄换钥匙」的路径。
  3. 新增 `scripts/setup_signing_test.sh`（桩 `pass` + 临时目录里的脚本副本，不读真实密码库、不碰仓库里的
     `local.properties`），覆盖四个场景：共享条目齐备、只有旧条目（必须 fail-closed 且不写文件）、共享条目
     缺口令、回退平文件。与 `release_keep_check_test.sh` 一样手工跑，不接入 `check.sh`。
- **放弃的方案**：
  - 往密码库里补一组 `sync-player/release/*`：多一份口令副本、多一处轮换点，且与家族约定背离。
  - 在本脚本里钉死证书 SHA-256（家族部分项目这么做）：能把「取错 keystore」也拦下，但指纹校验属于发版门禁的
    职责而不是凭据搬运的职责；`setup-signing.sh` 只搬凭据，指纹校验待发版门禁统一时再议。
- **后果**：
  - 正面：恢复链路重新可用；签名身份不变——四个值与原 `local.properties` 逐字节相同，已发布包的证书不变。
  - 代价：keystore 是共享的，口令轮换后家族各项目都要重跑各自的注入脚本；密码库里没有共享条目的机器上，
    只能用平文件 fallback。
  - 需要守住的不变量：`PASS_PREFIX` 与家族约定一致；只有旧条目时必须失败而不是回退。
- **影响文件**：`scripts/setup-signing.sh`、`scripts/setup_signing_test.sh`、`docs/release.md`

## ADR-048 图片缩略图纳入文件夹缩略图马赛克

- **状态**：已采纳（取代 U2-4b 的「图片没有缩略图，必须排除」前提）
- **日期**：2026-12-20
- **背景**：文件夹网格项的缩略图是至多 9 格的马赛克：`BrowseItemBuilder` 从全深度后代候选 `descendantVideoStats` 里按名称序过滤出 id 写入 `BrowseItem.videoItemIds`，`FolderGridItem` 再经 `MediaUris.thumbUri` 逐格加载。U2-4b 当初只取视频扩展名（`isVideoFile`），理由是 DAO 行里混有 `mediaType = IMAGE` 的行，而图片没有缩略图文件，进了马赛克只会渲染成灰格。这个前提已不成立：图片入库后由 `ImageMetadataExtractor` 走与视频相同的缩略图链路（`storagePort.writeThumb`）写入缩略图文件。结果只剩图片的文件夹一直是占位文件夹图标。
- **决策**：马赛克候选 = 视频扩展名 ∪ 图片扩展名（`isMediaByName`），其余不变——仍从按名称序排列的全深度后代里取前 9 个 id；`isVideoFile` 的语义不动，子文件夹的视频 / 已播放计数、筛选与排序仍只认视频；非媒体行继续排除。
- **放弃的方案**：
  - 为图片单开一组 `imageItemIds`、在 UI 层与 `videoItemIds` 合并：加载路径完全相同，多一个字段只多一处合并逻辑。
  - 先铺满视频、不足再补图片：会打破「按名称序」的确定性，同一文件夹新增一个视频就整格重排。
- **后果**：
  - 正面：纯图片文件夹有了缩略图，图文混排目录的马赛克更贴近内容；改动只在候选过滤一处。
  - 代价：`descendantVideoStats` / `videoItemIds` 名字里的 video 已不准确（实际承载视频 + 图片），本次不改名以控制变更面；图片很多的文件夹可能整格都是图片。
  - 需要守住的不变量：`videoItemIds` 只服务缩略图马赛克，任何「视频计数 / 已播放」判断不得改读它；马赛克 id 的数量上限仍是 9 且顺序确定。
- **影响文件**：`browser/BrowseItemBuilder.kt`、`data/model/BrowseItem.kt`、`browser/BrowseItemBuilderTest.kt`

## ADR-049 同步预览合并为单一计划：下载、移除副本与永久删除一次确认

- **状态**：已采纳（完成 [ADR-044](#adr-044-合并扫描与计划模型统一一次远端枚举互斥产出三类计划) / [ADR-045](#adr-045-阶段-3同步与双端删除统一执行编排) 预留的阶段 4；取代 `SyncPreviewScreen` 的下载 / 删除双 Tab 与 `SyncPreviewViewModel` 的 `SyncMode`）
- **日期**：2026-12-20
- **背景**：ADR-044 已把干跑合并为一次远端枚举并互斥产出三组计划，ADR-045 又让三组动作在同一个 `RunKey` 下按 DELETE_BOTH → DELETE_LOCAL → DOWNLOAD 顺序统一执行；但预览页仍停在阶段 2 的形态：下载 / 删除两个 Tab 各自只投影一组计划，`SyncMode` 贯穿扫描、提交、运行态与错误映射，Tab 选择还要靠 `previewMode` 回显保住。引擎早已能一次执行混合计划，预览页却从不把混合计划交给它——「下载新增文件并清掉回收站」要切 Tab、扫描、确认、执行各两轮。
- **决策**：
  1. **一个计划**：`SyncPreviewViewModel.Plan` 同时持有下载、永久删除（`DELETE_BOTH`）与移除本机副本（`DELETE_LOCAL`）三组动作；`PlanSummary` 去掉 `mode`，新增 `permanentCount` / `permanentSize`（`deleteCount` / `deleteSize` 仍是两类删除的合计，移除副本 = 差值）。一次扫描 → 一张列表 → 一次确认 → 一个 `RunKey`。
  2. **删除模式概念**：`SyncMode`、`syncMode`、`setSyncMode`、`isDeleting`、路由参数 `initialTab` 与 `previewMode` 回显全部移除，预览路由只剩 `relationId`；`Submitting` / `Running` / `Cancelling` 不再携带 mode，页面级忙统一看 `isSyncing`。
  3. **列表分三段**：下载 → 永久删除 → 移除本机副本（与引擎执行顺序一致），永久删除项用 `DeleteForever` 图标且不带删除线，移除副本项保留删除线；空段不渲染。
  4. **文案与危险色按计划内容决定**：执行 / 确认按钮文案由纯函数 `executeLabel(summary)` 按计划里实际存在的动作组合选资源（七种文案）；只有计划含永久删除时才用危险色与 `sync_preview_delete_warning`，否则用 `sync_preview_remove_local_warning`。
  5. **确认门不变**：直通提交或进入确认对话框仍由 `requestExecute()` 判定，`confirmExecute(planId)` 核对计划 id 后才提交；两者由返回 `SyncMode?` 改为返回 `Boolean`，Screen 只用它决定是否触发后台同步请求（原返回值也只被当作「是否为空」使用）。提交时的 `SyncOperation` 取 `DELETE`（计划只有删除）或 `DOWNLOAD`（其余），引擎执行顺序与守卫不变。
  6. **扫描中取消**：扫描进行中取消 = 作废本次扫描（代次加一、清空已存勾选）并回到 `Idle`，不再有「切 Tab 顺手取消」这条隐式路径；`RunningContent` 只在 `DOWNLOADING` 阶段渲染进度卡，`DELETING` 等准备阶段渲染 spinner 与阶段文案。
- **放弃的方案**：
  - 保留双 Tab、仅在提交时合并：两个 Tab 各有勾选与确认门，跨 Tab 合并的状态机比单计划更复杂；Tab 存在的唯一理由（一次只能跑一类动作）已被 ADR-045 消除。
  - 三组动作扁平混排不分段：永久删除与移除副本风险等级不同，混排后难以一眼核对最危险的一组。
  - 重连时继续用 `activeRunIsDeleteOnly` 决定页面形态：合并后一次运行本来就同时含下载与删除，「纯删除运行」不再是页面需要区分的状态。
- **后果**：
  - 正面：一轮完成「下载 + 清理」；勾选、排除、重校验、确认只有一套状态；导航不再携带 `initialTab`；少一组「按模式各写一遍」的终态与文案分支。
  - 代价：`SyncEngine.activeRunIsDeleteOnly(relationId)` 失去唯一调用方——本次按最小改动面保留函数本体（引擎不在改动范围内），留待下一轮清理；永久删除项不再有独立页面，靠分段小标题与图标区分。
  - 需要守住的不变量：预览页确认仍是破坏性动作的唯一入口（无 `RunKey` 不执行）；行身份核验与一次性 `ConfirmedMirrorPlan` 消费不变；E8 清空三组计划；取消先传播。
- **影响文件**：`sync/SyncPreviewViewModel.kt`、`sync/SyncPreviewScreen.kt`、`navigation/Route.kt`、`navigation/AppNavHost.kt`、`res/values/strings.xml`，及 `SyncPreviewViewModelTest`、`SyncPreviewExecuteLabelTest`、`SyncPlanReviewComposeTest`、`SyncRunningContentComposeTest` 与三个 RunKey 特征测试

## ADR-050 删除阶段进度按已完成路径计数，并在进度卡展示

- **状态**：已采纳
- **日期**：2026-12-20
- **背景**：从下载页运行「移除本机副本 + 下载」时，`SyncEngine.removeMirrorCopies` 的 DELETE_LOCAL 循环只调用 `SyncProgressPublisher.markDeleted`，没有 `beginDelete`/`endDelete`；发布器在「仅路径集变脏」时只发布 `completedPaths`，不触碰 `completedFiles`。初始帧写出 `0 /（下载数 + 删除数）` 后，整个删除阶段卡片停在 0，直到 `enterDownloadPhase` 才跳变。约 5000 删除 + 5000 下载的实测中，已删除四千余个文件时界面仍显示 0，被误判为卡死而中止重启。
- **决策**：
  - 发布器侧修复：仅路径集变脏的发布把 `completedFiles` 抬到 `max(已发布, completedPaths.size)`，只升不降。
  - `RunningContent` 在 `DELETING` 阶段也渲染进度卡：只有文件计数与阶段标签，不显示字节行；停止中回到不定进度指示器。修订 [ADR-049](#adr-049-同步预览合并为单一计划下载移除副本与永久删除一次确认) 中「仅下载阶段渲染进度卡」的一条。
  - 停止优先于阶段：`Cancelling` 期间下载、删除两个阶段都回到不定进度指示器 + 停止文案，不再渲染进度卡（此前下载阶段停止时卡片会停在旧进度、没有停止反馈）。
- **取舍**：没有在引擎循环里补 `beginDelete`/`endDelete`——同一删除动作在 executor 路径会被计数两次，且 fail-closed、两阶段提交所在的引擎代码不应为显示问题被触碰；没有同步 `stageCompletedFiles`，因为 DELETE_BOTH → DELETE_LOCAL 交接时 stage 归零而路径集包含上一阶段。
- **需要守住的不变量**：计数只升不降；终态仍由 `finishRun` / `finishCancellation` 的权威路径写入精确值；E8 与删除 fail-closed 不变。
- **影响文件**：`sync/SyncProgressPublisher.kt`、`sync/SyncPreviewScreen.kt`，及 `SyncProgressPublisherTest`、`SyncRunningContentComposeTest`；`docs/specs/sync.md`

## ADR-051 图片提取 EXIF 先于缩略图并按方向转正，失败延后收敛

- **状态**：已采纳
- **日期**：2026-12-20
- **背景**：图片缩略图不跟随 EXIF 方向（竖拍照片在网格里横躺），而查看页正确。根因是 `ImageMetadataExtractor.extractAndSave` 的 pass 顺序为 bounds → 缩略图 → EXIF：解码发生在读到方向之前，`BitmapDecoder.decodeSampled(stream, sampleSize)` 也没有方向参数；读取到的 `orientation` 只用来换算 DB 宽高，缩略图字节早已落盘。
- **决策**：
  1. **换序**：bounds → EXIF（拍摄时间 + 显示方向）→ 缩略图。`ExifDateReader.readTags` 返回 `ExifTags(dateTaken, orientation)`（替代只返回日期的 `readDateTaken`），解码层 `BitmapDecoder.decodeSampled(stream, sampleSize, orientation)` 按 orientation 构造 `Matrix`（`BitmapFactoryDecoder.orientationMatrix`：3 / 6 / 8 用 `setRotate`，2 / 7 / 4 / 5 用 `setPolyToPoly`，未知值不变换）；`BitmapFactoryDecoder` 的 DI 绑定随既有端口一并放在 `di/MediaBindingsModule.kt`。
  2. **提交显示宽高**：方向 5–8 时存储宽高互换，DB 写入显示宽高；采样率仍按存储宽高计算（`computeInSampleSize` 对 w/h 对称）。
  3. **失败延后收敛**：EXIF 读取失败（null 流 / `OutOfMemoryError` / 异常）记为 `ExifRead.failure` 但**不早退**，缩略图照常落盘（方向未知 ⇒ 原像素），之后才抛出、按提取失败处理（既有列值保留）。`CancellationException` 在记失败之前单独 rethrow，绝不拖到缩略图之后。
  4. **缩略图写入失败的语义不变**：仍在同一个提取保护区内，写失败 = 提取失败。
- **放弃的方案**：
  - 缩略图落盘后、提交 DB 前再读 EXIF 并按需重写缩略图：每张方向非 NORMAL 的图片要解码两次，且两阶段提交（tmp → finalize）要为同一 id 走两遍。
  - EXIF 读取失败即早退（不再写缩略图）：会让 GIF / BMP / HEIC 这类解析不了 EXIF 的格式整体失去缩略图，是行为回退。
  - 让查看页复用缩略图的转正逻辑：查看页按原图分辨率独立解码，缩略图路径只服务网格与预览，两者合并会把网格的内存上限带进查看页。
- **后果**：
  - 正面：缩略图与查看页方向一致；缩略图/DB 宽高/查看页三者对同一张图给出相同的显示尺寸。
  - 代价：EXIF pass 从缩略图之后挪到之前，「EXIF 失败仍写缩略图」这一可观察结果需要显式的延后收敛分支来保持；每遍流仍是各自重开（加密流不可 reset），流开销不变。
  - 已知缺口：HEIC 的方向在容器层（`irot`），不在 JPEG EXIF 段，当前读不到 ⇒ 按原像素落盘；已入库的行不会被自动重做（「重建元数据」只收 `width == null` 的行），修复只对新下载 / 新扫描的图片生效。
  - 需要守住的不变量：CE-first；缩略图写入经 `SyncStoragePort`（不变量 7）；删除与两阶段提交不涉及。
- **影响文件**：`sync/ImageMetadataExtractor.kt`（含薄层 `BitmapDecoder` / `BitmapFactoryDecoder` / `ExifDateReader` / `AndroidExifDateReader`）、`di/MediaBindingsModule.kt`，及 `ImageMetadataExtractorTest`、新 `BitmapFactoryDecoderTest`；`docs/specs/storage-security.md`、`SMOKE_TESTS.md`

## ADR-052 镜像删除的缺席证明改用完整远端根索引，空列表与不完整枚举不作为删除依据

- **状态**：已采纳
- **日期**：2026-12-20
- **背景**：`DELETE_LOCAL`（含下载阶段的镜像清理尾扫）用逐个 `probePresence(relativePath)` 判断本地行在远端是否还在：每个文件一次远端往返（5000 行即 5000 次），而且「探测不到」可能是瞬时错误被归一化成缺席；枚举本身也没有完整性证据——符号链接被静默跳过、共享根被挂成空目录时「空列表」会推导出整库 `DELETE_LOCAL`。
- **决策**：
  1. 干跑与尾扫共用 `CompleteRemoteRoot`（媒体条目 + 阻断路径的内存索引，暂存只存这两样）。本地行仅当 `presence(远端相对路径) == ProvenAbsent` 才计划 / 提交镜像删除；`Present` 或 `Unknown`（端点路径别名、阻断子树、非规范路径、SMB URL 元字符）一律不计划 / 记 `held`。
  2. 空列表保护：远端一个媒体都没有却推导出删除 ⇒ 干跑抛 `RemoteScanIncompleteException` 走 E8；尾扫整批 `held` + `SCAN_INCOMPLETE`。远端与本地都为空仍是无动作。
  3. 尾扫时计划里的 `DOWNLOAD` 版本与索引不符同样整批 `held`。
  4. 传输层枚举完整性：扫描根先复核为目录；每个目录枚举两遍、名字集合不一致即 `RemoteScanIncompleteException`；符号链接与「和媒体文件同名的目录」登记为阻断路径（不递归、不算文件）；其它类型条目按扫描未完成处理。
  5. `probePresence` 实现与直测保留（协议层的存在性分类仍有独立价值），但引擎不再调用它作为删除依据。
- **放弃的方案**：
  - 继续用 `probePresence` 但加重试 / 多数表决：仍是 O(n) 次远端往返，且瞬时错误与真缺席无法区分。
  - 只比较「远端媒体数量」之类的启发式：数量相同不代表路径相同。
  - 遇到空远端时弹确认框让用户决定：确认框本身是 E8 禁止的「部分快照推导删除」入口，且 5000 个文件的确认没有信息量。
- **后果**：
  - 正面：删除判定从 O(n) 次远端往返降到一次枚举；枚举不完整时 fail-closed。
  - 代价：远端真的被清空（或共享根填错）时，本地副本不再自动清理，整次扫描报 `SCAN_INCOMPLETE`——需要在远端恢复后重新扫描；符号链接、媒体同名目录之下的本地行永远不会被判缺席（保留，需手动处理）；每个目录多一次枚举，目录列表往返约翻倍（内存不变）。
  - 需要守住的不变量：E8（空列表保护并入其下）；删除 fail-closed；CE 先传播；两阶段提交不涉及。
- **影响文件**：`sync/RemoteFile.kt`（`blockedSubtree`）、`sync/RemoteFileClient.kt`、`sync/SyncRemoteScanner.kt`（`CompleteRemoteRoot`、`readCompleteScan` 及拆出的 `appendStagedEntries` / `markStagingFailed`）、`sync/SyncEngine.kt`（`removeMirrorCopies`）、`sync/sftp/SftpFileClient.kt`、`sync/smb/SmbFileClient.kt` 与拆出的 `sync/smb/SmbRecursiveListing.kt`（`listSmbTree`，原 `listFilesRecursive`），及 `CompleteRemoteRootPresenceTest`、测试支撑 `CompleteScanTestSupport.kt` 与引擎 / 取消 / 自愈回归用例；`docs/specs/sync.md`、`ARCHITECTURE.md`

## ADR-053 同步只接受整份计划，文件管理独立多选

- **背景**：同一同步关系以各端收敛为目标。保留部分动作会使预览、待执行行和实际收敛范围不同。
- **决定**：预览只读，确认与执行绑定同一轮完整证据。含删除或证据过期时重扫，出现差异先回到完整预览，用户再次提交时才确认。关闭确认后再次执行必须重验。消费时校验动作集与证据行完全一致。重建不恢复旧版排除项。
- **取舍**：用户可取消、修改源数据后重扫，无法仅执行某个分组。运行中的取消、失败、暂缓和逐文件保护仍可能留下未完成项，下一次完整扫描负责收敛。文件浏览及搜索的多选只作用于日常管理，不向同步传递选择集合。

## ADR-054 悬浮栏统一管理安全区域和正文采样

- **背景**：各页面在 Material 顶栏外绘制玻璃时，默认系统边距被包含在材质内部。正文外部的留白又使部分栏位只能采样静态背景。
- **决定**：页面框架负责玻璃外侧的安全区域、独立间距和正文采样。栏内控件关闭默认窗口边距，滚动内容自行消费框架传入的首尾留白。独立窗口与媒体控件使用单独的材质策略。
- **取舍**：每个启用采样的页面保留一个正文图层。列表项不逐个模糊，播放器不读取视频帧，降低滚动和播放时的绘制成本。布局和材质分别验证，正式窗口继续禁止截屏。

## ADR-055 允许系统截屏和录屏

按用户要求取消 ADR-054 中的正式窗口截屏限制。主窗口不再设置 `FLAG_SECURE`，应用锁仍控制业务内容的显示。解锁后可截取当前画面，录屏和系统任务预览也可能记录可见内容。

## ADR-056 自定义三槽位图片翻页与原子提交

- **状态**：已采纳
- **日期**：2027-01-01
- **背景**：图片查看器同时承载缩放 / 平移、连续跟手的左右翻页、放大贴边后的越界移交、下拉退出与分享。若把水平翻页交给通用分页组件，指针输入会分散在分页容器与缩放/平移手势之间：连续越界、贴边移交、边界阻尼、双指接管回位、按下停止滑行等都需要跨两者协调；旧式多 owner 写法还会出现同一手势重复提交、动画互相覆盖、切页后旧解码 / 定位回调落进新槽位等问题。另一方面，媒体来自加密存储，正文解码不应把明文写入磁盘缓存；队列需要不可变快照与 revision 来判断陈旧过渡；已看记录若在元数据或缩略图阶段就写入，会在正文解码失败或用户快速翻过时产生错误记录。
- **决策**：
  1. **不引入 `HorizontalPager`，保留单一输入所有者**：`ViewerPointerInput` 是 Compose 指针事件的唯一所有者，经共享内核 `ui.gesture.GestureKernel` 输出归一化信号，再由 `imageviewer.ViewerGestureReducer` 转成业务动作（`ToggleControls` / `DoubleTap` / `Turn` / `Boundary` / `Dismiss` / `Return` / `Glide`）。逐帧缩放、平移、越界与下拉只写 `ViewerMotionController` 的 Compose state，`MotionTokenGuard` 保证只有最新动画代次可写帧或完成；不逐帧写 ViewModel StateFlow。
  2. **三槽位窗口**：`ViewerWindow(revision, previous, current, next)` 最多保留当前页及左右邻页；每槽 `ImageSlot(ImageSlotKey(imageId, generation), entity, metadata, decode, decodeKey, intrinsic)` 只放纯数据，不持有平台资源。`beginDecode` / `completeDecode` 以 `ViewerDecodeKey(slot, revision, widthPx, heightPx, kind)` 精确匹配，切页或重开使用新的 `ImageSlotKey.generation`，旧回调无法写入新槽位。邻页按拖动方向按需预取 Full，其余用 Thumbnail 占位；`buildViewerImageRequest` 只开内存缓存、显式禁用磁盘缓存（加密来源不落明文磁盘缓存），缓存键包含内容身份（id / dateSynced / fileSize / generation / 尺寸 / kind）。
  3. **翻页原子提交**：用户松手后先由 `ViewerPageCoordinator` 生成 `PageTransition(token, source, target, queueRevision, direction)`；动画完成回调必须同时通过 token、窗口 `revision`、当前槽位 `source`、目标槽位 `target` 校验，再由 `ImageViewerViewModel.commitTurn` 追加校验 `MediaQueueSnapshot` 的相邻关系（方向一致且目标确为相邻页）后才旋转窗口。任一条件不符返回失败并让动画回中，不提交任何半切换状态。队列变化经不可变 `MediaQueueSnapshot` 更新（内容相同复用 revision），`loadImage` / `commitTurn` 经 `MediaRequestGate` 分配新的 `MediaRequestKey`（mediaId + 单调 generation），迟到异步结果按 `isCurrent` 丢弃。
  4. **已看记录延后到正文解码成功**：`maybeMarkCompleted` 只在当前页 `MetadataState.Ready` 且 `DecodeState.Ready`（Full 正文解码成功）时写入；`completedVisit` 每次 `loadImage` / `commitTurn` 重置，快速翻过或解码失败不记已看。写入在独立 `progressSaveScope` 中执行，单条 5s 有界超时，不随 ViewModel 销毁丢弃已启动保存。
  5. **失败页可重试可继续翻页、分享带身份守卫**：元数据或解码失败的槽位保留在窗口中并显示失败与重试，可用上下张继续翻页；重试只重载当前页。分享准备使用 `SharePreparation`（busy + 可取消 Job）与 `ViewerShareGuard`（token + `ImageSlotKey`），切页、重载、退出或手动取消立即取消旧准备并使旧 token 失效；准备完成与失败提示都再次核对 token 与当前槽位，旧页不弹面板也不弹迟到失败提示。`ViewerSemantics` 用 `clearAndSetSemantics` 只暴露当前页一个焦点与可用的缩放/翻页自定义动作。
- **放弃的方案**：
  - 使用 `HorizontalPager` 承担翻页：分页容器自己消费水平指针与滚动、边界回弹和页面动画，缩放/平移/下拉/越界移交必须与它跨层协商；无法用一个输入所有者保证「放大贴边连续移交、回拖先抵消越界、边界阻尼、Pinch 残指导航禁用」这些统一语义。
  - 无界邻页预取或预取整个队列：每张图都要走 Provider 与外部卷解密，三槽位已足够覆盖当前页与相邻跟手，更多槽位只增加内存与解密成本；缩略图占位已覆盖远邻。
  - 元数据就绪即写已看，或翻页时立即写已看：正文可能解码失败、文件可能缺失，快速翻过也不等于用户看过；延后到正文 Ready 才写入，代价是用户必须停留到正文解码成功才记为已看。
  - 把逐帧变换放进 `ViewerWindow` / ViewModel `StateFlow`：每帧都会使 ViewModel 与整页重组，违背高频状态隔离原则；UI 层 `ViewerMotionController` 的 Compose state 加 `graphicsLayer` 直接读才是最小重组面。
  - 允许磁盘缓存加速二次打开：媒体来源含加密卷，磁盘缓存可能把明文落到缓存目录；只开内存缓存，代价是二次打开仍需重新解码。
- **后果**：
  - 正面：输入只有一个所有者，翻页、缩放、越界和下拉的优先级与取消清理在同一条链上可测；三槽位与 decode key 防止旧异步结果串页；翻页提交是一个原子校验；已看与分享有明确成功条件。新增 `ViewerPagePhysicsTest`、`ViewerPageCoordinatorTest`、`ViewerPageWindowTest`、`ViewerSlotLayoutTest`、`ViewerPointerInputTest`、`ViewerGestureReducerTest`、`ZoomedViewerGestureTest`、`ViewerSemanticsPolicyTest`、`ViewerShareGuardTest`、`ViewerMotionOwnershipTest`、`ViewerImageRequestTest` 等 JVM 测试覆盖。
  - 代价：需要自己维护跟手位移、阻尼、动画所有权、原子提交与无障碍语义，代码量高于直接套分页组件；三槽位之外没有预取，远邻首次显示可能先见缩略图或等待解码。
  - 需要守住的不变量：单一指针输入所有者；逐帧变换不经过 ViewModel StateFlow；翻页只在 `ViewerPageCoordinator` + `commitTurn` 校验通过后提交；`CANCEL` 不触发翻页 / 退出 / 单击 / 双击 / 滑行；已看只在当前页正文解码成功后写入；`buildViewerImageRequest` 保持磁盘缓存禁用；分享启动前必须核对 `ViewerShareGuard` 的 token 与槽位。
- **影响文件**：`imageviewer/ImageViewerViewModel.kt`、`imageviewer/ImageViewerScreen.kt`、`imageviewer/ZoomableImage.kt`、`imageviewer/ViewerPageWindow.kt`、`imageviewer/ViewerImageSlots.kt`、`imageviewer/ViewerPageCoordinator.kt`、`imageviewer/ViewerPagePhysics.kt`、`imageviewer/ViewerMotionController.kt`、`imageviewer/ViewerGestureReducer.kt`、`imageviewer/ViewerPointerInput.kt`、`imageviewer/GestureGeometry.kt`、`imageviewer/ImageViewerGestureTypes.kt`、`imageviewer/ImageViewerGesturePipeline.kt`、`imageviewer/ViewerImageRequest.kt`、`imageviewer/ViewerSemantics.kt`、`imageviewer/ViewerShareGuard.kt`、`playback/queue/MediaQueueSnapshot.kt`、`playback/queue/SavedQueueIds.kt`、`playback/session/MediaRequestGate.kt`、`playback/actions/MediaActionGuard.kt`、`ui/state/TransientFeedback.kt`、`ui/gesture/*`、`docs/specs/{architecture,conventions}.md`、`ARCHITECTURE.md`、`SMOKE_TESTS.md`

## ADR-057 共享物理输入识别内核与独立业务状态机

- **状态**：已采纳
- **日期**：2027-01-01
- **背景**：播放器（`GesturePlayerView`，Android `MotionEvent`）与图片查看器（`ViewerPointerInput`，Compose 指针节点）需要同一套物理输入识别：touchSlop 观测、轴锁定（1.25× 优势）、单击 / 双击 / 长按仲裁、速度过滤与边缘分类；但两者业务语义完全不同——播放器是定位、亮度 / 音量、长按倍速、双击分区与边缘返回，图片查看器是缩放平移、跟手翻页、边界阻尼与下拉退出。若内核复制两份，阈值与取消规则会漂移；若把两端业务塞进同一共享状态机，共享层会混入业务类型，且 `ui` 不得依赖功能包、`playback` 只依赖 `domain`。另外两端都需要请求代次 / 队列快照 / 动作防重入、一次性错误事件与限时提示，这些跨查看器的非 UI 能力应下沉到契约层与共享表现状态。
- **决策**：
  1. **共享纯 Kotlin 物理输入内核 `ui.gesture`**：`GestureKernel`（Idle / Tracking / Dragging / Holding / Multi / Reanchored）、`AxisResolver`（touchSlop、1.25× 轴比、观测阈值与有效位移）、`TapArbiter`（单击、第二次合法 UP 提交双击、长按超时与 token 守卫）、`GestureVelocity`（`filterVelocity` 按最小 / 最大速度逐轴过滤限幅）、`GestureEdges`（`classifyEdge`），协议类型在 `GestureInput` / `GesturePolicy`（`GestureSignal`、`GestureDeadline`、`CancelReason` 等）。内核不 import Android / Compose、不持有业务状态；两端适配器各自把平台事件转成 `GestureInput`，把 `GestureSignal` 交给各自业务 reducer。
  2. **共享契约下沉 `playback`**：`playback.queue.MediaQueueSnapshot`（不可变队列快照、revision、首次出现索引、相邻 / `QueueNeighbors` 查询）与 `SavedQueueIds.parseSavedQueueIds`；`playback.session.MediaRequestGate`（`MediaRequestKey(mediaId, generation)` 单调请求代次、`isCurrent`、`invalidate` 不清计数）；`playback.actions.MediaActionGuard`（按媒体 `tryBegin` / `finish` 防重入，`RefreshTicket` 以独立 operation 与 `loadGeneration` 防过期覆盖）。`playback` 仍只依赖 `domain`。
  3. **共享表现状态下沉 `ui.state`**：`TransientFeedback` 管理限时 UI 值（默认 750ms、单调 token、新 `show` 取消旧计时、`clearIfCurrent`，加载完成不提前清除）；`ErrorEventPublisher` 复用既有 `ErrorEvent(message, seq)`，提供 `show` / seq 守卫 `clear` / `events` 与兼容旧 `MutableStateFlow<String?>` 赋值的 `legacyFlow`。两者都不含业务类型。
  4. **两端业务状态机独立留在各自功能包**：`player/PlayerGestureReducer` + `PlayerGestureTypes` 实现显式相位（Idle / Pending / EdgePending / EdgeBackCommitted / Seeking / Brightness / Volume / Boosting / SuppressedUntilUp）；`player/PlayerEngineSession` 以 `EngineBinding(mediaId, epoch)` 绑定 prepare 代次并保证每次绑定 `tryAcceptEof` 至多一次。`imageviewer/ViewerGestureReducer` + `ViewerMotionController` + `ViewerPageCoordinator` + `ViewerPointerInput` 实现图片手势与动画所有权。两端只共享 `ui.gesture` 的信号协议与 `playback` / `ui.state` 的通用能力，不共享业务状态、动作类型或 reducer，也不互相引用。
  5. **保留 ADR-019 接线**：`PlayerScreen` 仍是组合根（无 key `remember`、`createPlayer` 接缝、`PlayerSessionState` 同一批 `MutableState`）；**当前为 4 个 `DisposableEffect`**，顺序保持 window → engine listener → lifecycle → gesture（窗口 → 引擎监听 → 生命周期 → 手势），不因新增 `PlayerGestureReducer.kt` / `PlayerGestureTypes.kt` / `PlayerEngineSession.kt` 增删 effect；`SeekPresentation` 仍由 `publishSeek` 单一发布，手势起点与时长在开始时冻结。取消统一经 `GestureKernel.reset` 输出 `Cancelled`，两端 reducer 只做清理（视频 `SeekCancel` / `BoostEnd`，图片必要时 `Return`），不产生业务提交。
- **放弃的方案**：
  - 内核放在 `player`、由 `imageviewer` 引用：违反功能包互不直引的依赖矩阵，且 `arch_check.py` 会立即失败。
  - 把业务状态机并入 `ui.gesture` 或其他共享层：共享层会出现 `PlayerTapZone` / `PageDirection` / 定位 / 翻页等业务类型，`ui` 的「不含业务类型」约束失守；使用 Compose/Android 类型的内核也无法保持在 `ui` 允许的依赖方向内。
  - 写一个带 `isPlayer` 标志的通用手势状态机：两端相位与取消清理不同，标志位分支会把业务差异藏进共享层，单测难以穷举，最终仍退化成两份逻辑。
  - 两端各留一份物理识别实现：阈值、双击提交时机与取消清理会再次漂移，这正是本次整合要消除的重复。
  - 把 `MediaRequestGate` / `MediaActionGuard` / 队列快照放进 `domain` 或 `ui`：它们是查看器消费方契约（`playback`），`domain` 应保持纯叶子最小类型，`ui` 不得承接查看方队列/请求会话语义。
- **后果**：
  - 正面：物理输入规则（轴锁定、双击第二次 UP、取消 token、速度过滤、边缘分类）只有一份实现并在两端复用；业务相位保持独立可测（`PlayerGestureReducerTest`、`ViewerGestureReducerTest`、`GestureKernelTest`、`TapArbiterTest`、`GestureVelocityTest`、`GestureEdgesTest`）；请求代次、队列快照与防重入在 `playback` 有序收口，错误事件与临时反馈在 `ui.state` 复用。依赖矩阵与白名单保持 0 违例。
  - 代价：两端各需写一层适配器（Android `MotionEvent` / Compose 指针节点）与各自 reducer，新增共享能力要同时考虑两端语义是否一致；`playback` 与 `ui.gesture` 的公开面变大，后续修改需同时回归两个查看器。
  - 需要守住的不变量：`ui.gesture` 保持纯 Kotlin 且无业务状态；业务状态机不得上移到共享层，两端不得互引；取消路径永不产生业务提交；保留 ADR-019 的组合根接线与当前 4 个 effect 顺序；`playback` 只依赖 `domain`。
- **影响文件**：`ui/gesture/{GestureKernel,AxisResolver,TapArbiter,GestureVelocity,GestureEdges,GestureInput,GesturePolicy}.kt`、`ui/state/{TransientFeedback,ErrorEventPublisher,ErrorEvent}.kt`、`playback/queue/{AnchoredIdQueue,MediaQueueSnapshot,SavedQueueIds}.kt`、`playback/session/MediaRequestGate.kt`、`playback/actions/{PlaybackUndo,MediaActionGuard}.kt`、`player/{PlayerGestureReducer,PlayerGestureTypes,PlayerEngineSession,GesturePlayerView,PlayerGestureBinding,PlayerScreen,PlayerSessionState,PlayerViewModel,PlayerLifecycleEffects}.kt`、`imageviewer/*`、`app/src/test/java/cn/vectory/syncplayer/{ui/gesture,ui/state,playback,player,imageviewer}/` 对应测试、`ARCHITECTURE.md`、`docs/specs/{architecture,conventions}.md`

## ADR-058 媒体显示期间 L0–L4 分层注意力与低侵入提示规范

- **状态**：已采纳
- **日期**：2027-01-01
- **背景**：视频播放与图片查看时的临时反馈此前存在多处侵入性与一致性问题：`AnimatedContent`/`AnimatedVisibility` 的 `scaleIn`/`scaleOut` 包裹 `Box(fillMaxSize())` 导致顶部胶囊从屏幕正中偏下飞入；顶部避让写死 `48dp` 固定高度，大字体撑高顶栏后胶囊压住文件名；`AuroraTopRow` 固定高度裁切大字体标题；视频 `SnackbarHost` 缺少导航栏/横向安全区与底栏动态避让；长按倍速与其它反馈互斥吞噬彼此（`speedMultiplier` 整块卸载 `Volume`/`Brightness`/`NoNext`）；回收操作在快捷回收处同时发顶部 `TrashAction` 胶囊与底部可撤销 Snackbar；双击波纹半径与透明度过大且 `Canvas` 常驻组合树；图片缩略图就绪或正文升级解码时居中叠无底板转圈、失败态无底板导致亮图上文字不可读；同时留有 `PlayerOverlay.{SpeedUp,Seek,TrashAction}`、`ImageOverlay.TrashAction` 与 `AuroraTokens.FineScrub*` 死分支。
- **决策**：
  1. **L0–L4 分层注意力与用户已确认裁定**：
     - **L0（完全静默）**：隐藏控件时双击暂停/播放不弹任何顶部或居中胶囊，只保留画面停动反馈与收敛后的局部 `DoubleTapRipple`（半径 `min(min(w, h) * 0.14f, 64.dp)`、峰值 alpha `0.30f`、时长 `260ms`，动画结束即卸载 `Canvas`）。
     - **L1（顶部轻提示）**：切换视频/图片、队列边界、方向、长按持续倍速，位于顶部安全区内居中并动态避让顶栏。
     - **L2（边缘仪表 / 局部定位）**：左侧亮度、右侧音量（`SideLevel`）与左右 `Skip`（按方向区分 `contentKey`，避免快退/快进瞬移）。
     - **L3（底部可撤销操作反馈）**：**统一只用底部可撤销 Snackbar**——双击中下快捷回收、设置面板回收、图片查看器回收三处口径一致，不再叠发顶部 `TrashAction` 胶囊。
     - **L4（阻断态）**：加载失败与播放错误保留显式底板（图片失败态用 `GlassRole.Viewer` 圆角卡片）。
  2. **跨查看器统一组件 `ui/components/MediaFeedbackPill.kt`**：定义 `MediaFeedbackTokens`（填充透明度 `0.64f`，`reduceTransparency` 时经 `resolveMediaFeedbackAlpha` 回退 `1.0f`；`1dp` 白色 `0.14f` 描边；`CircleShape`；内边距 `14dp × 8dp`；图标 `18dp`；`bodyMedium` 单行省略；入场 `120ms` 原地微缩放 `0.96f` + 淡入、退场 `150ms` 淡出）与 `Modifier.mediaTopFeedbackOffset`、`MediaTopFeedbackAnimated`。缩放动效只作用于胶囊本体，绝不包裹 `fillMaxSize()` 容器。离散 L1 胶囊与 `Skip` 暴露 `LiveRegionMode.Polite`；连续拖拽 `SideLevel` 不设 `liveRegion` 以防 TalkBack 刷屏。
  3. **动态实测避让与安全区**：`AuroraTopRow` 改用 `.heightIn(min = 48.dp)` 防止大字体裁切；视频侧通过 `PlayerScreenChromeLayout`（`MultiContentMeasurePolicy`）在同一布局阶段测量顶栏、底栏、Snackbar 与反馈槽，图片侧通过 `ImageChromeLayout`（`MultiContentMeasurePolicy`）在同一布局阶段测量顶栏、加载指示器与顶部反馈（图片 Snackbar 独立于 `ImageChromeLayout`）。生产顶部锚点在顶栏有占位时为顶栏测量底边（含有效顶部 inset）加 `8dp`，无占位时为 `safeDrawingTop + 12dp`（`-1` 哨兵仅用于兼容辅助函数）。`AuroraSpeedPill` 补齐水平 `safeDrawing` 与 `gutter`。视频 `SnackbarHost` 补齐水平 `safeDrawing` / `gutter`，导航栏与底栏避让由 `PlayerScreenChromeLayout` / `resolvePlayerSnackbarBottomOffsetPx` 统一计算（不再叠加 `navigationBarsPadding()`）。
  4. **L1 与 L2 并发不吞**：`PlayerFeedbackLayer` / `PlayerScreenChromeLayout` 解耦顶部持续倍速、顶部瞬时提示与 L2 侧边仪表。L2 与顶部 L1 物理不冲突，可同时显示；顶部倍速与顶部瞬时提示并存时通过独立槽位 `PlayerChromeSlot.{TopSpeedFeedback, TopTransientFeedback}` 按单一可用区逐级降级放置（双条叠放 → 仅倍速 → 全部跳过放置），持续倍速中心 X 恒定不横跳。
  5. **图片加载态优化**：缩略图已就绪（`ImageViewerUiState.hasThumbnail`）或正在正文解码时，改用顶栏下 `2dp` `LinearProgressIndicator`，绝不居中叠转圈；无缩略图且等待 `> 250ms` 才显示弱居中 spinner（带半透明圆底）。
  6. **清理死分支**：移除无生产引用的 `PlayerOverlay.{SpeedUp,Seek,TrashAction}`、`ImageOverlay.TrashAction` 及 `AuroraTokens.FineScrub*` 残留常量（保留 `TrackSeekResolver`、`resolveSegmentTargetMs` 与 `FineScrubMathTest`）。不碰 `PlayerLifecycleEffects.kt`（保留 ADR-019 的 4 个 `DisposableEffect` 顺序）。
- **放弃的方案**：
  - 隐藏控件暂停/播放时弹顶部或居中状态胶囊：画面停动本身已给出清晰反馈，叠加文字胶囊会侵入观影视野，用户明确裁定 L0 完全静默。
  - 回收时同时保留顶部 `TrashAction` 胶囊与底部 Snackbar：同一动作重复两处提醒，分散注意力且容易与切集/倍速重叠，用户明确裁定只留底部 L3 Snackbar。
  - 在 `ui/components/MediaFeedbackPill.kt` 内写死 `Color(0x…)` 或引入 `player` 依赖：违反分层矩阵与 `ColorTokenGuardTest`，改用既有 `GlassViewer` 与可选底色参数。
  - 本次顺带新增 ExoPlayer 缓冲监听：超出本轮提示系统改造范围，留待独立需求评估。
- **后果**：
  - 正面：消除顶部提示飞入与大字体遮挡；倍速长按与音量/亮度/切集边界并发不吞；双查看器视觉、安全区、无障碍语义与回收口径一致；死分支收敛。
  - 代价：顶部持续倍速与瞬时提示同框时占用更多垂直空间（短高下按单一可用区逐级降级，不越中线也不压底栏）；`AuroraTopRow` 需维持 `onExit` 末尾参数以兼容既有测试尾随 lambda；缓冲态提示暂未纳入。
  - 需要守住的不变量：`scaleIn`/`scaleOut` 不得包裹 `fillMaxSize()`；`MediaFeedbackPill` 留在 `ui/components` 且不依赖功能包、不写十六进制颜色字面量；`SideLevel` 不触发高频 `liveRegion`；回收只走 L3 Snackbar；保留 ADR-019 的 4 个 `DisposableEffect` 顺序。
- **影响文件**：`ui/components/MediaFeedbackPill.kt`、`player/{AuroraPlayerUi,PlayerLayout,PlayerScreen,PlayerGestureBinding,PlayerViewModel}.kt`、`imageviewer/{ImageViewerScreen,ImageViewerViewModel}.kt`、`app/src/test/java/cn/vectory/syncplayer/{player,imageviewer}/`（`MediaOverlayPositionTest`、`MediaFeedbackPillTest`、`PlayerGestureListenerTest`）、`docs/specs/{conventions,architecture}.md`

### 补记（2027-01-01，sol high 审阅修复）

- **单帧动态布局协调**：视频与图片不再在 `controlsVisible = false` 时立刻清零高度、也不再依赖 `onSizeChanged` 下一帧回写。图片侧 `ImageChromeLayout`（`MultiContentMeasurePolicy`）在同一布局阶段测量顶栏、加载指示器与顶部反馈（图片顶栏由 `AnimatedVisibility` 保留退场占位，图片 Snackbar 独立于 `ImageChromeLayout`）；视频侧 `PlayerScreenChromeLayout`（`MultiContentMeasurePolicy`，通过 `PlayerChromeSlot` `layoutId` 区分 `BottomChrome`、`MinimizedProgress` 与顶部双胶囊槽位 `TopSpeedFeedback`/`TopTransientFeedback`）在同一布局阶段测量顶栏、底栏、Snackbar 与反馈层。仅视频侧的 `AuroraChromeTransition` 维护 `ChromeSnapshotEnv`，校验宽度、窗口/布局高度、`safeDrawing` 四向像素、`navigationBars` 底边、布局方向、密度与字号；退场期间一旦任一属性变化立即作废旧快照、跳过绘制旧 `GraphicsLayer` 并将占位与上报高度即时归零，不再等待 `onDispose`；`onDispose` 亦同时清空 `env`、`heightPx`、`valid` 与 `lastReportedHeightPx`。底部 Snackbar 避让由 `resolvePlayerSnackbarBottomOffsetPx` 统一计算：有底栏时取 `max(bottomChromeHeight, navBottom) + 8dp`，无底栏但有最小进度条时取 `max(1dp, navBottom) + 8dp`，两者皆无时取 `navBottom + 8dp`，`navigationBars` inset 只计一次。
- **短窗顶部反馈降级与边界守卫**：`PlayerScreenChromeLayout` 严格以单一可用区 `[topAnchorY, min(height/2, bottomClearBound)]`（`available = max(0, bottomLimit - topAnchorY)`）决定顶部 L1 胶囊放置或跳过：双条都在时按「双条叠放 → 仅倍速 → 全部跳过放置」逐级降级；单条在时仅在高度 `<= available` 时放置，否则跳过。不再夹紧回顶栏上方或越过中线，任何已放置胶囊严格满足 `top >= topAnchorY` 且 `bottom <= bottomLimit`。
- **侧边物理固定锚点与快照安全退场缓存**：`AuroraSideOverlay` 拆分为左右两个固定宿主（左：`Brightness` 与负向 `Skip`；右：`Volume` 与正向 `Skip`），改用 `AbsoluteAlignment.CenterLeft` / `CenterRight` 与物理左右 `WindowInsetsSides.Left + Right`，确保 RTL 下与 `PlayerGestureReducer` 的物理左右手势一致，退场内容始终留在原侧原地淡出。`ImageOverlayHost`、`PlayerTopFeedbackCluster`/`PlayerTopFeedbackSlots` 与 `SideEdgeOverlaySlot` 统一改用 `mutableStateOf`/`mutableFloatStateOf` + `SideEffect` 快照安全缓存，当帧直出新值、仅在成功提交组合后记录退场回退值。
- **缩略图三态、失败重启、加载延迟重置与波纹原子性**：`ImageViewerViewModel` 用 `ThumbnailState { Loading, Ready, Failed }` 区分完成与成功，仅在 `state == Ready` 时投影 `hasThumbnail = true`，新尺寸请求立即重新投影为 `false` 并拒绝过期回调；同槽同尺寸的 `Failed` 缩略图重启请求时不再复用旧终止 key，改为分配单调递增新 `revision`（旧 key 迟到回调仍被拒绝）；`ImageLoadingIndicator` 的 `250ms` spinner 延迟按 `slotKey` 重置；`DoubleTapRipple` 改用 `remember(event.sequence)` 原子绑定新序列的 `Animatable(0f)` 与完成标记。
- **清理与文档对齐**：删除 `strings.xml` 中 3 条零引用文案（`player_speed_up`、`player_overlay_trash_in`、`player_overlay_trash_out`）、`MediaFeedbackTokens.Radius` 死常量及仅绕过动画的 `ImageOverlayView` 包装（`ImageOverlayHost` 提升为 `internal` 供生产与测试共用）；`MediaFeedbackPillTest` 改为独立字面量断言；加固 `MediaOverlayClockTest`（严格校验应当存在的顶栏节点、逐帧断言 `snackbar.bottom <= progressZone.top`、`DoubleTapRipple` 重置前后像素验证与结束卸载）与 `MediaOverlayPositionTest`（窄短大字体场景走生产 `PlayerScreenChromeLayout`）。保留 ADR-019 的 4 个 `DisposableEffect` 及既有顺序。

## ADR-059 媒体顶部轻提示采用固定顶栏避让锚点（取代显隐切换双位置）

- **状态**：已采纳（修订 ADR-058 第 3 条的隐藏态顶部锚点）
- **日期**：2027-01-01
- **背景**：ADR-058 将顶栏可见态锚点设为 `topBarBottom + 8dp`（常规字号下 `safeDrawingTop + 64dp`），隐藏态收紧至 `safeDrawingTop + 12dp`。真机使用中，标题栏显示或隐藏会导致顶部提示胶囊在纵向明显上下跳动，反而分散注意力。
- **决策**：
  - 视频播放器（`PlayerScreenChromeLayout` / `PlayerChromePlacement`）与图片查看器（`ImageChromeLayout`）统一通过 `MediaFeedbackTokens.resolveTopAnchorYPx` 与 `TopBarAnchorHeightCache` 计算顶部锚点。
  - 删除 `MediaFeedbackTokens.CompactTopMargin`（`12dp`），改为 `FixedTopAnchorOffset = FallbackTopBarClearance + BarGap`（`64dp`，与常规字号下 `8dp` 顶边距 + `48dp` 最小顶栏 + `8dp` 间距一致）。
  - `TopBarAnchorHeightCache` 按当前 `(density, fontScale)` 记录测量过的最高顶栏净高（`topBarBottom - safeTop`），并取 `max(safeTop + 64dp, safeTop + cachedBarHeight + 8dp, topBarBottom + 8dp)`；在 `density` 或 `fontScale` 变化时重置缓存。`resolveTopFeedbackOffset` 同步改为同一固定下界。
  - 保留 `AuroraChromeTransition` 退场快照失效逻辑、视频底栏/Snackbar 避让、短高可用区降级与图片 `2dp` 加载细线位置不变。
- **放弃的方案**：隐藏时收紧到 `safeDrawingTop + 12dp`（造成显隐跳动，用户明确否定）；纯写死 `64dp` 不缓存大字体实测高度（大字体下显隐仍会跳动）。
- **后果**：常规与大字体下标题栏显隐均不再引起顶部提示纵向跳动；隐藏态顶部仍留出约一个标题栏高度的空白（短高可用区预算继续防止越过中线或压住底栏/Snackbar）。
- **影响文件**：`ui/components/MediaFeedbackPill.kt`、`player/{PlayerChromePlacement,PlayerLayout}.kt`、`imageviewer/ImageViewerScreen.kt`、`app/src/test/java/cn/vectory/syncplayer/player/{MediaFeedbackPillTest,MediaOverlayPositionTest,MediaOverlayClockTest}.kt`、`docs/specs/conventions.md`
