# Sync Player — ARCHITECTURE.md

> 面向 agent 与开发者的**一页架构地图**：入口职责、目标依赖分层（已实施 vs 目标态）、两条核心数据流、跨层不变量。
> 权威细节仍在 [`docs/specs/`](docs/specs/)；取舍的来龙去脉在 [`DECISIONS.md`](DECISIONS.md)；本文不复制长流程。
> 分层规则的可执行定义是 [`scripts/arch_check.py`](scripts/arch_check.py)（`python3 scripts/arch_check.py --show-matrix` 打印矩阵）。

## 1. 系统入口与职责

| 入口 | 文件 | 职责（只列跨层可见的行为） |
|---|---|---|
| Application | `SyncPlayerApp.kt` | Hilt 入口。`initStorage()` 确保 `storage_dataset` 行存在并调 `restoreVolumesAtStartup()`（失败不阻塞启动）；`finally` 开放卷就绪门。注册 Conscrypt `X25519`→`XDH` 别名供 SSHJ 使用。 |
| Activity | `MainActivity.kt` | 唯一 Activity，`AppCompatActivity`；`setContent { AppNavHost }`。App Lock 门控：导航内容只在 `AppLockState.UNLOCKED` 时组合，锁定时叠 `LockScreenOverlay`。消费通知 Intent（按内容身份去重，防重建重放）。 |
| 导航 | `navigation/AppNavHost.kt` | `NavHost` 路由（Browser 为起点；Search / Player / ImageViewer / Settings* / SyncPreview / DebugLog）。把 `QueueNavigationCoordinator` 作为 `hiltViewModel()` 持有，并在目标页 ViewModel 构造**之前**回填内存队列（见 §4）。 |
| ContentProvider | `provider/MediaContentProvider.kt` | 对 ExoPlayer / Coil / MediaMetadataRetriever / 分享暴露 `content://` URI（`MediaUris`）。内部卷直通 FD；外部卷经 `DecryptingFdCallback` 代理 FD 流式解密。冷进程先等卷就绪门（≤5s）。异常边界不泄漏 URI/id/path。 |
| Service | `sync/SyncService.kt` | 前台 `dataSync` 服务，`START_NOT_STICKY`；经 `SyncServiceDrainCoordinator` 排空 pending 任务（BUG-018 尾部 pending 竞态在此处理）。 |
| 功能页 | `browser/` `player/` `imageviewer/` `settings/` `sync/SyncPreview*.kt` | 每页 = `*Screen.kt`（Compose）+ `*ViewModel.kt`（状态 + 意图）。Player 为 MVI，其余 MVVM；Player 屏幕自 Stage 9 起是「组合根 + 无状态子文件」（见 §4）。图片查看器为三槽位窗口（`ViewerWindow`）+ 单一指针输入所有者（`ViewerPointerInput`）：高频缩放/翻页变换留在 UI 层（`ViewerMotionController`），ViewModel 只发布低频窗口与加载状态。 |

## 2. 目标依赖分层

### 2.1 分层图（箭头 = 允许的引用方向，只能向下）

```
            ┌───────────────────────────────────────────────┐
 装配根      │ MainActivity · SyncPlayerApp                  │  可引用任意层（playback 除外）
            └───────────────────────────────────────────────┘
            ┌──────────┬─────────┬──────────┬─────────┬──────────────┐
 功能层      │ browser  │ player  │ image-   │ settings │ sync_ui      │  彼此不可直引内部
            │          │         │ viewer   │         │ (SyncPreview) │
            └────┬─────┴────┬────┴────┬─────┴────┬────┴──────┬───────┘
                 ▼          ▼         ▼          ▼           ▼
            ┌─────────────────────────┐ ┌──────────────────────────────┐
 共享层      │ ui  共享组件 / 主题 / 工具│ │ sync_usecase   同步编排        │
            │ gesture 物理输入内核      │ │  ├ sync_port_impl  端口实现     │
            │ state 共享表现状态        │ │  └ adapter_remote   smb / sftp │
            │ (不含业务类型)           │ └──────────────────────────────┘
            └─────────────────────────┘
                 ▼                                ▼
            ┌─────────────────────────────────────────────────────────────┐
 基础层      │ data（Room / Repository / model）· storage（MediaFileStore / 卷）│
            │ crypto · provider（MediaContentProvider / MediaUris）          │
            └─────────────────────────────────────────────────────────────┘
                  ▼
            ┌─────────────────────────────────────────────────────────────┐
 契约层      │ playback（PlaybackUndo · VideoQueue · 媒体队列快照 · 请求代次/动作守卫）│
             │ 只被 browser / player / imageviewer / navigation / di 引用    │
            └─────────────────────────────────────────────────────────────┘
                  ▼
            ┌─────────────────────────────────────────────────────────────┘
 领域层      │ domain（纯 Kotlin 叶子：MediaKind · sync/io 契约 · @IoDispatcher）│
            └─────────────────────────────────────────────────────────────┘

 横切：navigation（路由 / 队列协调）· di（Hilt @Module 唯一住所）· security · audio · debug
       —— 作为「引用方」不受限（`security` / `audio` / `debug` 不得引用 `playback`）；作为「被引用方」受限（见矩阵）
```

组件 → 包的归属（与 `scripts/arch_check.py` 一致）：

| 组件 | 包 |
|---|---|
| `app_root` | `cn.vectory.syncplayer.*`（仅 `MainActivity.kt`、`SyncPlayerApp.kt`） |
| `domain` | `domain.**` |
| `data` / `storage` | `data.**` / `storage.**`（含 `storage.volume`——现为叶子，只含 `FileVolume` / `MediaVolume`；`MediaVolumeRegistry` / `VolumeResolver` 在 `storage/`） |
| `crypto` / `provider` | `crypto.**` / `provider.**` |
| `sync_usecase` | `sync.**` 中除 `SyncPreviewScreen.kt`、`SyncRunningContent.kt`、`SyncPreviewViewModel.kt`、`HostFingerprintViewModel.kt`、`sync/smb`、`sync/sftp`、`DualVolumeSyncStoragePort` 以外的全部；四个 sync 组件都不得引用 `app_root`——sync 不命名 Activity，后台入口的 PendingIntent 经 `sync/SyncContentIntentFactory.kt` 契约取得，接线在 `di`（ADR-016） |
| `sync_port_impl` / `adapter_remote` | `sync/DualVolumeSyncStoragePort.kt`（端口契约 `SyncStoragePort.kt`、`StorageExceptionTranslatingSink.kt` 归 `sync_usecase`；`RemoteFileClientFactory` 是只含契约的 `fun interface`，构造在 `di/SyncModule.kt`；`LegacySyncStoragePort` 已降级为测试源集替身，位于 `app/src/test`）/ `sync.smb.**`、`sync.sftp.**` |
| `sync_ui` | `sync/SyncPreviewScreen.kt`、`sync/SyncRunningContent.kt`、`sync/SyncPreviewViewModel.kt`、`sync/HostFingerprintViewModel.kt` |
| `ui` | `ui.**`（`glass` 依赖 `theme` 的颜色令牌和外观设置；`components` / `theme` / `util` / `state` / `gesture`——`state` 放跨功能共享的订阅助手、`ErrorEvent` / `ErrorEventPublisher` 与 `TransientFeedback`；`gesture` 是纯 Kotlin 物理输入识别内核（`GestureKernel`、`AxisResolver`、`TapArbiter`、`GestureVelocity`、`GestureEdges`、`GestureInput` / `GesturePolicy`），不依赖 Android/Compose，也不持有业务状态；`util.MediaShareBuilder` 承载 Android Intent 分享契约，实现在 browser、由 di 绑定；`components` 只放无业务类型的通用组件，如带一次性返回守卫的 `NavigatingBackTopBar`、只提供容器的 `DetailCard`） |
| `navigation` / `di` | `navigation.**`（`AppNavHost`、`QueueNavigationCoordinator`、`QueueSnapshotStore`、`Route`；只做协调，不含队列契约本体）/ `di.**` |
| 功能包 | `browser.**`（含 `ItemContextMenu` 与网格项 `FolderGridItem` / `VideoGridItem` / `Thumbnail`）/ `player.**`（含 `PlayerGestureReducer` / `PlayerGestureTypes` / `PlayerEngineSession`）/ `imageviewer.**`（含三槽位 `ViewerPageWindow` / `ViewerImageSlots` / `ViewerPageCoordinator` / `ViewerPagePhysics` / `ViewerMotionController` / `ViewerPointerInput` / `ViewerGestureReducer` / `ViewerImageRequest` / `ViewerSemantics` / `ViewerShareGuard`）/ `settings.**` |
| `playback` | `playback.**`（查看方契约：`playback.actions.PlaybackUndo` / `UndoResult` / `MediaActionGuard`；队列契约 `playback.queue.AnchoredIdQueue` / `VideoQueue` / `ImageQueue` 与保存键 `SAVED_VIDEO_IDS_KEY` / `SAVED_IMAGE_IDS_KEY`，以及 `MediaQueueSnapshot` / `QueueDirection` / `QueueNeighbors` / `SavedQueueIds`；加载请求代次 `playback.session.MediaRequestGate` / `MediaRequestKey`；只依赖 `domain`；`settings` 与 `app_root` / `audio` / `security` / `debug` 不得引用它） |
| 不受限引用方 | `security.**`、`audio.**`、`debug.**`（只被别人依赖；除 `playback` 外可引用任意层） |

### 2.2 矩阵（✗ = 禁止；未列出的组合允许）

| 引用方 ↓ | 禁止引用 → |
|---|---|
| `domain` | 其余全部组件（叶子层） |
| `data` / `storage` / `crypto` / `provider` | `sync_usecase`、`sync_port_impl`、`adapter_remote`、所有功能包、`sync_ui`、`ui`、`navigation`、`playback` |
| `sync_usecase` / `sync_port_impl` / `adapter_remote` | 所有功能包、`sync_ui`、`playback`、`app_root` |
| `ui` | 所有功能包、`sync_ui`、`data`、`provider`、`navigation`、`playback` |
| 任一功能包（`browser` / `player` / `imageviewer` / `settings`） | 其余功能包、`sync_ui`、`navigation`、`di`（`settings` 另禁 `playback`） |
| `sync_ui` | `browser` / `player` / `imageviewer` / `settings`、`navigation`、`di`、`playback`、`app_root` |
| `playback` | 其余全部组件（仅可引用 `domain` 与自身） |
| `app_root` / `audio` / `security` / `debug` | `playback`（其余不受限） |

除矩阵外，`arch_check.py` 还强制：**非根包之间无任意长度的强连通环**（SCC）、生产代码不得引用 `LegacySyncStoragePort`（该类已移至测试源集，规则保留为 0 条存量的守卫）、`@Module` 不得写在 `di/` 包之外、`SyncPreviewScreen` 顶层 Composable 不得直接 `collectAsState` 订阅 `viewModel.progress`。引用识别覆盖 `import`（含多行/星号/别名 import）、全限定名（含跨空白）、同包可见调用（含接收者扩展调用与私有遮蔽过滤）；忽略注释与字符串字面量。

### 2.3 当前已实施 vs 重构目标态

| 项目 | 状态 | 说明 |
|---|---|---|
| 依赖方向门禁 | ✅ 已实施 | `scripts/arch_check.py` 五条规则；存量违例冻结在 `scripts/arch_baseline.json`（现存 0 条——2026-12-08 Stage 6c 合入后清空），**只减不增**，新增即失败 |
| `domain` 叶子层 | ✅ 已实施 | `domain/model/MediaKind.kt`、`domain/sync/{SyncException,SyncRunOutcome,SyncConfigurationGate}.kt`、`domain/io/SeekableReadHandle.kt`、`domain/coroutines/IoDispatcher.kt`；对内依赖为零（import 只有 `javax.inject` / `kotlinx.coroutines` / `java.io`） |
| 存储端口抽象 | ✅ 已实施 | 生产只有一个实现 `DualVolumeSyncStoragePort`（`SyncStoragePort` 的唯一 DI 绑定，`di/SyncModule.kt`）；十个消费者的 `storagePort` 构造参数一律必填、无默认实现（`SyncEngine`、`SyncDownloadPipeline`、`SyncDeleteExecutor`、`FileOperationsUseCase`、`SettingsViewModel`、`MetadataRebuildViewModel`、`StorageManagementViewModel`、`ScanStorageProbe`、`VideoMetadataExtractor`、`ImageMetadataExtractor`；`legacy_storage_port` 0 条，Stage 6a1）；`SyncEngine` 为「两端删除确认」在注入端口外包了一层委托对象（只改写 `removeLocalFiles`，不是第二个实现）；`MediaContentProvider` 只经窄契约 `storage.VolumeRestorePort`（同一单例的视图）触发卷恢复。读路径已全部经端口（Stage 7b，ADR-020）：`SyncStoragePort` 的 ref 级成员 `probeFinalized(ref, expectedSize)`（不读 DB；卷不可用 → `IO_ERROR`；仅 `CancellationException` 传播），`ScanStorageProbe` 只经它探测；`SyncEngine` → `SyncDownloadPipeline` 的 `mediaFileStoreLazy` 直通与 `StorageManagementViewModel.usableSpace()` 直连已退役。缩略图写路径也已迁移（Stage 7c，ADR-022）：端口成员 `writeThumb(id, bytes)` / `writeThumb(ref, bytes)` 在契约与实现里都是纯转发（不捕获、不重试、不翻译，异常原样传播、仅 `CancellationException` 继续传播），行→ref 的路由留在两个 extractor 的 `writeThumbRouted`，大小上限校验与 tmp→rename 两阶段写只在 `MediaFileStore.writeThumb`（ADR-030：两个重载共用同一段落盘实现，rename 未发生同样算写失败；路由 fail-closed——外部 `CTR_V2` 行元数据齐全走 by-ref，`internal` + `PLAIN` 行走 by-id，其余（行取不到、外部卷元数据不全、其他卷 / 格式组合）只记安全日志、不写；by-ref 写失败经 store 的 `storageIo` 分类——普通 I/O ⇒ `StorageAccessFailure(IO_TRANSIENT)`，权限 / 只读 ⇒ `SyncException(ACCESS_DENIED)`，空间不足 ⇒ `SyncException(INSUFFICIENT_SPACE)`，卷缺失 ⇒ `StorageAccessFailure(VOLUME_UNAVAILABLE)`）。至此 sync 包内只有端口实现（`sync_port_impl`）引用 `MediaFileStore`，没有其它直连 |
| 引擎侧高频进度隔离 | ✅ 已实施 | `SyncProgressPublisher.progress` 独立 `StateFlow`，节流 500ms |
| 媒体手势与会话分层 | ✅ 已实施 | 物理输入识别内核在 `ui.gesture`（纯 Kotlin：`GestureKernel` / `AxisResolver` / `TapArbiter` / `GestureVelocity` / `GestureEdges`）；跨查看器契约在 `playback.queue` / `playback.session` / `playback.actions`（`MediaQueueSnapshot` / `SavedQueueIds` / `MediaRequestGate` / `MediaActionGuard`）；`ui.state` 提供 `TransientFeedback` 与 `ErrorEventPublisher`（复用 `ErrorEvent`）。两端业务状态机独立留在各自功能包（`player.PlayerGestureReducer` / `PlayerEngineSession`、`imageviewer.ViewerGestureReducer` / `ViewerMotionController` / `ViewerPageCoordinator`），互不引用；依赖矩阵不变，存量仍为 0 |
| `@Module` 集中在 `di/` | ✅ 已实施 | `di/` 内现有 8 个 `@Module`（分布在 7 个文件）；`BitmapDecoderModule`（Stage 3）与 `SearchDispatcherModule`（Stage 5a，限定符 `browser.DefaultDispatcher` 留在消费方包，功能包不得引用 `di`，ADR-012）均在 `di/`；原 `PreviewDeleteScopeModule` 随阶段 3 统一执行编排移除（ADR-045） |
| 预览页高频状态隔离 | ✅ 已实施 | `SyncPreviewScreen` 顶层只收低频状态；进度由 `RunningContent(progress: StateFlow<SyncProgress>, …)` 内部 `collectAsStateWithLifecycle()` 订阅（`sync/SyncRunningContentComposeTest`） |
| 分层矩阵零违例 | ✅ 已达标 | 存量 0：T3 队列契约 4 条（Stage 6b）、T4 共享组件 4 条（Stage 6c）已清零，白名单为空；新增违例即门禁失败 |
| 包级无环 | ✅ 已达标 | 存量 0：非根包之间无强连通环。最后一个三元环 `navigation ↔ player / imageviewer`（4 条环边）随队列契约迁入 `playback.queue` 消除（Stage 6b）。此前已消除：`storage ↔ storage.volume` 二元环与 `data.repository`、`security` 的环边（Stage 3c）；`settings / player / imageviewer → browser`（Stage 5b）；`ui.components` 相关 15 条——Stage 5a 把 `ItemContextMenu.kt` 归 `browser`、`groupSha256Fingerprint` 归 `ui.util`、`HostFingerprintViewModel` 归 `sync` 后，原 10 包大环分裂为两个三元环；`sync ↔ sync.sftp / sync.smb` 4 条——`RemoteFileClientFactory` 契约化、实现下沉 `di`（Stage 6a1） |

### 2.4 重构目标态（按主题归并 55 条 layering + 81 条 scc_cycle；Status 列为 2026-12-08 Stage 6b / 6c 合入后）

| # | 主题 | Stage 3 之前（`c2fb2c9`）的依赖（来源 → 目标，条数） | 目标态 | Status |
|---|---|---|---|---|
| T1 | 中立类型下沉 | `data.model` / `data.repository` / `storage` → `sync.{SyncErrorCode, SyncException, SyncOperation, SyncConfigurationWrites, VOLUME_ID_INTERNAL}`（10；另有 `→ sync.sftp.SyncPlayerHostKeyVerifier` 实现类 1 条归 T7）；`provider` → `sync.SyncStoragePort`（1）；`sync_usecase` → `sync.SyncRunOutcome`（3） | 错误码 / 异常 / 操作类型 / 结果枚举下沉到 `domain`（或 `data.model`）；`provider` 直接依赖 `storage`，不经 sync 端口 | ✅ 错误码 / 异常 / 操作类型 / 结果枚举已移到 `domain.sync`；配置写门经 `domain.sync.SyncConfigurationGate`；`provider` 改经 `storage.VolumeRestorePort`；`UserPreferencesRepository` 改用 `storage.VolumeIds.INTERNAL`，`data.repository` 已离开 SCC |
| T2 | 限定符出 `di` | 功能包 → `di.IoDispatcher`（9） | `@IoDispatcher` 等限定符移到中立包（如 `domain`），`di` 只剩 `@Module` | ✅ `@IoDispatcher` 已移到 `domain.coroutines`；`X → di` 只剩组合根 `SyncPlayerApp → di.StorageBootstrap` |
| T3 | 队列契约下沉 | `player` / `imageviewer` → `navigation.{VideoQueue, ImageQueue, SAVED_*_IDS_KEY}`（4） | 队列契约本体（锚定队列、`VideoQueue` / `ImageQueue`、保存键）归 `playback.queue`，不在 `navigation`；查看方 ViewModel 直接注入各自的单例队列，`navigation` 只留快照与路由协调 | ✅ `playback/queue/AnchoredIdQueue.kt` 持有锚定队列与两个 `@Singleton` 子类、保存键（值不变）；`navigation/` 只剩协调（`QueueNavigationCoordinator`、`QueueSnapshotStore`、`AppNavHost`、`Route`），无人引用的 `NavigationHelper.kt` 删除；4 条违例与 `navigation ↔ player / imageviewer` 三元环一并消除（ADR-014） |
| T4 | 共享组件去业务化 | `ui.components` → `browser.*`、`data.model.*`、`provider.MediaUris`、`navigation.groupSha256Fingerprint`、`data.repository.HostFingerprint`（11） | `ui` 只含无业务类型的通用组件；业务菜单由功能页自绘或以 slot 注入 | ✅ `ItemContextMenu.kt` 已归 `browser/`（6 条）、`groupSha256Fingerprint` 已归 `ui/util/FingerprintFormat.kt`（1 条）——Stage 5a；余下 4 条于 Stage 6c 清零——`FolderGridItem` / `VideoGridItem` / `Thumbnail` 迁入 `browser/`（3 条），`HostFingerprintCard` 换成类型无关的 `ui/components/DetailCard.kt`（1 条，ADR-015）；11 条全部消除 |
| T5 | 功能包互引解耦 | `imageviewer` / `player` / `settings` → `browser.{UndoDeleteUseCase, UndoResult, ErrorEvent, RetryableSubscription, SubscriptionState, safeErrorDetail}`（15） | 撤销删除与可重试订阅提炼为共享用例 / 域契约 | ✅ 撤销契约 `playback.actions.PlaybackUndo` / `UndoResult`（实现仍是 `browser/UndoDeleteUseCase`，经 `di/PlaybackUndoModule` `@Binds @Singleton` 绑定为进程内唯一实例）；订阅助手与 `ErrorEvent` 移到 `ui.state`，`safeErrorDetail` 移到 `domain.sync`；15 条全部消除，另带走 3 条 scc 环边（ADR-011） |
| T6 | 错误映射归位 | `settings.StorageManagementScreen` → `sync.syncPreviewErrorResource`（1） | 场景化错误映射移到共享层（见 DECISIONS ADR-005） | ✅ 唯一真值表 `sync/ErrorMessageMapper.kt` 的 `syncErrorResources(code)`（22 个枚举分支、无 `else`）；`settings.StorageManagementScreen` 改取 `.previewIssue`，不再引用预览页文件（ADR-010） |
| T7 | 适配器反向依赖 | `data.repository.SyncSourceRepository` → `sync.sftp.SyncPlayerHostKeyVerifier`（1） | data 侧定义 trust-store 端口，`adapter_remote` 实现 | ✅ 端口 `data.repository.HostFingerprintStore`，实现 `SyncPlayerHostKeyVerifier`；DI 用惰性委托保持 fail-closed（ADR-008） |
| T8 | 遗留端口退役 | `LegacySyncStoragePort` 5 处引用（2 处全限定默认参数 + 3 处同包） | 生产代码零引用 | ✅ 五处默认参数改为必填端口，只为默认值服务的构造参数一并删除；实现降级为测试源集替身（同包同名，`app/src/test`），未删除——删除会迫使十余个测试各写 fake（Stage 6a1，ADR-013） |
| T9 | 模块归位 | 2 个 `@Module` 在 `di/` 外（`SearchViewModel.kt`、`SyncPreviewViewModel.kt`；`BitmapDecoderModule` 已先迁入 `di/MediaBindingsModule.kt`） | 全部 `@Module` 迁入 `di/` | ✅ `PreviewDeleteScopeModule`、`SearchDispatcherModule` 已迁入 `di/`（Stage 5a）；`module_outside_di` 白名单 0 |
| T10 | 进度流下沉 | `SyncPreviewScreen` 顶层订阅 `progress` | 抽成 `SyncProgressSection(progress)` 子 Composable，顶层只收低频状态 | ✅ `RunningContent(state, progress, …)` 内部订阅进度（Stage 4c，ADR-010） |
| — | 端口契约下沉（Stage 3 增补） | `crypto` / `provider` / `storage` → `storage.volume.SeekableReadHandle`（`crypto ↔ storage.volume` 环边） | 随机读句柄契约移到 `domain.io` | ✅ `domain/io/SeekableReadHandle.kt`，`crypto` 不再 import `storage` |

执行顺序建议：T1 → T2 → T8/T9/T10（小而独立）→ T3/T4 → T5 → T6/T7。每完成一项跑 `python3 scripts/arch_check.py --prune-baseline`，白名单只减不增。

## 3. 同步数据流

```
设置页  SyncSourceEdit / SyncRelationEdit
   └─▶ SyncSourceRepository / SyncRelationRepository
        · 保存：先写 Room 行（encryptedPassword 列存修订 UUID）→ 再写 EncryptedSharedPreferences
        · 配置写入统一经 SyncConfigurationGate 门（实现 SyncConfigurationWrites，经 DI 注入；再拿 repository 锁）
        · 读取时修订不匹配 → 凭据不确定(AUTHENTICATION_FAILED)，fail-closed

预览页  SyncPreviewViewModel (sync_ui)
   ① 镜像预览 dryRunReview(relationId) ──storageOperationMutex──▶ SyncRemoteScanner
        RemoteFileClient(SMB | SFTP) 枚举远端 → 200 条/批写 scan_entry → 全部成功才 markComplete
   → ScanStorageProbe 本地 final 探针（900 条/批）→ 与本地 DB、回收站比较（一次远端枚举）
   → 同一 relativePath 互斥产出 DryRunResult(toDownload, toDelete, toDeleteBoth)
        失败路径：E8 扫描失败保护（三类计划与 DELETE_BOTH 授权一并清空）与扫描器收尾
   ② 完整计划只读预览 → 含删除或证据过期时先确认当前 planId → 重扫一致则提交新计划，有差异则停留预览
   ③ 提交 → SyncEngine.setPendingTask → pending_sync_action 落库 → SyncService.start（前台 dataSync）
        计划单次消费；Submitting 失败 → Finished(FAILED)，尽力回收 pending
   ④ SyncService → SyncServiceDrainCoordinator → SyncEngine.consumeAndExecute(key: RunKey)
        统一管线执行路径（ADR-045）：行身份核验 → 确认计划核验与消费、配置核验 → markRunning → runPipeline
        [阶段 A · DELETE_BOTH，若有] SyncEngine.executeDeleteBothPhase（整段持有 SyncConfigurationWrites.mutex）：
          configuration.isCurrent() 复核 → ConfirmedRemoteDeleteGuard + confirmedBothStoragePort
          → SyncDeleteExecutor.executeDeleteRunLocked（逐项授权、隔离区阶段 A/B、远端确认删除后删本地）
          · 全量成功且有后续 DELETE_LOCAL/DOWNLOAD：保持运行态并携带 priorDoneCount 进入下载管线（交接/预检取消或抛错时由 RunKey 收尾边界终结已认领进度帧）
          · 任一失败 / 部分失败 / uncertain 或 blocked 熔断 / 配置漂移：立即短路停派，绝不进入下载管线
        [阶段 B · DELETE_LOCAL → DOWNLOAD，若有且前段未短路] SyncDownloadPipeline.executeSyncLocked：
          卷路由快照（默认卷一轮一次；existing 行按自身 volumeId）
          → SyncSpaceChecker 分卷预检 + 预约账本
          → DELETE_LOCAL 镜像清理（SyncDownloadPipeline 前置段；完整远端快照 + 目标版本 + 本地版本复核、fail-closed，仅删本地副本）
          → 并发下载（外部卷 1 lane / 内部卷 3 lanes，Semaphore(3)）
              每个文件：SyncStoragePort.openDownloadSink → 写 "<id>.<generation>.tmp"
                        → LengthVerifyingOutputStream close 校验长度 → finalize 原子 rename
                        → verifyReadable → Room CAS updateSyncStorageMetadata(expectedOldGeneration)
                        → PENDING→READY（0 行即失败）
              缺卡 STORAGE_UNAVAILABLE → 整卷停派（跳过、不重试）
              重试仅瞬态码白名单 ≤3 次（1s/2s 退避）；取消处理见下载 lane 入口
          内部分段（Stage 8，同一文件）：预检通过后建 Run → 先执行镜像清理并切入下载相位 → 每卷顺序建 Lane（复用自己的远端客户端）
              → 每个下载项一个 Download（预约 + 回滚登记）→ 每次重试一个 Attempt（写入阶段 + sink）
              每次尝试两次持锁：开 sink / finalize + 探针 + CAS；传输在两次持锁之间（不变量 13）
          → 元数据 / 缩略图（VideoMetadataExtractor / ImageMetadataExtractor）
          → 管线终态与结果簿记
        回到 runPipeline：管线结果交付 → 世代清扫（StaleGenerationSweeper.sweep）
        回到 consumeAndExecute：正常结清与回执交付（RunCounts 汇总三类动作）；异常收尾见图下④的规格入口
   ⑤ 进度：SyncProgressPublisher.progress（500ms 节流，统一覆盖 DELETING 与 DOWNLOADING 阶段）
        → SyncPreviewViewModel 透传 → SyncPreviewScreen.RunningContent 内部订阅（T10 已落地）
        → SyncNotificationHelper 前台通知
```

① 的 E8 见[扫描器接线](docs/specs/sync.md#扫描器接线)。④ 的 RunKey 分支及 legacy 入口见[待执行行的终态](docs/specs/sync.md#待执行行的终态runkey-运行)。管线取消见[下载 lane 与入口终态](docs/specs/sync.md#下载-lane-与入口终态)。双端删除的逐项计数和页面终态见[收尾断开规则](docs/specs/sync.md#收尾断开规则)的删除执行器段，隔离条目的处置见[双端删除与远端隔离区](docs/specs/sync.md#双端删除与远端隔离区)。

## 4. 播放与冷恢复数据流

```
冷启动 / 进程重建
  SyncPlayerApp.onCreate → AppLockManager（READING → LOCKED | UNLOCKED）
                        → initStorage()：dataset 行 + restoreVolumesAtStartup()，finally 开放卷就绪门
  MainActivity.onCreate → setContent { AppNavHost }
      锁定时导航内容整体撤下（不是盖一层），解锁后再组合

进入播放器 / 图片查看器（Browser / Search 回调）
  onNavigateToPlayer(currentId, ids) → QueueNavigationCoordinator.navigateToPlayer
    单消费者串行：prepare 快照 → 回填内存队列 VideoQueue → onReady 写 QueueToken 后导航
    完整 id 列表落私有快照文件（QueueSnapshotStore），SavedStateHandle 只存令牌
    QueueToken = QSNAP2|<type>|<snapshotId>|<currentId>|<mode:FULL|SINGLE>

PlayerViewModel（MVI）
  PlayerUiState        低频：isPlaying / isFullscreen / hasPlayerError / OrientationMode
  currentPosition       独立 StateFlow（200ms 轮询），与 UiState 隔离重组
  SeekPresentation      轨道/手势共用的定位会话（seekPresentation StateFlow）；唯一发布口 publishSeek 同步投影
                        progressScrubState（轨道）/ gestureSeekState（手势进度）/ uiState.isUserSeeking & seekTarget /
                        currentPosition。手势开始时冻结起点与时长（GesturePlayerView.frozenSeekDurationMs →
                        onGestureSeekStarted(anchorMs, frozenDurationMs)），松手按 base + offset 夹到冻结时长；
                        CANCEL 仅回滚（Idle）不 seek；commitSeek → Settling 由 SeekCommitListener 确认/超时收敛
  MediaRequestGate      loadVideo 每次单调递增 generation（MediaRequestKey）；迟到结果按 isCurrent 丢弃
  MediaQueueSnapshot    不可变队列快照 + revision（相同内容不变 revision）；相邻查询按首次出现（List.indexOf 语义）
  MediaActionGuard      回收防重入（tryBegin/finish）与 RefreshTicket（mediaId + operation + loadGeneration）防过期刷新覆盖
  ErrorEventPublisher   一次性 ErrorEvent(message, seq)，seq 守卫 clear；legacyFlow 兼容既有 errorFlow 调用
  TransientFeedback     默认 750ms 单调 token 计时；新 show 取消旧计时，加载完成不提前清除，clearIfCurrent 可选
  媒体源               MediaContentProvider content URI → ExoPlayer
                        内部卷直通 FD / 外部卷 CTR_V2 代理 FD 流式解密
  进度保存             saveProgress → channel → 单消费者 drain（完成序 == 入队序，单条 ≤5s）
                        → PlaybackRepository.saveProgress(videoId, position, duration)（Room）
  onCleared            关闭 channel 并有界 drain，不泄漏 ViewModel 引用

PlayerScreen 组合根（Stage 9，ADR-019）
  PlayerScreen.kt    只持有：会话状态（PlayerSessionState：currentMediaId / pendingAutoplay / isExiting / engineSession）、
                     引擎对象（ExoPlayer / GesturePlayerView / 监听器——`remember` 无键，seek-commit 监听器以 `(viewModel, exoPlayer)` 为键；身份不随重组变化）、
                     四个 DisposableEffect 的调用顺序（窗口 → 引擎监听 → 生命周期 → 手势）
                     togglePlay / switchToVideo / doExit、子调用、BackHandler
  无状态子文件       按固定顺序无条件调用；LaunchedEffect / DisposableEffect 的 key 集合与声明顺序不变
    PlayerLayout.kt          顶栏 / 底栏 / 设置面板 / 反馈层 / 错误遮罩（状态全部上提）
    PlayerFeedbackEffects.kt 增益与速度、面板守卫、撤销与错误 snackbar
    PlayerMediaSwitch.kt     换媒体：resetForMedia → preparePlayerForMedia
    PlayerGestureBinding.kt  手势监听器（createGestureListener）与绑定 effect（GestureBindingEffect）
    PlayerGestureReducer.kt  显式视频手势 FSM：Idle / Pending / EdgePending / EdgeBackCommitted / Seeking /
                      Brightness / Volume / Boosting / SuppressedUntilUp；输入为 ui.gesture 归一化信号
    PlayerGestureTypes.kt    手势相位 / 上下文 / 动作 / 双击分区纯数据定义
    PlayerLifecycleEffects.kt 引擎监听器与注册（createPlayerListener / PlayerEngineEffect）、进度轮询、ON_STOP 观察者、
                     窗口 / 方向 effect（PlayerWindowEffect / PlayerOrientationEffect）
    PlayerEngineSession.kt   prepare 代次绑定（EngineBinding mediaId + 单调 epoch）；引擎监听器经 validEngineBinding
                     结合 session.current 校验当前媒体/URI；tryAcceptEof 保证每次绑定至多接受一次 EOF；退出/窗口释放 invalidate
  手势语义            边缘返回只在 ACTION_MOVE 达阈值（内滑且横向占优）触发；双击在第二次合法 UP 提交，
                     分区与 Ripple 取首击按下坐标；Cancelled / Multi / 禁用统一 finishGesture（只 SeekCancel / BoostEnd）；
                     HoldEnd 只发 BoostEnd 清除倍速提示，不触发 Click
  测试入口           internal 重载多一个 createPlayer: (Context) -> ExoPlayer；公开签名不变，ExoPlayer.Builder 链
                     留在公开重载里 → PlayerScreenWiringTest 在 JVM 上断言 ViewModel / ExoPlayer 的调用与状态
  约定               新增播放器代码写进子文件，不写进 PlayerScreen.kt
  窗口归属           PlayerWindowEffect 进入时记下窗口亮度，退出时无条件写回（含「无覆写」）：亮度手势的覆写
                     不随退出残留（PlayerWindowEffectTest；SMOKE_TESTS.md 第 7 条第 6 步）
  仍需设备           进程重建后的 rememberSaveable、后台轮询真正停止、真实 setMediaItem / EOF 时序、手势命中、
                     锁屏与加密外卡媒体 → SMOKE_TESTS.md 第 7、8、15 条 + connectedDebugAndroidTest
  轮询输入           PlayerProgressPollEffect 的 effect 只以 isPlaying 为键；循环内用到的 composition 输入（isGestureSeeking）必须经
                     rememberUpdatedState 实时读取，不得改回启动时捕获的普通参数（6b5c39c 回归，1b41244 修复）

ImageViewer（三槽位窗口 + 单一输入所有者）
  ImageViewerViewModel
    ImageQueue.consumeIds(anchorId) 或 SavedStateHandle SAVED_IMAGE_IDS_KEY → parseSavedQueueIds
      → MediaQueueSnapshot（不可变 revision + 相邻查询）；MediaRequestGate.begin(id) 生成 (mediaId, generation)
    ViewerWindow(revision, previous, current, next)：每槽 ImageSlot(ImageSlotKey(imageId, generation),
      entity, metadata Loading/Ready/Failed, decode Empty/Loading/Ready/Failed, decodeKey, intrinsic)
    loadImage(id) 创建/复用三槽并加载元数据；commitTurn 只在 ViewerPageCoordinator 校验通过后旋转窗口
    loadMetadata → beginDecode（ViewerDecodeKey：slot / revision / widthPx / heightPx / kind）→ completeDecode
      按 decodeKey 精确校验；邻页始终以 Thumbnail 占位，最多为一个邻页（优先拖动方向）发起 Full 预取
    maybeMarkCompleted：仅当前页 metadata Ready 且 Full decode Ready 才写已看（completedVisit 每页重置；
      写入在独立 progressSaveScope，单条 5s 超时）
    MediaActionGuard：回收防重入 + RefreshTicket 防过期播放记录覆盖；ErrorEventPublisher / TransientFeedback
      复用 ui.state（覆盖层默认 750ms，加载完成不提前清除）
  ViewerImageSlots    至多 3 槽；当前页 ContentScale.Fit；邻页按 computeSlotOffsets 1:1 跟手（无邻页时 resistedDistance
                      阻尼，上限 min(72dp, 0.18W)）；buildViewerImageRequest 只开内存缓存、禁磁盘缓存
                      （加密来源不落明文缓存），缓存键含内容身份（id / dateSynced / fileSize / generation / 尺寸 / kind）
  ViewerPointerInput  单一指针输入所有者（Compose PointerInputModifierNode）→ ui.gesture.GestureKernel
                      → reduceViewerGesture（ViewerGestureReducer）→ ViewerAction（ToggleControls / DoubleTap / Turn /
                      Boundary / Dismiss / Return / Glide）
                      翻页判定（起始设计值，非设备实测）：D = min(60dp, 0.25W)、F = min(D, max(16dp, touchSlop))、
                      V = max(minFling, 600dp/s)、水平优势 1.25×；停顿 >80ms 释放速度按 0
                      放大贴边：distributeHorizontal 先夹在内容边界，余量连续移交 rawPageX；回拖先抵消越界
                      Pinch：双指锚定中点；剩余一指导航禁用仅平移；AllUp/Cancelled 在 ≤1.02× 收敛回适屏并恢复导航
                      CANCEL 只清 rawPageX/pullY（必要时 Return），不触发 Turn / Dismiss / Click / DoubleTap 业务提交
  ViewerMotionController
                      持有逐帧变换（ZoomPanState + rawPageX + pullY）与 MotionTokenGuard 动画所有权；每帧只写
                      Compose state，不经过 ViewModel StateFlow；turn 完成回调才提交窗口旋转
  ViewerPageCoordinator
                      原子提交 turn：token / queueRevision / source / target / 队列相邻性任一不符即拒绝并回中
  ViewerSemantics     clearAndSetSemantics 只暴露当前页单一焦点（文件名、单击切换控件、自定义动作；
                      缩放需当前页正文就绪且未超出 1×–5×，上一张/下一张仅按相邻可用性提供，边界不提供）
  ViewerShareGuard    分享 token + slot（ImageSlotKey）身份守卫；切页/重载/退出/手动取消使旧准备失效，
                      准备完成前再次核对 token 与当前槽位，旧页不弹分享面板也不弹迟到失败提示

进程重建后的恢复
  AppNavHost：在目标 ViewModel 构造之前异步 restoreVideoQueue / restoreImageQueue
              令牌非法 / 缺失 → 降级为仅当前媒体（SINGLE）
  进度：同视频重建用 live position；换视频 / 冷启动用 DB 记录
  同步与双端删除：统一走 SyncService（START_NOT_STICKY）+ RunKey；同进程重开页面按 activeRunKey / progress 重连并观察 runReceipts；进程死亡后不自动续跑，需用户重新扫描确认

缩略图 / 图片：Coil → MediaContentProvider（thumbs / media）
  冷进程先等卷就绪门 ≤5s，再取管道槽位 ≤2s；声明长度须 ∈ (0, 4MiB]
  图片查看器正文走 MediaUris.mediaUri(id)，邻页缩略图走 MediaUris.thumbUri(id)；两者均只开内存缓存（diskCachePolicy DISABLED）
```

## 5. 跨层关键不变量与决策索引

### 不变量（改代码前对照；违反任一条即拒绝合并）

1. **E8 扫描失败保护。** 部分远端快照绝不用于推导 `DELETE_LOCAL`。镜像删除只信同一次扫描的完整根索引：空列表、别名 / 阻断子树 / 非规范路径都不是缺席证明（[ADR-052](DECISIONS.md#adr-052-镜像删除的缺席证明改用完整远端根索引空列表与不完整枚举不作为删除依据)）。见[扫描器接线](docs/specs/sync.md#扫描器接线)。
2. **取消传播。** 业务取消须与普通失败分开处理。下载 lane 负责将工作取消传给 worker scope。判活、出口合流与入口分派见[下载 lane 与入口终态](docs/specs/sync.md#下载-lane-与入口终态)。
3. **下载两阶段提交**：`.tmp` → close 校验长度 → 原子 rename → 探针 → Room CAS → READY；`probePendingTmp` 为 `UNKNOWN` 时不盲目删 final（内卷 `existing == null || probe != PRESENT` 时删 DB 行，覆写覆盖下 `probe == PRESENT` 且 `existing != null` 时保留旧 READY 行；外卷因按 generation 隔离 final 路径，始终保留既有 `READY` 行，仅对本次新建的 PENDING 占位行执行 `deletePendingSyncPlaceholder` 条件清理）。（`storage/MediaFileStore.kt`、`sync/SyncStoragePort.kt` 与实现 `sync/DualVolumeSyncStoragePort.kt`、`sync/SyncDownloadPipeline.kt`）
4. **删除 fail-closed。** 存在性探测失败保留 DB 行。双端删除须在远端确认删除后才删本地；授权消费与复核分支见[收尾断开规则](docs/specs/sync.md#收尾断开规则)的删除执行器段。（`sync/SyncEngine.kt`、`storage/MediaFileStore.kt`）
5. **敏感信息边界**：密码 / 密钥 / 凭据 / path / 底层 message 不进 UI；`MediaKeyUnavailableException` 的 message 为 null。（`crypto/MediaCryptoMaster.kt`、`sync/SyncSafeLog.kt`、`provider/MediaContentProvider.kt`）
6. **结构化错误**：`SyncException(code, …)` 且 message=null；UI 只做 错误码 → 资源文案。错误码 × 场景（提示 / 预览页 issue）的映射只有一张真值表 `syncErrorResources(code)`（穷尽、无 `else`）；错误文案永不包含主机名（`SyncException.host` 仅用于诊断）。（`domain/sync/SyncException.kt`、`sync/ErrorMessageMapper.kt`）
7. **sync 只经端口触存储**：新代码不直接碰 `MediaFileStore`，统一走 `SyncStoragePort`（DI 绑定 `DualVolumeSyncStoragePort`）；`MediaContentProvider` 只经 `storage.VolumeRestorePort`（同一单例的窄视图）触发卷恢复；十个消费者的 `storagePort` 构造参数已必填（T8 完成，ADR-013；`ScanStorageProbe`，ADR-020；两个 metadata extractor，ADR-022）；`SyncEngine` 为「两端删除确认」在注入端口外包了一层委托（只改写 `removeLocalFiles`），不是第二个实现。读路径已全部经端口（Stage 7b，ADR-020），缩略图写路径也已迁移（Stage 7c，ADR-022：端口成员 `writeThumb(id, bytes)` / `writeThumb(ref, bytes)` 纯转发，行→ref 路由留在 extractor，且 fail-closed——外部 `CTR_V2` 行元数据齐全走 by-ref，`internal` + `PLAIN` 行走 by-id，其余组合（行取不到、外部卷元数据不全、其他卷 / 格式）只记安全日志、不写，ADR-030）。不变量对 sync 包的读、写、删路径**全部成立**：sync 包内只有端口实现 `sync/DualVolumeSyncStoragePort.kt` 引用 `MediaFileStore`。（`di/SyncModule.kt`、`sync/SyncEngine.kt`、`sync/ScanStorageProbe.kt`、`sync/SyncStoragePort.kt`、`provider/MediaContentProvider.kt`）
8. **队列快照先于导航**：`QueueToken` 只在快照落盘、内存队列回填完成后写入；恢复发生在 ViewModel 构造之前。（`navigation/QueueNavigationCoordinator.kt`）
9. **依赖方向**：§2.2 矩阵 + 包级无环；白名单只减不增。（`scripts/arch_check.py`、`scripts/arch_baseline.json`）
10. **配置写入与运行互斥**：源 / 关系的保存与删除都经 `SyncConfigurationGate.write {}`（契约在 `domain/sync`，实现 `sync/ConfirmedMirrorPlan.kt` 的 `SyncConfigurationWrites`；失败或取消也递增 revision）；同步运行与双端删除在同一 mutex 下读取配置并记下当时的 `revision`；之后每次复核 `isCurrent()` 若发现 `revision` 已变则重跑校验——捕获的配置仍与现状一致则本轮**继续**，校验失败（含校验抛异常）才放弃本轮。（`domain/sync/SyncConfigurationGate.kt`、`sync/SyncEngine.kt`、`data/repository/Sync*Repository.kt`）
11. **契约定义在消费方，实现留在适配器侧**：跨层依赖只经消费方拥有的窄契约——`data.repository.HostFingerprintStore`（实现在 `sync.sftp.SyncPlayerHostKeyVerifier`）、`storage.VolumeRestorePort`（实现在 `DualVolumeSyncStoragePort`）、`domain.sync.SyncConfigurationGate`（实现在 `SyncConfigurationWrites`）、`domain.io.SeekableReadHandle`（实现在 `storage.volume`）。上层不得 import 实现类；接线只在 `di/`。TOFU 信任库的适配器经惰性委托构造：信任库不可读时保持"指纹读为 null、连接拒绝"的 fail-closed 语义，不得升级为启动崩溃。（`di/SyncModule.kt`、`data/repository/HostFingerprintStore.kt`、`storage/VolumeRestorePort.kt`；ADR-008）
12. **sync 不命名 Activity**：`sync/` 只依赖 `sync/SyncContentIntentFactory` 契约；后台入口（同步通知）打开哪个 Activity、带哪些导航 extras 只在 `di/SyncModule.kt` 决定。新增后台入口时同样先在 sync 侧声明契约，接线留在 `di/`。矩阵对 sync 四个组件（`sync_usecase` / `sync_port_impl` / `adapter_remote` / `sync_ui`）禁引用 `app_root`，`arch_check.py` 自测 `_t_sync_app_root`。（ADR-016）
13. **下载传输在配置锁外**：每次成功下载尝试两次取得配置锁——第一次核验配置并打开 sink，第二次重新核验配置并完成 finalize、可读性探测和 CAS；网络传输、正常关流和远端版本复核位于两次持锁之间；CAS 后的取消检查仍在第二次锁内。回滚登记的清理恰好一次（`cleanUpAttempt` 末尾清零）。取消收尾见[下载 lane 与入口终态](docs/specs/sync.md#下载-lane-与入口终态)。（`sync/SyncDownloadPipeline.kt`，ADR-017）
14. **保护在飞异常及已定结果。** 扫描器、下载 lane、删除执行器与关系编辑页共用 `CleanupBoundary`。各站点负责区分业务操作与展示簿记，异常选择及交付条件见[收尾断开规则](docs/specs/sync.md#收尾断开规则)。取舍见 ADR-024、025、027、028、029、031、032。

### DECISIONS.md 索引

| 编号 | 决策 | 影响的层 |
|---|---|---|
| [ADR-001](DECISIONS.md#adr-001-单-app-模块) | 单 `:app` 模块，不拆 Gradle 模块 | 全局 |
| [ADR-002](DECISIONS.md#adr-002-默认全量检查门禁) | 默认全量 `./scripts/check.sh` 门禁 | 工程实践 |
| [ADR-003](DECISIONS.md#adr-003-双卷两阶段提交与删除-fail-closed) | 双卷两阶段提交 + 删除 fail-closed 边界 | storage / sync / provider |
| [ADR-004](DECISIONS.md#adr-004-双队列独立实例策略) | 双队列独立实例策略 | sync |
| [ADR-005](DECISIONS.md#adr-005-场景化错误映射原则) | 场景化错误映射原则 | sync / ui / settings |
| [ADR-006](DECISIONS.md#adr-006-依赖方向门禁与只减不增白名单) | 依赖方向门禁 + 只减不增白名单 | 全局 |
| [ADR-007](DECISIONS.md#adr-007-统一五步门禁与只减不增静态护栏演进-adr-002) | 统一 `./scripts/check.sh` 五步门禁与隔离 tmpdir | 工程实践 |
| [ADR-008](DECISIONS.md#adr-008-端口契约定义在消费方实现留在适配器侧) | 跨层依赖只经消费方拥有的窄契约，接线集中在 `di/` | 全局 |
| [ADR-009](DECISIONS.md#adr-009-同步端口契约与实现分文件存储卷注册表上移) | `SyncStoragePort` 契约与实现分文件；`MediaVolumeRegistry` 上移到 `storage`，`storage.volume` 保持叶子 | sync / storage |
| [ADR-010](DECISIONS.md#adr-010-错误码场景真值表与预览页进度订阅隔离) | 错误码 × 场景单一真值表；错误文案不含主机名；预览页进度订阅隔离在 `RunningContent` | sync / settings / ui |
| [ADR-011](DECISIONS.md#adr-011-查看方契约组件-playback-与跨功能共享状态下沉-uistate) | 查看方契约归 `playback`（实现留在 owner，`di` 绑定一次）；跨功能共享的订阅助手 / `ErrorEvent` 归 `ui.state` | browser / player / imageviewer / settings / navigation / di |
| [ADR-012](DECISIONS.md#adr-012-ui-装配归位业务菜单归功能包hilt-模块归-di共享返回守卫) | 业务菜单归 `browser`、Hilt 模块归 `di/`（限定符留消费方包）、设置页共享一次性返回守卫 | `ui` / `navigation` / `di` / `settings` |
| [ADR-013](DECISIONS.md#adr-013-存储端口必填注入远端客户端工厂契约化并下沉-di) | `SyncStoragePort` 参数一律必填、`LegacySyncStoragePort` 退到测试源集；`RemoteFileClientFactory` 契约化并在 `di` 构造 | `sync` / `di` / `browser` / `settings` |
| [ADR-014](DECISIONS.md#adr-014-队列契约归-playback锚定队列双单例与保存键) | 锚定队列、`VideoQueue` / `ImageQueue` 与保存键归 `playback.queue`；`navigation` 只做协调 | player / imageviewer / navigation / playback |
| [ADR-015](DECISIONS.md#adr-015-网格项归-browser类型无关的-detailcard) | 网格项归 `browser`；`ui.components` 只留类型无关的 `DetailCard` | ui / browser / settings / sync |
| [ADR-016](DECISIONS.md#adr-016-同步通知的内容-intent-契约化并下沉-di) | 同步通知的 PendingIntent 经 `sync/SyncContentIntentFactory` 契约取得，目标 Activity 与导航 extras 只在 `di` 接线；sync 四个组件不得引用 `app_root` | sync / di |
| [ADR-017](DECISIONS.md#adr-017-下载管线按-runlanedownloadattempt-分段) | `SyncDownloadPipeline` 按 `Run` / `Lane` / `Download` / `Attempt` 分段（单文件内）；传输在配置锁外 | sync |
| [ADR-018](DECISIONS.md#adr-018-bouncycastle-单版本钉齐发版前-keep-rule-门禁不加-release-变体单测) | bcprov / bcutil / bcpkix 钉同一 `version.ref`；`scripts/release_keep_check.sh` 在 `assembleRelease` 后检查 R8 之后的 dex，失败不归档不打 tag；门禁不含 release 变体单测 | build / release |
| [ADR-019](DECISIONS.md#adr-019-playerscreen-以-createplayer-接缝钉在-jvm-测试之后并按组合根拆分) | `PlayerScreen` 多一个 `createPlayer` 接缝（公开签名不变），屏幕接线在 JVM 上有测试；文件按「组合根 + 无状态子文件」拆分 | player |
| [ADR-020](DECISIONS.md#adr-020-sync-读路径全面经存储端口stage-7b) | sync 的读路径全部经 `SyncStoragePort`：可用空间、ref 级 `probeFinalized`；扫描期 store 异常在端口边界折叠为 `IO_ERROR`（E8 结果不变） | sync / settings |
| [ADR-021](DECISIONS.md#adr-021-环境债清偿死偏好项停止声明未用字符串删除机械告警清零security-crypto-110-留守) | 环境债：五个死偏好项停止声明（不清理、不复用）、44 个未用字符串删除、`player` 包之外的机械编译告警与 lint 子集清零（`player/**` 的余量由 ADR-026 清零）、留守 `security-crypto 1.1.0` 并显式标注 | data / browser / crypto / storage / navigation / sync |
| [ADR-022](DECISIONS.md#adr-022-缩略图写入经存储端口stage-7c) | 缩略图写入经 `SyncStoragePort`：`writeThumb(id, bytes)` / `writeThumb(ref, bytes)` 纯转发（异常原样传播、取消不被吞），行→ref 路由留在 extractor；不变量 7 对 sync 包的读、写、删路径全部成立 | sync / storage |
| [ADR-023](DECISIONS.md#adr-023-runkey-运行在管线接管前失败清行不回退成-pending) | RunKey 运行的行身份校验、失败清理、回执交付与重新确认见[待执行行的终态](docs/specs/sync.md#待执行行的终态runkey-运行)。 | sync |
| [ADR-024](DECISIONS.md#adr-024-终态-lastsync-快照写入是-best-effort不改变运行结果) | 下载预检及完成、致命终态的 lastSync 快照。现行调用点见[终态簿记](docs/specs/sync.md#终态簿记lastsync-快照与同步日志)。 | sync |
| [ADR-025](DECISIONS.md#adr-025-失败处理分支内的簿记写入同样是-best-effort关闭-adr-024-残余项) | 管线与删除执行器的指定失败快照和历史行，以及管线的旧日志清理。现行调用点见[终态簿记](docs/specs/sync.md#终态簿记lastsync-快照与同步日志)。 | sync |
| [ADR-026](DECISIONS.md#adr-026-player-编译告警清零预取通道改用会话-job-的子作用域启动不加-suppress) | `player/**` 编译告警清零：预取通道改用 `CoroutineScope(scope.coroutineContext + job).launch`（不加 `@Suppress`），其余为机械 lint；`StorageModule.kt` 的 `UseKtx` 有意保留（需要 `commit()` 的 `Boolean`） | player / di |
| [ADR-027](DECISIONS.md#adr-027-结果定下之后的簿记写入全部-best-effort删除成功分支逐文件审计行与-pending-行结清关闭-adr-025-残余项) | 删除成功或部分失败的终态簿记、下载逐文件失败审计及 pending 行结清。见[终态簿记](docs/specs/sync.md#终态簿记lastsync-快照与同步日志)及[待执行行的终态](docs/specs/sync.md#待执行行的终态runkey-运行)。 | sync |
| [ADR-027 补记](DECISIONS.md#adr-027-补记已出队-runkey-的致命异常与页面复核) | 已出队 RunKey 的执行体逃出 `Error` 时由引擎补发要求复核的回执、修正本轮进度并清行，再原样重抛。适用阶段与交付规则见[待执行行的终态](docs/specs/sync.md#待执行行的终态runkey-运行)。 | sync |
| [ADR-028](DECISIONS.md#adr-028-收尾三处全部-best-effort删除执行器-finally-的断开异常扫描失败汇总行预览页无动作快照关闭-adr-027-残余项) | 引入删除执行器的收尾断开保护，以及普通干跑 E8 汇总行和预览页无动作快照的簿记保护。现行分支见[终态簿记](docs/specs/sync.md#终态簿记lastsync-快照与同步日志)。 | sync |
| [ADR-029](DECISIONS.md#adr-029-扫描器收尾断开全部-best-effort干跑与镜像清理的-finally-不再替换已定结果关闭-adr-028-残余风险-1) | 扩展到普通干跑、删除复核和镜像完整根三处断开。现行异常合流与结果交付见[收尾断开规则](docs/specs/sync.md#收尾断开规则)及[扫描器接线](docs/specs/sync.md#扫描器接线)。 | sync |
| [ADR-030](DECISIONS.md#adr-030-缩略图路由-fail-closed-与-by-id-写入的大小上限和两阶段提交) | 缩略图路由 fail-closed 三态：行取不到或外部卷元数据不全时只记安全日志、不写，不再回退到内部明文路径；by-id 写入补上按明文计的大小上限与 tmp→rename，最终路径不变 | sync / storage |
| [ADR-031](DECISIONS.md#adr-031-补记的适用范围) | 扫描、下载、删除与关系编辑共用收尾边界。失败转换与关闭分别选择继续传播的异常，见[收尾断开规则](docs/specs/sync.md#收尾断开规则)。 | sync |
| [ADR-032](DECISIONS.md#adr-032-下载-lane-的客户端收尾一经开始就在-noncancellable-里做完) | 下载 lane 的客户端释放涉及出口、失败丢弃、建连重试及下载重试。见[下载 lane 与入口终态](docs/specs/sync.md#下载-lane-与入口终态)。 | sync |
| [ADR-033](DECISIONS.md#adr-033-浏览排序只有一个定义平铺与目录模式共用全序比较器dao-不再按浏览模式排序) | 浏览文件排序的决策背景与取舍；现行规则见 [Browse 排序约定](docs/specs/conventions.md#browse-排序约定浏览排序)。 | browser / data |
| [ADR-034](DECISIONS.md#adr-034-smb-适配器对未发布的-cifs-context-采用与-sftp-相同的半建连释放) | SMB 未发布 context 的所有权与一次关闭尝试。协商失败后的 socket 补关见 ADR-037，现行规则见[适配器的半建连](docs/specs/sync.md#适配器的半建连)。 | sync |
| [ADR-035](DECISIONS.md#adr-035-浏览排序的降序是升序的严格反转数值轴并列项其他文件组与文件夹组随方向倒序) | 浏览排序三个轴的降序改为对应升序在去重前的严格反转（数值轴并列项、其他文件组与文件夹组随方向倒序）；现行规则见 [Browse 排序约定](docs/specs/conventions.md#browse-排序约定浏览排序)。 | browser |
| [ADR-036](DECISIONS.md#adr-036-主机密钥变更恢复与同步关系编辑保护) | 主机密钥恢复与关系编辑保护。 | settings / sync |
| [ADR-037](DECISIONS.md#adr-037-smb-协商失败后的-socket-补关) | SMB 协商失败后的 socket 补关及 release 字段保留。现行规则见[适配器的半建连](docs/specs/sync.md#适配器的半建连)。 | sync / release |
| [ADR-038](DECISIONS.md#adr-038-sftp-握手断开采用客户端阶段与输入流证据) | SFTP 握手断开的证据选择与兼容性取舍。现行规则见[重试白名单](docs/specs/sync.md#重试白名单)。 | sync |
| [ADR-039](DECISIONS.md#adr-039-取消远端浏览时保留阻塞握手的原有退出与清理顺序) | 取消远端浏览时保留阻塞握手的原有退出与清理顺序 | settings / sync |
| [ADR-040](DECISIONS.md#adr-040-破坏性删除整轮持有配置写互斥与会话级隔离区校验的适用条件) | 破坏性删除整轮持有配置写互斥；会话级隔离区校验绑定单条连接实例 | sync |
| [ADR-041](DECISIONS.md#adr-041-双端删除共同准备阶段smb-放弃会话级跳过与外层断开终态交付) | 双端删除共同准备阶段（A → B）、SMB 放弃会话级跳过与外层断开终态交付 | sync |
| [ADR-042](DECISIONS.md#adr-042-双端删除并发度按协议区分sftp-3-路smb-固定单-lane) | 双端删除并发度按协议区分：SFTP 3 路、SMB 固定单 lane | sync |
| [ADR-043](DECISIONS.md#adr-043-方案-b每-lane-独立隔离子目录阶段-a-只读与删除运行-id-回执绑定) | 方案 B：每 lane 独立隔离子目录、阶段 A 只读与删除运行 ID 回执绑定 | sync |
| [ADR-044](DECISIONS.md#adr-044-合并扫描与计划模型统一一次远端枚举互斥产出三类计划) | 合并扫描与计划模型统一：一次远端枚举互斥产出三类计划 | sync |
| [ADR-045](DECISIONS.md#adr-045-阶段-3同步与双端删除统一执行编排) | 同步与双端删除统一经 RunKey + SyncService 编排，移除进程内删除任务入口（取代 ADR-004 双队列） | sync / di |
| [ADR-048](DECISIONS.md#adr-048-图片缩略图纳入文件夹缩略图马赛克) | 文件夹缩略图马赛克的候选 = 全深度后代的视频 ∪ 图片（按名称序取前 9 个 id） | browser |
| [ADR-049](DECISIONS.md#adr-049-同步预览合并为单一计划下载移除副本与永久删除一次确认) | 同步预览合并为单一计划：下载、移除副本与永久删除一次确认、一个 RunKey；移除 `SyncMode` 与路由参数 `initialTab`（完成 ADR-044 / ADR-045 的阶段 4） | sync / navigation |
| [ADR-050](DECISIONS.md#adr-050-删除阶段进度按已完成路径计数并在进度卡展示) | 仅路径发布的进度把 `completedFiles` 抬到已完成路径数；删除阶段也渲染进度卡（只有文件计数） | sync |
| [ADR-051](DECISIONS.md#adr-051-图片提取-exif-先于缩略图并按方向转正失败延后收敛) | 图片提取顺序 bounds → EXIF → 缩略图：缩略图按 EXIF 方向转正、提交显示宽高；EXIF 读取失败不早退，缩略图之后才收敛为提取失败 | sync / storage |
| [ADR-052](DECISIONS.md#adr-052-镜像删除的缺席证明改用完整远端根索引空列表与不完整枚举不作为删除依据) | 镜像删除的缺席证明只信完整远端根索引：`presence == ProvenAbsent` 才删，空列表 / 不完整枚举 fail-closed；每个目录枚举两遍，符号链接与媒体同名目录记为阻断路径（取代逐个 `probePresence`） | sync |
| [ADR-056](DECISIONS.md#adr-056-自定义三槽位图片翻页与原子提交) | 图片查看器不引入 `HorizontalPager`，保留单一输入所有者；三槽位窗口 + `ViewerPageCoordinator` 原子提交；已看延后到当前页正文解码成功 | imageviewer / ui / playback |
| [ADR-057](DECISIONS.md#adr-057-共享物理输入识别内核与独立业务状态机) | 共享纯 Kotlin 物理输入内核 `ui.gesture` 与跨查看器契约（`playback` / `ui.state`）；两端业务状态机独立；保留 ADR-019 接线（当前 4 个 effect） | ui / playback / player / imageviewer |
