# Architecture & Tech Stack

> 本文档是 Sync Player 架构与选型的权威来源。`AGENTS.md` 仅引用本文，不重复完整信息。

## Tech Stack

| Category | Library | Version |
|---|---|---|
| Language | Kotlin | 2.5.0 |
| Build | Gradle 9.9.4 / Android Gradle Plugin | 9.5.3 |
| Annotation Proc | KSP | 2.3.15 |
| UI | Jetpack Compose + Material 3 | BOM 2026.12.00 |
| Architecture | MVI (Player) / MVVM + Repository, Hilt DI | Hilt 2.61 |
| Database | Room (schema **v6**, `exportSchema=true`) | 2.8.5 |
| Player | Media3 / ExoPlayer | 1.11.2 |
| SMB | jcifs-ng | 2.1.10 |
| SFTP | SSHJ (with custom TOFU Verifier) | 0.41.2 |
| Testing | JUnit 4, MockK, Robolectric, Coroutines Test, Turbine | 4.13.2 / 1.14.13 / 4.18.1 / 1.2.1（JBR 25 要求 Robolectric ≥ 4.17、MockK ≥ 1.14） |
| Crypto | BouncyCastle (`bcprov-jdk18on` for NTLM MD4; `bcutil-jdk18on` + `bcpkix-jdk18on` pinned to the same `version.ref`) | 1.87 |
| Security | androidx.security.crypto | 1.1.0 |
| Biometric | androidx.biometric | 1.1.0 |
| Images | Coil Compose | 2.7.0 |
| EXIF | androidx.exifinterface | 1.4.2 |
| Async | Coroutines + Flow | 1.11.0 |
| Preferences | DataStore Preferences | 1.3.0 |
| Navigation / Lifecycle / Activity | Navigation 2.10.2 / Lifecycle 2.11.1 / Activity-Compose 1.13.1 / Core-KTX 1.20.0 / AppCompat 1.8.0 | - |

Versions are centralized in `gradle/libs.versions.toml` (single source of truth). Do not pin versions inline in `app/build.gradle.kts`.

BouncyCastle ships as three artifacts (`bcprov` / `bcutil` / `bcpkix`); all three resolve to the single `bouncycastle`
version above. sshj pulls `bcpkix` (and through it `bcutil`) transitively at an older release; two BC versions on one
classpath either duplicate classes (bcutil 1.84 vs bcprov 1.87, caught by `checkDebugDuplicateClasses`) or mix
internals from different releases (bcpkix). Bump the three together, then re-run the release keep-rule check
(`scripts/release_keep_check.sh`) and [SMOKE_TESTS.md](../../SMOKE_TESTS.md) item 2.

**兼容性约束（AppCompat ≥ 1.8.0）**：`MainActivity` 继承 `AppCompatActivity`，其 `setContentView` 不走 `ComponentActivity` 自身的 view-tree owner 初始化。Navigation 2.10 的 `NavHost` 在首次组合时要求 decorView 上已挂 `ViewTreeNavigationEventDispatcherOwner`，该 owner 只由 `ComponentActivity.initializeViewTreeOwners()`（Activity ≥ 1.12 公开方法）设置；AppCompat 1.7.x 的 `setContentView` 不会调用它 → 全新安装首次启动即闪退（`IllegalStateException: No NavigationEventDispatcher was provided via LocalNavigationEventDispatcherOwner`，2026-12-01 v13.5.1）。因此 **Activity-Compose ≥ 1.12 / Navigation ≥ 2.10 时 AppCompat 必须 ≥ 1.8.0**，三者需同步升降。

## Architecture Patterns

### 分层

```
Compose UI (Screen composables)
  ↓ StateFlow / callbacks / Navigation
ViewModel (MVVM) / PlayerViewModel (MVI)
  ↓
Use case / service (FileOperationsUseCase, UndoDeleteUseCase, SyncService)
  ↓
Engine / Repository / Storage (SyncEngine, Repositories, MediaFileStore)
  ↓
Room DAO / RemoteFileClient (SMB/SFTP)
```

> 上图是概念分层。包级依赖方向矩阵（谁不得引用谁）、当前已实施范围与存量违例数量见
> [`ARCHITECTURE.md`](../../ARCHITECTURE.md)，由 `scripts/arch_check.py` 门禁强制（白名单只减不增）。

### 通用规则
- **General**: MVVM + Repository, Hilt DI。
- **Player**: **MVI pattern** with unified `PlayerUiState`。
- **Single Activity**: 所有 screen 是 `@Composable`，Navigation Compose 导航。
- **同步关系编辑页**：表单相对载入快照有改动时，系统返回和顶部返回先确认放弃；加载中、保存中或保存成功后不提示。保存期间冻结四个字段、浏览入口和来源选择器的下拉锚点，ViewModel 拒绝在途编辑；失败后恢复编辑并保留表单。已打开的选择器或对话框优先处理返回。浏览在途时关闭「浏览远端目录」弹窗会取消在途浏览、同步复位浏览状态并作废其结果的发布，不清空连接测试结果，也不取消在途连接测试；协程取消不会打断底层阻塞。线程和已取得的 socket 可能留到当前阻塞操作返回或失败（含超时）及后续清理结束。未发布句柄按半建连规则释放，整个握手没有固定的完成时限。
- **颜色**: 页面与控件不写 `Color(0x…)` 字面量；颜色取自 `MaterialTheme.colorScheme` / `LocalExtendedColors` / `ui/theme/Color.kt` 的静态 token（示例而非封闭清单：Compose 的具名颜色与派生颜色，如 `Color.White`、`Color.Black.copy(…)`，也在用）。允许写十六进制字面量的定义文件恰好三个：`ui/theme/Color.kt`（静态 token）、`ui/theme/Theme.kt`（明暗配色与 `ExtendedColors`）、`player/AuroraPlayerUi.kt`（Aurora 固定配色，`AuroraTokens`）。播放器的例外仅限 Aurora 固定配色；Aurora 控件仍引用 `AuroraTokens`。
- **颜色守卫**: `ColorTokenGuardTest`（测试源集 `ui/theme`）扫描 `app/src/main/java` 下全部 `.kt`，按相对该根的完整路径整文件豁免上述三个定义文件。行注释识别 LF / CRLF / 独立 CR，块注释可嵌套；首行 `#!`（可位于 UTF-8 BOM 后）按注释处理。扫描时遮蔽注释、字符字面量及整个单行或原始字符串，保留换行；单行字符串处理反斜杠转义，原始字符串以末尾连续引号的最后三个关闭。字符串的插值阈值 `n` 取开引号前的美元前缀长度（默认 1）；至少 `n` 个连续未转义美元符紧接 `{` 时，末尾 `n` 个美元符引入表达式，表达式内平衡花括号并跳过注释、字符和按自身阈值处理的嵌套字符串。命中形状为 `Color`（位于文本开头，或前一 Unicode 码点不属于字母 `L`、数 `N` 或 `_`）加左括号、一个连续十六进制字面量（`0x` / `0X` 后至少一位，可带 `L` / `l`）、可选尾随逗号和右括号，各部分间可有空白或注释，可跨行，报 `Color` 所在行。文本匹配不解析符号，同形的同名函数也会报；别名、import 重命名、其他实参形状（命名参数、数字下划线、`UL`、十进制、二进制、多参数如 `Color(0xFF, 0x01, 0x02)`）及模板内调用不在匹配范围。反引号标识符未解析，带反引号的调用名可漏报，名称中的引号还可能遮蔽随后的真实调用。Gradle 经 system property 传入源码根，找不到有效根或豁免后受扫文件数为零时守卫失败。源码文本（与守卫同源枚举全部 `.kt`，含 Gradle 默认排除目录）纳入任务输入指纹，字节码不变也会按源码内容重新判定任务结果。新增生产 source set 时要一并纳入守卫与测试输入。

### State Splitting（高频状态隔离）
- 高频更新（如播放位置）**必须**放在独立 `StateFlow`，与主 `UiState` 分离，防止全屏重组。
- `PlayerViewModel.currentPosition`（200ms 轮询）独立于低频 `PlayerUiState`。定位相关的高频/中间状态也各自独立：`seekPresentation`（`SeekPresentation`，唯一发布口 `publishSeek` 同步投影）、`progressScrubState`（轨道拖动）、`gestureSeekState`（手势 seek 进度）、`overlayState`（临时提示与长按倍速）。屏幕根只订阅低频布尔（例如 `gestureSeekState.map { it.isSeeking }.distinctUntilChanged()`），拖动 tick 留在进度区子树。
- **图片查看器的高频变换不进 ViewModel**：`ImageViewerViewModel` 只发布低频 `uiState`（当前实体、播放记录、控件显隐、覆盖层、加载状态）与 `window: StateFlow<ViewerWindow?>`（三槽位身份、元数据/解码状态、队列 revision）。缩放、平移、越界跟手、下拉与滑行动画逐帧保存在 `ViewerMotionController` 的 Compose state，经 `graphicsLayer` 直接读取；指针输入由 `ViewerPointerInput` 单一所有者驱动 `ViewerGestureReducer`，不逐帧写回 VM StateFlow。翻页仅在 `ViewerPageCoordinator` 校验通过并调用 `commitTurn` 时旋转窗口。
- 同步与双端永久删除均由前台 `SyncService`（`RunKey`）统一执行。离开页面后由后台服务继续运行，重进预览页按 `SyncEngine.activeRunKey` 与 `runReceipts` 重连运行或终态，进度从引擎独立订阅。
- 冷启动锁态先发布 READING。导航内容仅在 UNLOCKED 时组合，锁定时业务窗口随导航内容撤下。

### Recomposition Isolation（重组隔离）
- 订阅高频状态的 Composable（如进度条）**必须**提取为独立函数，使轮询驱动的重组不传播到兄弟 UI（按钮、图标）。
- 低频状态（isPlaying, isFullscreen）**必须**以 primitive 参数下传，不在子 Composable 内用 StateFlow 订阅。
- 顶层 Screen 收集的 StateFlow 订阅不应扩散到子 Composable；用稳定参数/`derivedStateOf` 隔离。
- 图片查看器的 `ViewerImageSlots` 每槽以 `ImageSlotKey(imageId, generation)` 为 `key`：当前页始终 Full 解码，邻页始终以 Thumbnail 占位，并最多为一个邻页（优先拖动方向、且元数据就绪）发起 Full 预取；`ViewerSemantics` 用 `clearAndSetSemantics` 只暴露当前页一个无障碍节点（相邻槽位不单独聚焦）。

### 媒体手势分层：共享内核 vs 独立业务状态机
- **共享层（无业务状态）**：
  - `ui.gesture`（`GestureKernel` / `AxisResolver` / `TapArbiter` / `GestureVelocity` / `GestureEdges` / `GestureInput` / `GesturePolicy`）是纯 Kotlin 物理输入识别内核：轴锁定（默认横向优势 1.25×）、touchSlop 观测、单击/双击/长按仲裁、速度过滤与边缘分类；`GestureInput` / `GestureSignal` / `CancelReason` 是两端共用的归一化协议，不 import Android/Compose，也不认识播放器或图片查看器。
  - `ui.state` 放跨功能表现状态：`ErrorEventPublisher`（复用既有 `ErrorEvent(message, seq)`）、`TransientFeedback`（默认 750ms 单调 token 计时）与 `RetryableSubscription`。
  - `playback.queue` 放不可变队列快照与相邻查询（`MediaQueueSnapshot` / `QueueDirection` / `QueueNeighbors`）及保存队列解析（`SavedQueueIds.parseSavedQueueIds`）；`playback.session.MediaRequestGate` 负责每次加载的单调代次，`playback.actions.MediaActionGuard` 负责按媒体防重入与 `RefreshTicket` 过期守卫。`playback` 仍只依赖 `domain`。
- **独立层（业务状态机，各留功能包）**：`player.PlayerGestureReducer` / `PlayerGestureTypes` 只实现视频相位（定位、亮度/音量、长按倍速、边缘返回、抑制到全松）；`player.PlayerEngineSession` 只维护引擎 prepare 代次与一次性 EOF。`imageviewer.ViewerGestureReducer` / `ViewerPageCoordinator` / `ViewerMotionController` / `ViewerPointerInput` 只实现图片平移/缩放、跟手翻页、下拉退出与动画所有权。两端都消费 `GestureSignal`，但业务类型与动作互不引用，也不把任何一端的分支塞进共享内核。
- 取消协议统一：适配器把平台取消（Compose 指针取消、`ACTION_CANCEL`、被消费、指针丢失、几何/媒体变化、生命周期、分离等）归一为 `CancelReason`，经 `GestureKernel.reset` 输出 `Cancelled`；业务 reducer 只做清理（视频：`SeekCancel` / `BoostEnd`，图片：必要时 `Return`），**不触发任何业务提交**。

浏览页用筛选图标角标提示筛选已启用，在菜单中选「全部」清除筛选；播放状态可选未播放、播放中或已看完，也可筛选回收站（平铺模式覆盖全库），评分和星级筛选入口隐藏，旧星级筛选请求保持关闭，不影响现有评分数据。文件长按打开操作面板，可分享或从面板进入多选。点击当前目录名打开目录树。标准与紧凑列表、网格及瀑布流分别记住文件夹滚动位置；网格和瀑布流各自持久化列数，列表样式作为布局偏好持久化。

浏览和搜索的媒体点击在计算调度器构造队列；浏览同时生成返回定位快照。仅当前展示快照仍有效时才发布结果并导航；新点击或页面销毁取消在途构造。

## Key Directories

> 生产代码共 251 个 `.kt`（`app/src/main/java`），下表按包列出关键文件。组件分类规则与存量违例见
> [`ARCHITECTURE.md`](../../ARCHITECTURE.md) 与 `scripts/arch_check.py`；标 ⚠ 的条目是已知待改造项。

```
app/src/main/java/cn/vectory/syncplayer/
├── MainActivity.kt              # Single Activity — Compose host, app-lock gate, navigation,
│                                #   notification intent 消费（按内容身份防重放）
├── SyncPlayerApp.kt             # Application — Hilt, AppLockManager, crypto provider setup, initStorage()
│                                #   （storage_dataset 单行 + restoreVolumesAtStartup，失败不阻塞启动）
│
├── audio/AudioGainAnalyzer.kt   # RMS/peak dB analysis via MediaExtractor+MediaCodec
│
├── browser/                     # File browser
│   ├── BrowserScreen.kt            # Entry composable: state wiring, dialogs, onboarding card
│   ├── BrowserTopBar.kt            # Top bar (folder, search, sync, sort/filter)
│   ├── BrowserContent.kt           # View-mode dispatcher (list/grid/staggered) + items + scrollbar
│   ├── BrowserContentCoordinator.kt  # 内容管道（自 BrowserViewModel 等价抽出）：folder/filter/sort/star/view
│   │                                   #   状态的 Flow 链 + 5 项浏览偏好的加载与持久化
│   ├── BrowserSortFilter.kt        # Sort/filter dropdown sections
│   ├── BrowseItemBuilder.kt        # Pure data builder: filter/sort/star/folder → List<BrowseItem>；文件夹缩略图马赛克取全深度后代的视频 / 图片按名称序前 9 个 id（ADR-048）
│   ├── BrowseReturnFocus.kt        # 返回居中定位契约（ReturnFocusTarget + Bundle/SavedStateHandle 读写消费、邻近窗口、四级回退与居中位移计算）
│   ├── BrowserViewModel.kt         # Folder nav, sort/filter, view modes, firstRunState, undo
│   ├── FirstRunState.kt            # Onboarding state enum + pure deriveFirstRunState()
│   ├── FirstRunOnboardingCard.kt   # Material 3 first-run guidance card (NEEDS_SOURCE/RELATION/SYNC)
│   ├── RemovalOwnership.kt         # RemovalOwnership / RemovalScope：删除范围与归属（sync 根保护判定）
│   ├── ItemContextMenu.kt          # 文件 / 文件夹长按菜单（FileContextMenuDialog / FolderContextMenuDialog +
│   │                               #   dispatch*Action）；删除范围与归属直接取本包 RemovalOwnership，不回流 ui
│   ├── FolderGridItem.kt / VideoGridItem.kt / Thumbnail.kt  # 网格项与缩略图 Composable（唯一调用方在本包，直接取
│   │                               #   provider.MediaUris）；folderNameLabel / resolveVideoGridAspectRatio 与网格宽高比常量同文件
│   ├── SearchScreen.kt / SearchViewModel.kt  # 搜索页；@DefaultDispatcher 限定符随消费者留在本文件，绑定在 di/SearchDispatcherModule
│   ├── UndoDeleteUseCase.kt        # Cross-page undo (trash toggle restore + deferred hard delete)；
│   │                               #   实现 playback.actions.PlaybackUndo，是进程内唯一的撤销 owner
│   └── FileOperationsUseCase.kt    # Delete/trash media + thumbs, direct-share intents;
│                                   #   toggleTrashedChecked (suspend, CancellationException-safe)
│
├── crypto/                      # 外部卷 CTR_V2 加密原语（纯 Kotlin/JCE，不依赖 UI/存储）
│   ├── CryptoScheme.kt             # v2 方案：AES/CTR/NoPadding，8B IV ‖ 8B block counter；HKDF 域隔离派生内容密钥
│   ├── MediaCryptoMaster.kt        # KEK 抽象 + MediaKeyUnavailableException（绝不静默换钥/删文件/清库）
│   ├── ChunkedEncryptSink.kt       # CTR 有界缓冲加密输出流（256KiB 缓冲，天然 backpressure）
│   ├── RangeDecryptor.kt           # CTR 随机读解密（对齐 offset/16，不整文件解密）
│   └── DecryptingFdCallback.kt     # Provider proxy FD 回调：异常 → 安全 ErrnoException（不带 cause/message/path）
│
├── data/                        # Data layer
│   ├── local/AppDatabase.kt        # Room v6（9 实体 + ready_media 视图，破坏性迁移）
│   ├── local/dao/                  # PendingSyncActionDao / PlaybackRecordDao / ScanStagingDao / StorageDatasetDao /
│   │                               #   SyncLogDao / SyncRelationDao / SyncSourceDao / VideoItemDao（8 个）
│   ├── local/entity/               # PendingSyncActionEntity / PlaybackRecordEntity / StorageDatasetEntity / SyncLogEntity /
│   │                               #   SyncRelationEntity / SyncSourceEntity / VideoItemEntity 各一文件；
│   │                               #   ScanEntity.kt 含 ScanEntity + ScanEntryEntity（共 9 个 @Entity）+ ReadyMediaView（视图）
│   ├── local/ScanStagingStore.kt   # 扫描暂存：openScan / 每批事务写 scan_entry / markComplete|markFailed
│   ├── local/StorageResetTransaction.kt  # clearMediaForStorageReset()：单事务清空三张业务表（reset 用）
│   ├── model/                      # BrowseItem / FolderStats / OrientationPreference / RemoteFile / SyncAction /
│   │                               #   SyncOutcome / SyncProgress / SyncProtocol / SyncRelation / SyncRelationWithSource /
│   │                               #   SyncSource（每类型一个 <Name>.kt）
│   └── repository/                 # PlaybackRepository / SyncLogRepository / SyncRelationRepository /
│                                   #   SyncSourceRepository / UserPreferencesRepository / VideoRepository
│                                   #   / HostFingerprintStore.kt（TOFU 指纹信任库窄读端口，实现在 sync.sftp）
│
├── debug/DebugLogger.kt         # 内存环形日志（max 1000，不落盘）；DebugLogScreen 读 snapshot
│
├── di/                          # Hilt DI modules（@Module 只应出现在这里）
│   ├── DatabaseModule.kt           # Room, DAOs, EncryptedSharedPreferences (credentials), MasterKey
│   ├── DispatchersModule.kt        # 提供 @IoDispatcher（qualifier 本体在 domain/coroutines/）→ Dispatchers.IO (testable)
│   ├── SearchDispatcherModule.kt   # 提供 @DefaultDispatcher（qualifier 本体在 browser/SearchViewModel.kt）→ Dispatchers.Default
│   ├── StorageModule.kt            # MediaCryptoMaster / MediaMasterPrefs / DatasetIdSource 装配
│   ├── MediaBindingsModule.kt      # @Binds：图像尺寸探测、EXIF 拍摄时间 / 方向读取、采样解码端口的实现绑定
│   ├── PlaybackUndoModule.kt       # @Binds @Singleton：PlaybackUndo ← browser 的 UndoDeleteUseCase（查看方只依赖契约）
│   ├── SyncLogLegacyErrorScrubCallback.kt  # 打开数据库时把 v13.6.0 落库的带主机名 sync_log 文案改写为通用文案（ADR-010 升级修复）
│   └── SyncModule.kt               # DualVolumeSyncStoragePort 为 @Singleton（外部 SD v2）；SyncStoragePort / VolumeRestorePort
│                                  #   是它的两条无作用域视图（共用同一存储实例）；HostFingerprintStore（惰性委托）、
│                                  #   SyncConfigurationGate（= SyncConfigurationWrites）为各自独立的绑定；
│                                  #   RemoteFileClientFactory（@Singleton：协议分支 + smb / sftp 适配器的构造只在此处）
│                                  #   SyncContentIntentFactory（@Singleton：同步通知内容 PendingIntent 的唯一生产实现——目标 Activity 与
│                                  #   navigateTo / notification_relation_id extras 只在此处命名，sync 包不引用 Activity）
│                                  #   限定符一律随消费者留在 feature / domain 包，di 引用限定符（组合根方向）
│
├── domain/                      # 纯 Kotlin 叶子层（不依赖任何对内组件）
│   ├── model/MediaKind.kt          # VIDEO/IMAGE/OTHER/UNKNOWN 媒体类型判定的单一真源
│   ├── io/SeekableReadHandle.kt    # 随机读句柄契约：storage.volume 实现，crypto / provider / MediaFileStore 消费
│   ├── sync/SyncConfigurationGate.kt  # 配置写门契约（mutex / revision / write{}），实现在 sync 的 SyncConfigurationWrites
│   ├── sync/SyncException.kt       # SyncErrorCode / SyncOperation / SyncException（结构化错误，message=null）
│   ├── sync/SyncRunOutcome.kt      # 同步运行终态 SUCCESS/PARTIAL_FAILED/FAILED/CANCELLED
│   ├── sync/SafeErrorDetail.kt     # safeErrorDetail(Throwable)：日志诊断用安全详情（SyncErrorCode 名 / 异常类简单名；
│   │                               #   绝不含 message / path / cause 链），browser / player / imageviewer / settings 共用
│   └── coroutines/IoDispatcher.kt  # @IoDispatcher qualifier（javax.inject.Qualifier，Hilt 注入用；DispatchersModule 提供）
│
├── imageviewer/                 # Image viewer（三槽位窗口 + 单一输入所有者；只依赖 playback / ui）
│   ├── ImageViewerScreen.kt / ImageViewerViewModel.kt   # 回收/撤销只依赖 playback.actions.PlaybackUndo（不引用 browser）；
│   │                                #   VM 只发布低频 uiState 与 ViewerWindow；MediaQueueSnapshot / MediaRequestGate /
│   │                                #   MediaActionGuard / ErrorEventPublisher / TransientFeedback 组合复用
│   ├── ZoomableImage.kt            # 组合根：viewport/geometry、ViewerPageCoordinator、ViewerMotionController、
│   │                                #   语义与指针输入接线，ViewerAction 分发
│   ├── ViewerPageWindow.kt         # ImageSlotKey / ViewerWindow / ImageSlot / ViewerDecodeKey / PageDirection /
│   │                                #   PageAvailability / ViewerTransform / ImageRequestKind / MetadataState / DecodeState
│   ├── ViewerImageSlots.kt         # 至多三槽渲染（computeSlotOffsets 1:1 跟手/边界阻尼、邻页缩略图占位、最多一个邻页 Full 预取）
│   ├── ViewerPageCoordinator.kt    # PageTransition token + queueRevision/source/target 原子校验
│   ├── ViewerPagePhysics.kt        # 翻页阈值（起始设计值）、distributeHorizontal、resolvePageRelease、阻尼
│   ├── ViewerMotionController.kt   # 逐帧 transform Compose state + MotionTokenGuard 动画所有权（glide/zoom/turn/回中）
│   ├── ViewerGestureReducer.kt     # 图片业务 FSM（Horizontal / VerticalPan / PullDismiss / Pinching / Suppressed）
│   ├── GestureGeometry.kt / ImageViewerGestureTypes.kt / ImageViewerGesturePipeline.kt  # 适配 ContentScale.Fit 几何、
│   │                                #   pinch/anchoredZoom/doubleTapTarget、缩放 1×–5×（双击 2.5×、无障碍 2×）
│   ├── ViewerPointerInput.kt       # Compose PointerInputModifierNode 单一输入所有者 → ui.gesture.GestureKernel
│   ├── ViewerImageRequest.kt       # buildViewerImageRequest（内存缓存 + 禁磁盘缓存 + 内容身份缓存键）
│   ├── ViewerSemantics.kt          # 当前页唯一无障碍节点 + 缩放/上一张/下一张自定义动作
│   └── ViewerShareGuard.kt         # 分享 token + slot 身份守卫；切页/重载/退出/手动取消失效
│
├── navigation/
│   ├── AppNavHost.kt               # NavHost (cold queue restore before media ViewModels)；主机指纹路由的 ViewModel
│   │                               #   是 sync/HostFingerprintViewModel.kt，指纹展示用 ui/util/FingerprintFormat.kt
│   ├── Route.kt                   # 队列契约本体已下沉到 playback/queue/；NavigationHelper（无引用）已删除
│   ├── QueueNavigationCoordinator.kt  # 导航↔队列快照协调层：prepare 快照 → 回填内存队列 → onReady 导航并写 token
│   │                                  #   （单消费者串行队列，作为一个事务）
│   └── QueueSnapshotStore.kt       # SavedStateHandle 只存小令牌 QSNAP2|type|snapshotId|currentId|mode；
│                                   #   完整 id 列表落私有快照文件（tmp + rename）
│
├── playback/                    # 查看方（player / imageviewer）共享契约的顶层组件；只依赖 domain
│   ├── actions/PlaybackUndo.kt      # PlaybackUndo（回收切换 + 撤销契约，实现是 browser 的 UndoDeleteUseCase）
│   │                                #   与 UndoResult（Success / Failed(SyncException) / NothingToUndo）
│   ├── actions/MediaActionGuard.kt  # 按媒体防重入（tryBegin/finish）+ RefreshTicket（mediaId / operation / loadGeneration）
│   ├── queue/AnchoredIdQueue.kt     # 队列契约：锚定一次性交接 AnchoredIdQueue + 单例 VideoQueue / ImageQueue
│   │                                #   + SavedStateHandle 键 SAVED_VIDEO_IDS_KEY / SAVED_IMAGE_IDS_KEY；
│   │                                #   快照 / token / 恢复顺序等协调仍留在 navigation
│   ├── queue/MediaQueueSnapshot.kt  # 不可变队列快照（revision + 首次出现索引）、QueueDirection / QueueNeighbors / 相邻查询
│   ├── queue/SavedQueueIds.kt       # parseSavedQueueIds：逗号分隔 id 解析（去空白/非数字、保序保留重复）
│   └── session/MediaRequestGate.kt  # MediaRequestKey(mediaId, generation) 单调请求代次 + isCurrent / invalidate
│
├── player/                      # Video player (MVI)
│   ├── PlayerScreen.kt             # 组合根：会话状态与无 key 的 remember（ExoPlayer / GesturePlayerView / seek-commit / player / gesture listener）
│   │                                #   的唯一声明处；手动切换 switchToVideo、退出（doExit 不存进度）、BackHandler，并按固定顺序无条件调用下列
│   │                                #   拆出的子 Composable；SeekCommitListener / SeekCommitRouter 仍在本文件
│   ├── PlayerSessionState.kt       # 会话状态句柄：currentMediaId / pendingAutoplay / isExiting 的同一批 MutableState + engineSession
│   │                                #   （普通 class，非 Composable），拆出的 effect 经它读写 PlayerScreen 声明的状态，不另存副本
│   ├── PlayerGestureBinding.kt     # createGestureListener（手势 listener 工厂，身份由组合根 remember）+ GestureBindingEffect
│   │                                #   （绑定/解绑回调，dispose 时 cancelActiveGesture + cancelSeek；冻结时长取自 view.frozenSeekDurationMs）
│   ├── PlayerGestureReducer.kt     # 显式视频手势 FSM：Idle / Pending / EdgePending / EdgeBackCommitted / Seeking /
│   │                                #   Brightness / Volume / Boosting / SuppressedUntilUp；取消只清理不提交
│   ├── PlayerGestureTypes.kt       # 相位/上下文/动作/双击分区（playerDoubleTap 分区与归一化坐标）
│   ├── PlayerEngineSession.kt      # EngineBinding(mediaId, epoch) prepare 代次绑定与 tryAcceptEof 一次性结束守卫
│   ├── PlayerLifecycleEffects.kt   # createPlayerListener + PlayerEngineEffect（注册 SeekCommitRouter / player listener）/
│   │                                #   PlayerProgressPollEffect（200 ms 轮询，30 s checkpoint，AND-063）/ PlayerStopObserver（ON_STOP 暂停+存进度，AND-001）/
│   │                                #   PlayerWindowEffect（沉浸式、亮度/系统栏恢复、save→detach→release）/ PlayerOrientationEffect（requestedOrientation）
│   ├── PlayerMediaSwitch.kt        # PlayerMediaLoadEffects：按 id 请求加载；实体到达后 reset seek-commit → 记录 currentMediaId
│   │                                #   → 取恢复位置 → prepare（前台判定在 effect 运行时读取）
│   ├── PlayerFeedbackEffects.kt    # PlayerParameterEffects（音量/速度）/ PlayerSettingsPopupGuard / PlayerUndoSnackbarEffect /
│   │                                #   PlayerErrorSnackbarEffect
│   ├── PlayerChromePlacement.kt    # 播放器顶部/底部反馈动态布局与短高降级纯几何计算
│   ├── PlayerLayout.kt             # PlayerTopChrome / PlayerBottomChrome / PlayerSettingsModalHost / PlayerFeedbackLayer /
│   │                                #   PlayerErrorOverlay：无状态布局壳，内容仍是 AuroraPlayerUi 的控件
│   ├── PlayerViewModel.kt          # MVI: PlayerUiState + currentPosition / seekPresentation / progressScrubState /
│   │                                #   gestureSeekState / overlayState；唯一 publishSeek 投影；MediaRequestGate /
│   │                                #   MediaQueueSnapshot / MediaActionGuard / ErrorEventPublisher / TransientFeedback；
│   │                                #   progress 保存 drain（单条 ≤ saveTimeoutMs 5s，onCleared 后有界收尾）；
│   │                                #   回收/撤销只依赖 playback.actions.PlaybackUndo（不引用 browser）
│   ├── PlayerIdleControls.kt       # 观察触摸与菜单状态，按系统无障碍超时调度播放控件隐藏
│   ├── AuroraPlayerUi.kt           # 播放器专用 token 与控件（聚焦极光视觉，不跟随动态主题色）
│   └── GesturePlayerView.kt        # 手势 FrameLayout：MotionEvent 适配到 ui.gesture.GestureKernel → PlayerGestureReducer；
│                                    #   滑动 seek/音量/亮度、长按 2x、双击四区、边缘返回（仅 MOVE 达标）
│
├── provider/                    # ContentProvider — see storage-security.md
│   ├── MediaContentProvider.kt     # Non-leaking exception boundary; PLAIN 直通 / CTR_V2 proxy FD 解密
│   └── MediaUris.kt
│
├── security/                    # App lock & biometric — see storage-security.md
│   ├── AppLockManager.kt / BiometricAuthManager.kt / LockScreenOverlay.kt
│
├── settings/                    # Settings screens（每个页面 Screen + ViewModel 成对）
│   ├── SettingsScreen.kt / SettingsViewModel.kt / AboutScreen.kt / DebugLogScreen.kt
│   ├── SyncSourceListScreen.kt / SyncSourceListViewModel.kt      # 源列表（订阅失败 retry）
│   ├── SyncSourceEditScreen.kt / SyncSourceEditViewModel.kt      # 源编辑 + 连接测试（F09 类型化结果：VM 只带
│   │                                                            #   类型 + SyncErrorCode，文案在 Screen 用资源映射）；已信任主机
│   │                                                            #   指纹卡由本页私有 Composable 自绘，容器是 ui/components/DetailCard
│   ├── SyncRelationListScreen.kt / SyncRelationListViewModel.kt  # 关系列表（订阅失败 retry）
│   ├── SyncRelationEditScreen.kt / SyncRelationEditViewModel.kt  # 关系编辑：SMB 关系保存须包含共享名，去前导 `/`，允许共享根（domain/sync/SmbPath.kt）；
│   │                                                            #   SFTP 保留前导 `/`，允许服务器根；两协议均拒绝单独的 `.`。支持远端路径测试。
│   ├── MetadataRebuildScreen.kt / MetadataRebuildViewModel.kt    # 元数据重建：discover / startRebuild / cancelRebuild
│   ├── GainAnalysisScreen.kt / GainAnalysisViewModel.kt          # 增益分析：discover / startAnalysis / retryFailed / cancel
│   ├── StorageManagementScreen.kt / StorageManagementViewModel.kt  # 默认卷、外卡登记/注销、reset fail-closed
│                                  # 其中 8 个页面（DebugLogScreen、StorageManagementScreen 除外）的顶栏统一用 ui/components/
│                                  #   NavigatingBackTopBar：返回键一次性守卫（导航转场期间连点只触发一次 onBack）；页面自己的
│                                  #   收尾（如分析中先 cancelAnalysis）与 onBack() 一起写在各页传入的 onBack lambda 里，共享组件不含页面逻辑
│
├── storage/                     # 双卷存储 — see storage-security.md
│   ├── MediaFileStore.kt            # 存储 facade：下载 sink / 文件解析 / 缩略图 / 删除 / 空间 / 孤儿清扫
│   ├── StorageContracts.kt          # 冻结契约（StorageFormat PLAIN|CTR_V2 等；接口变更须双方签字）
│   ├── StoragePaths.kt / MediaPaths.kt   # 根路径；桶路径 "<id/1000>/<id>" 与外卷 "<id>.<generation>.enc"
│   ├── MediaFinalProbe.kt           # 本地 final 完整性四态探测（只读：只判定，绝不写 DB/文件）
│   ├── VolumeReadiness.kt           # 卷就绪门：首次恢复尝试结束后开放（各卷仍须复核可达性）
│   ├── VolumeRestorePort.kt         # provider 窄卷恢复契约（isVolumeAvailable / restoreVolumesAtStartup），实现在 sync 的双卷端口
│   ├── MediaVolumeRegistry.kt       # 卷注册表（uuid → FileVolume 登记与解析，每次 resolve 重解析 root）+ VolumeResolver 契约
│                                   #   + ExternalCandidate / VolumeMeta；自 storage/volume/ 上移，storage ↔ storage.volume 不再成环
│   └── volume/                      # MediaVolume.kt / FileVolume.kt（路径安全：拒绝 `..`、越界 symlink）；叶子包，只依赖 domain.io
│
├── sync/                        # Sync engine — see sync.md
│   ├── SyncEngine.kt              # Orchestrator (dryRun/dryRunReview/executeSync/consumeAndExecute)，持有 storageOperationMutex；阶段 3 起统一编排 DELETE_BOTH + DOWNLOAD/DELETE_LOCAL
│   ├── SyncRemoteScanner.kt        # 远端扫描域：dryRunLocked / dryRunDeleteLocked（不持锁，E8 守卫在此）
│   ├── CleanupBoundary.kt          # 收尾边界（不变量 14）：handling / finish / withCleanup，断开失败不遮蔽在飞异常
│   ├── SyncDownloadPipeline.kt    # Download lanes + DELETE_LOCAL tail (two-phase commit)
│   ├── SyncDeleteExecutor.kt      # DELETE_BOTH + store delete primitives
│   ├── SyncProgressPublisher.kt   # Progress StateFlow + throttle + active downloads map
│   ├── SyncSpaceChecker.kt        # 分卷明文字节预检（饱和求和）；区分空间不足与卷不可用
│   ├── SyncPendingTaskManager.kt  # pending_sync_action 表的读写与终态标记（自 SyncEngine 抽出）
│   ├── SyncService.kt             # Foreground service (dataSync type)
│   ├── SyncServiceDrainCoordinator.kt  # 服务尾部 pending race 的 drain 协调（BUG-018）
│   ├── SyncStoragePort.kt         # 端口契约：SyncStoragePort 接口 + 值类型（SyncStorageRef / SyncVolumeTarget / SyncWriteAttempt /
│   │                               #   SyncSpaceOutcome / SyncVolumeInfo / SyncExternalCandidate）+ VOLUME_ID_INTERNAL + toSyncErrorCode()
│   ├── StorageExceptionTranslatingSink.kt  # sink 边界：write/flush/close 抛出的 StorageAccessFailure → SyncException（结构化码）直通
│   ├── DualVolumeSyncStoragePort.kt  # 端口实现：v2 双卷，兼实现 storage.VolumeRestorePort（arch_check 组件 sync_port_impl）；
│   │                               #   生产代码唯一的 SyncStoragePort 实现，消费者参数一律必填（无默认实现）
│   ├── ScanStorageProbe.kt         # dryRun 探针：getStorageByIds 每批 900，与 classifyRemovalRef 同源
│   ├── StaleGenerationSweeper.kt   # 世代清扫（每轮同步末尾、storageOperationMutex 内）
│   ├── ConfirmedMirrorPlan.kt      # RunKey / SyncConfigurationWrites（实现 domain.sync.SyncConfigurationGate：配置写入门，先于拿 repository 锁）
│   ├── RemovalContract.kt          # RemovalSnapshot / RemovalIntent / DeleteOutcome 删除契约
│   ├── RemoteScanIncompleteException.kt / ErrorMessageMapper.kt / SyncSafeLog.kt
│   │                               #   ErrorMessageMapper：classifyRemoteError + syncErrorResources 真相表（错误码 × 场景 → 字符串资源）
│   ├── RemoteFileClient.kt / RemoteFileClientFactory.kt / smb/SmbFileClient.kt / sftp/SftpFileClient.kt
│   ├── smb/SmbRecursiveListing.kt        # SMB 递归枚举（listSmbTree：E8 不可恢复失败 + R1 取消检查点 + ADR-052 双枚举完整性）
│   │                               #   RemoteFileClientFactory = fun interface 契约（每次 create 返回新客户端，连接归调用方）；
│   │                               #   协议分支与 smb / sftp 客户端构造在 di/SyncModule.kt，sync 包不 import sync.smb / sync.sftp
│   ├── sftp/SyncPlayerHostKeyVerifier.kt   # TOFU（fail-closed，known_hosts 写入 tmp + fsync + rename）；实现 data.repository.HostFingerprintStore
│   ├── VideoMetadataExtractor.kt / ImageMetadataExtractor.kt / NetworkUtils.kt
│   ├── SyncNotificationHelper.kt  # 同步通知的构建/更新（文案、通知 id、渠道）；内容 PendingIntent 由调用方传入（SyncService 经 di 绑定
│   │                               #   的 SyncContentIntentFactory 取得），本文件不认识 Activity
│   ├── SyncContentIntentFactory.kt  # 同步通知内容 PendingIntent 的契约（fun interface）+ ACTION_NAVIGATE_SYNC / EXTRA_SYNC_RELATION_ID
│   │                               #   常量；目标 Activity 与导航 extras 的唯一生产实现在 di/SyncModule.kt
│   ├── HostFingerprintViewModel.kt  # 主机指纹页 ViewModel：按 sourceId / relationId 订阅 observeHostFingerprint（WhileSubscribed 5s，
│   │                               #   异常吞为 null、CancellationException 先传播）；宿主路由在 navigation/AppNavHost.kt
│   └── SyncPreviewScreen.kt / SyncPreviewViewModel.kt   # 同步预览页；progress 以 StateFlow 传入 RunningContent 并在其内部订阅，
│                                   #   顶层 Composable 不订阅 progress（进度 tick 只重组运行态子树）；确认后统一经 RunKey
│                                   #   提交 SyncService 执行，通过 SyncEngine.activeRunKey / runReceipts 跟踪终态；
│                                   #   已信任主机指纹卡由本文件私有 Composable 自绘，容器是 ui/components/DetailCard
│
└── ui/                          # Shared UI components & theme（components 只放无业务类型的通用组件）
    ├── components/{DetailCard,FolderIcon,FileStatusIcon,MediaFeedbackPill,
    │              ProgressRing,StarRatingInput,DirectoryTreeDialog,VerticalScrollbar,
    │              ErrorDisplays,TrashUndoSnackbar}.kt   # VerticalScrollbar: list/grid/staggered variants；DetailCard：
    │                              #   surfaceContainer 卡片容器 + content slot（替代原 HostFingerprintCard，文案由调用页拼装）；
    │                              #   MediaFeedbackPill：跨视频/图片查看器的低侵入轻提示组件与 MediaFeedbackTokens（ADR-058）
    ├── components/{NavigatingBackState,NavigatingBackTopBar}.kt  # 「正在返回」一次性守卫 + 带守卫的 TopAppBar（settings 页共用，
    │                              #   只做去重不含页面逻辑；长按菜单 ItemContextMenu 与网格项 FolderGridItem /
    │                              #   VideoGridItem / Thumbnail 属于 browser 包）
    ├── state/{RetryableSubscription,ErrorEvent,ErrorEventPublisher,TransientFeedback}.kt
    │                              # 跨功能共享的表现状态：SubscriptionState / RetryableSubscription（lazy 启动、失败可重试、
    │                              #   取消透传）、ErrorEvent(message, seq) 与 ErrorEventPublisher（一次性事件 + seq 守卫清除 +
    │                              #   legacyFlow 兼容）、TransientFeedback（默认 750ms、单调 token、clearIfCurrent）
    ├── gesture/{GestureKernel,AxisResolver,TapArbiter,GestureVelocity,GestureEdges,
    │            GestureInput,GesturePolicy}.kt
    │                              # 纯 Kotlin 物理输入识别内核（无 Android/Compose 依赖、无业务状态）：
    │                              #   GestureKernel 状态机（Idle/Tracking/Dragging/Holding/Multi/Reanchored）、
    │                              #   AxisResolver（1.25× 轴锁定 + touchSlop 观测）、TapArbiter（单击/双击在第二次
    │                              #   合法 UP、长按超时）、GestureVelocity.filterVelocity、classifyEdge、
    │                              #   GestureInput/GestureSignal/CancelReason/GesturePolicy 协议
    ├── theme/{Theme.kt,Color.kt}     # Material 3, dynamic color, extended colors
    └── util/{FormatUtils.kt,VideoUtils.kt,FingerprintFormat.kt,MediaShareBuilder.kt,MediaShare.kt,SharePreparation.kt}
                                       # Android Intent 分享契约由 browser 实现、di 绑定；VideoUtils 的扩展名集合委托 domain MediaKind；
                                       #   FingerprintFormat：SHA-256 指纹按 4 字符分组、统一 SHA256: 前缀，仅用于展示（sync / settings 页自绘的指纹卡用）；
                                       #   SharePreparation（busy 状态 + 可取消准备 Job）与 launchMediaShare 守卫分享生命周期

app/schemas/cn.vectory.syncplayer.data.local.AppDatabase/<N>.json  # 当前版本 schema JSON
app/src/main/res/values/strings.xml                                # All user-facing Chinese text
app/src/test/java/cn/vectory/syncplayer/                           # 单测（JUnit4 + MockK + Coroutines Test）
app/src/androidTest/java/cn/vectory/syncplayer/{data,player}/      # 真实 in-memory Room DAO 测试
```

关系编辑的 SMB 路径规则见[同步规格的适配器半建连段](sync.md#适配器的半建连)。

> **组件归属（`playback`）**：查看方契约归 `playback`——撤销契约与动作守卫（`PlaybackUndo` / `UndoResult` / `MediaActionGuard`，`playback.actions`）、队列 / 快照契约（`playback.queue`：`AnchoredIdQueue` 及其单例子类 `VideoQueue` / `ImageQueue`、SavedStateHandle 键 `SAVED_VIDEO_IDS_KEY` / `SAVED_IMAGE_IDS_KEY`、`MediaQueueSnapshot` / `QueueDirection` / `QueueNeighbors`、`SavedQueueIds.parseSavedQueueIds`）与加载请求代次（`playback.session.MediaRequestGate` / `MediaRequestKey`）都在这里。
> 该组件只依赖 `domain`；实现留在各自的 owner（撤销仍是 `browser` 的 `UndoDeleteUseCase`，经 `di/PlaybackUndoModule` 绑定为进程内唯一实例），
> 所以 `player` / `imageviewer` 不再引用 `browser`。`ui.gesture` 在共享层 `ui` 内，是两端共用的纯 Kotlin 物理输入内核；
> `TransientFeedback` / `ErrorEventPublisher` 在 `ui.state`，两端共用同一份表现状态语义（ADR-057）。
> **队列契约在 `playback.queue`，不在 `navigation`**：`navigation` 必须位于查看方之上（`navigation → player` / `navigation → imageviewer`），
> 契约留在 `navigation` 会形成 `navigation ↔ player` / `navigation ↔ imageviewer` 包循环，下沉后查看方不再引用 `navigation`。
> 契约是锚定一次性交接：`setIds(anchorId, ids)` 连同锚点（导航目标自身的 itemId）登记列表，`consumeIds(anchorId)` 只交给锚点匹配的查看方且只消费一次，
> 锚点不符不消费、CAS 保证较新一次 `setIds` 不被旧消费者吃掉；`getIds()` 非消费读取、无登记时为空。
> 队列的**协调**（快照、token、`restoreVideoQueue` / `restoreImageQueue` 恢复顺序）仍留在 `navigation` 的 `QueueNavigationCoordinator`。
> **`PlayerScreen` 的拆分边界（`player`，保留 ADR-019 接线）**：`PlayerScreen` 是组合根——会话状态（`currentMediaId` / `pendingAutoplay` /
> `isExiting` / `engineSession`）、ExoPlayer 与 `GesturePlayerView` 的无 key `remember`、各 listener（seek-commit / player / gesture）的
> `remember` 只在它里面声明，`rememberSaveable` 的 `pendingAutoplay` 调用点不移动；
> 拆出的子 Composable 经 `PlayerSessionState` 拿到**同一批** `MutableState`，不得各存副本。布局壳在 `PlayerLayout.kt`，反馈类 effect 在
> `PlayerFeedbackEffects.kt`，媒体加载在 `PlayerMediaSwitch.kt`，手势 listener 及其绑定在 `PlayerGestureBinding.kt`，窗口/生命周期 effect 在
> `PlayerLifecycleEffects.kt`；显式手势 FSM 在 `PlayerGestureReducer.kt` / `PlayerGestureTypes.kt`，引擎会话身份在 `PlayerEngineSession.kt`（普通类，不是
> effect）。listener 的 `deps` / `actions` / `callbacks` 只许放稳定引用（ExoPlayer、VM、GesturePlayerView、`PlayerSessionState`、
> `MutableState` 委托、`rememberUpdatedState` 值、`togglePlay` / `switchToVideo` / `doExit` 闭包）——它们在首次组合时创建，放快照值会读到旧值；
> `currentMediaId` / `pendingAutoplay` 一律在**使用时**读取（`() -> Long?` 访问器或 session 句柄），不传 `Long?` 值。
> 当前为**四个** `DisposableEffect`，调用顺序固定为 window → `(exoPlayer)` → `(lifecycle)` → `(gestureView, gestureListener)`；
> `exoPlayer.release()` 只发生在 window effect 的 dispose，且在 `getPlayerView().player = null` 与最终 `saveProgress` **之后**。
> 手势 listener 的 JVM 覆盖在 `PlayerGestureListenerTest`，player listener 的在 `PlayerEngineListenerTest`，reducer 的在 `PlayerGestureReducerTest`，
> 会话绑定的在 `PlayerEngineSessionTest`（均断言调用与状态、不断言文案）。
> 子 Composable 在原子树位置**无条件**调用、保持相对顺序（弹层守卫 → `BackHandler { doExit() }` → 撤销 Snackbar → 错误 Snackbar），
> effect 的 key 集合随代码原样迁移（加载按 `videoItem` 整个实体、弹层守卫按 `videoItem?.id`）；错误遮罩永远是根 `Box` 的最后一个孩子。
> 退出路径不变：`doExit` 不写进度——返回时进度由组合销毁的 `onDispose` 保存，两处都写会重复。
> 接线由 `PlayerScreenWiringTest` 钉住（Robolectric，经 `internal` 重载的 `createPlayer` 工厂注入 fake ExoPlayer）：它断言调用与状态、不断言结构，
> 重排 `PlayerScreen` 时该测试必须原样保持全绿。
>
> **图片查看器的边界（`imageviewer`，ADR-056）**：`ImageViewerViewModel` 只持有低频状态（`uiState`、三槽位 `window`）与契约工具；
> 逐帧变换与动画所有权在 `ViewerMotionController`，翻页原子提交在 `ViewerPageCoordinator`（校验 token / queueRevision / source / target /
> 队列相邻性），指针输入只有一个所有者 `ViewerPointerInput`（Compose `PointerInputModifierNode`）→ `ui.gesture.GestureKernel` →
> `ViewerGestureReducer`。`ViewerImageRequest` 只开内存缓存、禁磁盘缓存；`ViewerShareGuard` 以 token + `ImageSlotKey` 守卫分享启动。
> 业务状态机与 `player.PlayerGestureReducer` 相互独立，两端都只依赖共享内核与共享契约，不互引包（依赖矩阵与 `arch_check.py` 不变）。

## OrientationPreference vs OrientationMode

两个独立概念，不要混淆：

- **`data.model.OrientationPreference`**（FOLLOW_VIDEO / FOLLOW_SYSTEM）：**持久化**的播放器方向偏好，存于 DataStore（typed enum 读写，存储值仍为 enum.name）。进程重启保持。
- **`player.OrientationMode`**（FULLSCREEN / ROTATION）：播放器 overlay 的**瞬时**切换状态指示，仅用于 UI 显示当前方向模式。不持久化。
