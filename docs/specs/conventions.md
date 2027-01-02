# Conventions: Testing, i18n, Database, Performance, Versioning

> 本文档是 Sync Player 工程约定的权威来源。`AGENTS.md` 仅引用本文。

## Testing

- 单测位于 `app/src/test`（forked JVM 的 `java.io.tmpdir` 隔离至 `app/build/test-tmp/<taskName>`）；androidTest（真实 in-memory Room）位于 `app/src/androidTest`。
- 本地验收统一执行 `./scripts/check.sh`（等价于 `--lint` / `--full`）：依次跑 `compileDebugKotlin` → `python3 scripts/arch_check.py` → `:app:detektDebug` + `:app:detektDebugUnitTest` → `testDebugUnitTest` → `lintDebug`。
- Lint：全局开关只在 `app/build.gradle.kts` 的 `lint { }`（`abortOnError = true`、`warningsAsErrors = false`）。局部豁免只写在 `app/lint.xml`，必须按文件路径或依赖 jar 名缩小范围并写明理由；禁止按 issue 全局关闭（现有唯一一条：`TrustAllX509TrustManager` 仅对 `bcpkix-jdk18on` 这个 jar，app 源码里的同类问题照常报出）。
- 框架：JUnit 4 + MockK + Coroutines Test + Turbine。
- **断言枚举、集合大小、MockK 调用次数——绝不断言用户可见文案**（strings 进 `strings.xml`，文案断言在 i18n 变更时脆裂）。
- 高覆盖目标：`SyncEngine`、`MediaFileStore`、`ErrorMessageMapper`、`BrowseItemBuilder`、`UndoDeleteUseCase`、`FileOperationsUseCase`。
- suspend mock 用 `coEvery`/`coVerify`（非 `every`）。
- 取消语义测试：`CancellationException` 必须原样传播，不得被 `catch(Exception)` 吞掉转成失败结果。
- 重试用例的真实退避（`delay(1000*attempts)` on `Dispatchers.IO`）无法被虚拟时间控制，是已知可接受成本。

## i18n / Strings

- **所有**用户可见中文文本在 `app/src/main/res/values/strings.xml`（单一来源）。
- 解析方式：`stringResource`（Composable）、`context.getString`（Notification）、`syncErrorMessage(e, context)`（ViewModel）。
- **内部异常/日志诊断文本不是本地化目标**：sync/data-layer 异常携带 typed `SyncErrorCode`（非显示文本）；`Log.w/d/i` 中文诊断保持硬编码（开发者面向，debuggability > i18n）。
- Repository 层不依赖 Android Context 生成默认文案；返回 null/typed missing state，由 UI mapper 层用 `stringResource` 处理。

## Database

播放进度保存通过 DAO 事务仅更新进度及完成状态；缺失记录时创建，避免覆盖并发更新的回收状态。图片查看器共用此入口。

- Room，schema **v6**，`exportSchema=true`（schema 导出到 `app/schemas/`）。KSP arg `room.schemaLocation=$projectDir/schemas`。
- **破坏性迁移**：`fallbackToDestructiveMigration(dropAllTables=true)` —— v1 clean-start app；破坏性 schema 变更重建 DB（个人使用，用户重装/重同步）。不要无深思熟虑就加非破坏性迁移。
- **优化**：用 `parentPath` 索引列做高速文件夹浏览，而非 `LIKE` 子串。
- **打开回调**：`di/DatabaseModule.kt` 挂两个 `RoomDatabase.Callback`，`onOpen` 每次打开都会执行，所以都必须幂等——`DatasetSeedCallback`（`storage_dataset` 单行补种，`INSERT OR IGNORE`）与 `SyncLogLegacyErrorScrubCallback`（把 v13.6.0 及更早版本落库的三种带主机名 `sync_log.errorMessage` 改写为真值表 `.message`，日志行保留，见 ADR-010）。
- 9 实体。v6 增加 `scan` 和 `scan_entry` 用于扫描暂存，媒体用户读取由 `ready_media` 视图过滤。外键与卷归属见 [storage-security.md](storage-security.md)。

## Performance

- **Debounce**：重型 UI 合并 Flow 的连续输入采用 ≥300ms debounce。文件浏览每次订阅的首组筛选条件立即生效，后续排序、筛选变化防抖 300ms。
- **I/O Safety**：所有阻塞 I/O（Retriever、文件操作、Room 查询）**必须**在 `Dispatchers.IO`。通过 `@IoDispatcher`（qualifier 在 `domain/coroutines/IoDispatcher.kt`，由 `DispatchersModule` 提供）注入可测试。
- **Recomposition**：高频状态独立 StateFlow + 独立 Composable；低频状态 primitive 下传。
- **进度节流**：同步进度 ~500ms 节流，避免通知/UI 高频更新。
- **协程构造器不传 `Job`**：`scope.launch(job) { … }`（以 `Job` 为首参的重载）已弃用并将升级为错误，不要用 `@Suppress` 压制。要把协程挂在指定 `Job` 下，用 `CoroutineScope(scope.coroutineContext + job).launch { … }`（保留调用方调度器，仍随该 Job 取消）；见 ADR-026。

## Versioning（git 派生）

- `versionCode` = 历史基线 1303 + `git rev-list --count HEAD`（基线只增不减，定义在 `app/build.gradle.kts` 的 `versionCodeBase`；来由见 DECISIONS.md ADR-046）。
- `versionName` 由最近的可达标签（去掉前缀 `v`）和 HEAD 短 SHA 组成，例如 `13.4.0-ae7f0bb`。工作树有改动时追加 `-dirty`。无标签时只用短 SHA，标签和 SHA 均不可得时回退为 `dev`。
- 发版的 `-PreleaseVersion=<x.y.z>` 覆盖标签前缀部分，SHA 和工作树标记仍由 Git 派生。
- 见 `app/build.gradle.kts` 的 `gitVersionCode` / `gitVersionName`。
- 发版用 `./scripts/release.sh <x.y.z>`（门禁 → 本地签名构建 → dist/ 产物 → tag + push，无 CI）。
- **不要手改** versionCode/versionName。

## 设置与同步交互

- 重建前列出损坏记录数和待补全文件数，清空调试日志前也需确认。取消弹窗不执行操作，无日志时禁用清空。
- 数据源测试与保存共用 1–65535 端口校验。同步关系按协议校验远端路径，本地路径由存储层校验并在字段旁显示失败原因。输入法下一项跳到下一个文本框，完成结束输入。结果区域使用礼貌播报。
- 同步预览按页面状态淡入淡出，同一轮运行与停止共享内容位置。仅运行子树订阅高频进度，已知进度平滑更新，等待阶段使用不定进度。

## Player UX 约定

- 同步预览与增益分析的底部操作共用独立玻璃按钮，直接采样页面内容，窄屏换行，减少透明效果时使用实色。
- 设置页的开关使用整行切换及单一开关无障碍语义；设置条目不显示图标，音量均衡下方的独立「增益分析」行进入分析页。应用锁行不可用时禁用整行，启用或停用仍须经过认证。

- Media3 ExoPlayer，保留手势控制：全画面滑动 seek/音量/亮度、长按 2x、双击四区动作。
- **视频手势状态机与引擎会话**：手势信号由 `ui.gesture.GestureKernel` 归一化，业务相位由 `player.PlayerGestureReducer`（Idle / Pending / EdgePending / EdgeBackCommitted / Seeking / Brightness / Volume / Boosting / SuppressedUntilUp）决定；引擎 prepare 代次与一次性 EOF 由 `PlayerEngineSession` 以 `EngineBinding(mediaId, epoch)` 维护，退出 / 窗口释放时失效，迟到的旧代次回调被忽略。
- **定位会话单一发布与冻结时长**：`SeekPresentation` 是轨道与手势共用的定位会话，`PlayerViewModel.publishSeek` 是唯一发布口，同步投影 `progressScrubState`（轨道）/ `gestureSeekState`（手势进度）/ `uiState.isUserSeeking` 与 `seekTarget` / `currentPosition`。手势开始时冻结起点与时长（`GesturePlayerView.frozenSeekDurationMs` → `onGestureSeekStarted(anchorMs, frozenDurationMs)`），松手按 `base + offset` 提交并夹到冻结时长；`CANCEL` / 第二指 / 禁用只取消定位（`SeekCancel`）不 seek；轨道进度条的取消同样回滚且不改变播放位置。
- **边缘返回保持 MOVE 达标触发**：左右各 24dp 边缘区域起手，向内横滑 `≥ 48dp` 且横向占优（`|dx| > 1.5×|dy|`）只在 `ACTION_MOVE` 提交 `EdgeBack`；向外滑、未达阈值、第二指、布局 / 焦点 / 生命周期 / 引擎错误等统一走取消清理（`cancelActiveGesture` → `GestureKernel.reset`）且不退出；边缘竖滑转为亮度 / 音量。系统手势排除区随 `edgeBackEnabled` 更新。
- **双击在第二次合法 UP 提交**：`TapArbiter` 仅在第二次触点满足双击距离 / 时间窗并抬起时发出 `DoubleTap`；分区与 Ripple 均取**首击按下坐标**（宽/高归一化：左/右 25% 为上一个/下一个，其余上半/下半为播放切换 / 中下快捷回收；退化尺寸按 0.5 计）。第二击按下后滑动或超时按长按 / 单击处理；队尾 / 队首的手动切换按钮禁用并保留占位，而双击边界仍提示「没有上一个 / 没有下一个」，不切换也不退出（500ms 下一次切换守卫留在监听器）。
- **长按与临时提示**：长按 2× 结束（松开、第二指、取消）只发 `BoostEnd` 并只清除倍速提示（`setSpeedOverlay(null)`），不触发单击 / 双击 / 定位提交；临时覆盖层经 `TransientFeedback` 默认 750ms、单调 token，加载完成不提前清除。隐藏控件时双击暂停/播放完全静默（L0），不弹顶部或居中胶囊，仅保留画面停动与收敛后的局部 `DoubleTapRipple`（半径上限 `min(0.14×短边, 64dp)`、峰值 alpha `0.30`、`260ms`，结束即卸载 `Canvas`）。
- 视觉方向为“聚焦极光”：黑色视频画布、深色悬浮控制组与反馈胶囊、`#64B5F6 → #9575CD` 激活渐变；播放器专用 token 不跟随动态主题色。
- 顶栏左侧保留退出和文件名，右侧显示回收/恢复垃圾桶图标（未回收为白色线框，已回收为红色填充同一图标，写入中禁用防重入并同步随顶栏显隐）；两者背景不透明度 56%，最小高度 48dp（`heightIn(min = 48.dp)`，大字体自动撑高不裁切），左侧胶囊宽度随标题变化，上限为安全区扣除边距后的 80% 且避让右侧按钮不重叠，长标题中间省略。
- 底部共用半透明面板，移除设置入口，底边距导航栏为 `48dp`，卡片高度压缩至约 `104dp`（`48dp` 进度与时间行和 `64dp` 控制行叠合 `12dp` + `4dp` 底部留白，缩短时间轴与下方按钮间距）。下方为单行居中精简五键组（最大宽度 `288dp`，按钮间距 `8dp`）：上一部、快退 10s、播放/暂停（64dp 居中、无静态底色填充，与其余按键风格统一）、快进 10s、下一部；其余按钮通常 48dp，窄屏等比收缩且不改变播放/暂停居中位置，上一部/下一部在队列边界禁用并保留占位。倍速（1×、1.5×、2×）与方向按钮拆出为屏幕右侧中段纵向排布的游离圆形按钮（`48dp`，间距 `12dp`）：未激活态（`1×` 倍速、跟随系统旋转）采用低调半透明底色（`0.56`）与 `1dp` 浅白细描边，无霓虹光晕；激活态（非 `1×` 倍速、全屏锁定方向）才呈现霓虹效果（`1.5dp` `#64B5F6 → #9575CD` 渐变描边、`6dp` 蓝色外发光光晕与 `#64B5F6` 图标/文字高亮，兼容减少透明效果回退实底）。右侧按钮与顶/底播放控制条同步显隐并在窄高屏自动夹在顶栏与底栏之间不重叠；方向与倍速跨视频保持，退出重置；隐藏控件时手势定位仅显示进度条与左右时间，不显示倍速与方向，且通过保留隐藏控制行高度偏移（`56dp`）使进度条与控件栏可见时保持同一纵向位置。
- 长按临时 2× 提示与其它顶部轻提示统一使用 `MediaFeedbackPill`（半透明填充 `0.64`，减少透明效果时回退 `1.0`；`1dp` 白色 `0.14` 描边、单行省略、原地 `120ms/150ms` 微淡入微缩放），松手恢复原倍速。
- 右上角垃圾桶按钮与中下双击快捷回收/恢复统一在顶部轻提示槽位（L1）显示结果（`已移入回收站` / `已从回收站恢复`），不再使用带撤销的底部 Snackbar；以落库后的回收状态为准（仅在当前视频仍匹配且未切换时提示），同一视频写入中忽略重复请求；成功撤销（若由外部触发）后刷新对应视频的回收状态，旧读取不得覆盖较新的结果。首次手势提示关闭后记住已读状态。
- 展开的轨道高 4dp、圆点直径 8dp，拖动时分别为 6dp、14dp。轨道相对触控区左右各内收 12dp，触摸区域高度至少 48dp（`AuroraProgressTouchHeight`）。进度条按水平位置绝对定位。时间使用等宽数字与轨道同行垂直居中分列两侧：最左端显示当前时刻，最右端显示视频总时长。拖动进度条或横滑画面时，左端更新为目标时间、右端保持总时长，底栏不插入额外时间差行、高度保持不变，也不展示缩略图或启动额外的取帧任务。
- 左侧亮度、右侧音量使用纵向指示条（L2，复用 `0.64/1.0` 透明度与 `1dp` 描边，不触发高频 `liveRegion`）。`AuroraSideOverlay` 设左（亮度）、右（音量）两个固定宿主，退场内容始终留在原侧原地淡出，不随新提示切换锚点。快退、快进跳转提示、移入/恢复回收站提示、切换视频、边界、方向提示与长按倍速提示（L1）统一在顶部安全区居中显示，暴露 `LiveRegionMode.Polite` 并由 `PlayerScreenChromeLayout` 在同一布局阶段实测顶栏高度并保持**固定顶部锚点**（`safeDrawingTop + 64dp`；若当前密度与字号下曾测得更高顶栏，则按 `safeDrawingTop + cachedTopBarContentHeight + 8dp` 锁定，顶栏显示、退场或隐藏时均不上下跳动），补齐水平安全区与 `gutter`。L2 侧边与顶部 L1 并发不互斥；顶部倍速与瞬时提示槽位在单一可用区 `[topAnchorY, min(height/2, bottomClearBound)]` 内逐级降级放置（双条都在：放得下则以 `6dp` 间距上下叠放，仅放得下倍速则只放倍速，否则两者都跳过放置；单条在：放得下才放置，否则跳过），保证窄窗大字体下双方均获完整安全区宽度且永不压顶栏、底栏/Snackbar 或越过中线。视频 `SnackbarHost` 由同一布局阶段按底栏实测高度动态避让（完全隐藏态按 `max(1dp, navBar) + 8dp` 避开最小化进度线与导航栏；`navigationBars` inset 只计一次）。`AuroraChromeTransition` 仅在 `ChromeSnapshotEnv`（宽度、窗口/布局高度、`safeDrawing` 四向、`navigationBars` 底边、布局方向、密度与字号）完全一致时保留退场快照，任一变化即作废快照、跳过 `drawLayer` 并即时将占位与上报高度归零。
- 播放时固定 3 秒无操作后上下栏一起淡出，遵循系统无障碍超时，不提供关闭选项。暂停、拖动、按住、手势引导及倍速菜单打开时停止计时，恢复后重新计时。
- 播放器内系统状态栏始终隐藏。`progressAlwaysVisible`：无 seek 且进度区未激活时显示 1dp 渐变进度线，任一 seek 进行时由 48dp 触控高度的活动进度区替代（两种模式一致）。两种模式下顶栏与底部播放按钮共用 `showControls`，隐藏时横滑定位只唤起进度区。FULLSCREEN 入场默认隐藏上下栏（原子置 isFullscreen=true+showControls=false），单击画面同步切换上下栏。非 FULLSCREEN 态 controls 可见时显示完整进度区和圆钮，controls 隐藏时保留 1dp 进度线。

## 图片查看手势

- **输入归属与三槽位窗口**：指针输入由 `ViewerPointerInput` 单一所有者接收，经 `ui.gesture.GestureKernel` 归一化后交给 `ViewerGestureReducer`；缩放 / 平移 / 越界 / 下拉的逐帧变换只保存在 `ViewerMotionController` 的 Compose state（`MotionTokenGuard` 保证只有最新动画代次可写帧或完成），不经过 ViewModel StateFlow。窗口最多三槽（`ViewerWindow`：previous / current / next，槽位身份 `ImageSlotKey(imageId, generation)`），翻页只在 `ViewerPageCoordinator` 校验通过并 `commitTurn` 时原子旋转；`ViewerSemantics` 只对当前页暴露一个无障碍节点。
- **距离或速度翻页（起始设计值，非设备实测结论）**：窗口宽 `W`、密度 `d`、touchSlop 与平台最小 fling 速度下，距离阈值 `D = min(60dp, 0.25W)`，速度翻页最小位移 `F = min(D, max(16dp, touchSlop))`，最小速度 `V = max(minFling, 600dp/s)`，横向优势 `1.25×`（`|vx| ≥ 1.25×|vy|`）。松手满足 `|pageX| ≥ D`，或同向且 `|pageX| ≥ F` 且速度达标 → 翻页；反向强速度或未达阈值 → 回中；无相邻页 → 边界提示 + 回中。翻页速度历史在 `pageX == 0` 或换指时重置；松手前停顿超过 `80ms` 时速度按 0 处理（只能靠距离翻页）。
- **跟手与边界阻尼**：有相邻页时当前 / 邻页按 1:1 跟随（位移夹在 ±宽度内）；无邻页时按 `resistedDistance(raw, limit)` 阻尼，上限 `min(72dp, 0.18W)`。放大后水平拖动先由 `distributeHorizontal` 在内容边界内平移，余量连续进入越界翻页；**回拖先抵消越界量，再平移内容**。采样频率不改变拖动手势结果。
- **缩放与滑行**：放大后单指平移，松手速度按 Android 系统最小、最大滑行速度逐轴过滤和限幅，使用 Compose 样条衰减；内容到达边界即停，惯性不触发翻页或退出。按下即接管并停止滑行，刚滑行 / 接管翻页动画后的轻触不切换控件。多指切换清空速度历史；双指 pinch 按两指中点锚定缩放（单帧比例夹在 0.5×–2×，缩放范围 1×–5×），双指接管时翻页和下拉反馈回到原位。Pinch 后剩余一指只平移、禁用翻页 / 下拉；全松开（`AllUp`）恢复导航，缩放 `≤ 1.02×` 时收敛回适屏（1×、无偏移）。双击在适屏处按点击位置放大到 2.5×，已放大时复位；无障碍缩放步进 2×。
- **取消语义**：`CANCEL`（平台取消、被消费、指针丢失、几何 / 媒体变化、生命周期、分离等 `CancelReason`）只清理手势状态与越界反馈（必要时发出 `Return` 视觉动作），**不触发**翻页、退出、单击、双击或滑行等任何业务提交。
- **已看、失败页与分享守卫**：当前页只有在元数据与**正文解码**都成功（`MetadataState.Ready` 且 `DecodeState.Ready`）后才写已看；仅元数据 / 缩略图就绪不记录，快速翻过的页面不记为已看，写入在独立 `progressSaveScope`（单条 5s 超时）。元数据或解码失败的槽位保留在窗口中，显示失败与重试且可继续翻到相邻页。图片分享准备中切页、重载或退出会自动取消旧准备并使 `ViewerShareGuard` 的 token / slot 失效；准备完成前再次核对 token 与当前槽位，旧页不会弹出分享面板或迟到的失败提示。
- **临时提示、加载态与无障碍**：翻页 / 边界提示复用 `MediaFeedbackPill`，由 `ImageChromeLayout` 在同一布局阶段实测顶栏高度并居中保持**固定顶部锚点**（`safeDrawingTop + 64dp`；若当前密度与字号下曾测得更高顶栏，则按 `safeDrawingTop + cachedTopBarContentHeight + 8dp` 锁定，顶栏显示、退场或隐藏时均不上下跳动），原地 `120ms/150ms` 微淡入微缩放并暴露 `LiveRegionMode.Polite`；经 `TransientFeedback` 默认显示 `750ms`（单调 token，新提示覆盖旧计时；加载完成不提前清除）。回收统一只用底部可撤销 Snackbar（L3），不叠发顶部回收胶囊。缩略图状态以三态（`Loading` / `Ready` / `Failed`）记录，仅成功解码投影 `hasThumbnail = true`（新尺寸请求立即重置为 `false` 并忽略过期回调）；缩略图就绪或正文升级解码时在顶栏下显示 `2dp` 进度细线（退场动画期间保持避让，不居中转圈），无缩略图且当前槽位等待 `> 250ms` 才显示带半透明圆底的弱居中 spinner（切换 `slotKey` 立即重置计时）；失败提示卡片置于 `GlassRole.Viewer` 半透明底板上。`ViewerSemantics` 用 `clearAndSetSemantics` 只对当前页暴露一个焦点：朗读文件名、单击切换控件，自定义动作只列可用的放大 / 缩小（当前页正文就绪且未超出 1×–5×）与上一张 / 下一张（无相邻页时不提供）。

## Browse 排序约定（浏览排序）

- 宫格和瀑布流分别记忆 2–5 栏，旧的 1 栏偏好在浏览时按 2 栏显示；瀑布流模式下文件卡片仅展示缩略图，不显示文件名文本（保留无障碍描述及文件夹名/计数后缀）。
- 文件长按打开居中底部操作面板，面板最大宽度 320 dp，标题和操作区分隔；面板提供单项分享和多选入口，分享失败时在面板内显示可访问的通用提示，保留重试与关闭面板的能力。搜索页顶部多选按钮可进入或退出选择模式。选择模式内长按切换该文件的选择，返回键退出并清空选择。

- **排序与分组**。平铺与目录各自取得文件候选。对已接纳的文件，两个模式均按扩展名分为其他文件、图片、视频，依次显示。目录模式将可见文件夹放在这些组之前。各组位置固定。改文件排序键时，同步更新 `BrowseItemBuilder` 的 `nameThenPathThenId`、`otherFilesComparator` 或 `mediaComparator` 及相应回归用例；三者均以行 ID 作最后决胜键，支持空文件名（文件夹组另用 `folderNameComparator` 按自然文件名排）。
- **文件接纳**。平铺在 SQL 中筛选 READY 行。MEDIA_ONLY 和 UNWATCHED 均要求落库类型为 VIDEO 或 IMAGE，UNWATCHED 再要求没有播放记录，或进度和时长均为零且未完成。浏览界面隐藏评分和星级筛选，旧的星级筛选请求固定为关闭，平铺候选不因评分隐藏。目录直属文件按文件名扩展名分类。图片和视频按当前播放状态筛选；其他文件在 ALL 或回收站筛选下接纳。
- **子目录的计数与显隐**。对每个子目录，N 按相对当前目录的第一段路径归集，每个通过目录文件接纳条件的 READY 后代行贡献 1。对相同的文件名、播放和筛选输入，后代行和直属文件的接纳结果相同。两处共用媒体扩展名清单及媒体行的播放检查。底层保留的星级参数只用于兼容，正常浏览始终传入关闭。N 可包含同路径的多行和更深层的文件。UNWATCHED 下，已知没有子目录、直属视频数大于零且这些视频均已播放的目录行会隐藏；这里已播放按进度大于零或已完成判定。目录行的回收站数另计。直属统计先经过落库类型闸门，再取视频后缀；落库类型变化只有改变上述叶目录判定才会影响显隐。拼图从独立的任意深度候选中选视频后缀并取前九个 ID；候选变化只有改变保留的 ID 序列才会改变该素材序列。落库类型影响直属统计、拼图候选和递归分类统计的查询条件，见[存储规格的 Room v6](storage-security.md#room-v6)。
- **各轴的键**：图片组、视频组的文件名轴比较自然文件名（`FormatUtils.fileNameComparator`）。时长轴分别比较图片的 `dateTaken` 与视频的 `duration`，沿用「按时长排序」标签。大小轴在两组均比较 `fileSize`。
- **缺失值最小**：各媒体组内，缺失时间在升序排最前、降序排最后。负数与零保留数值意义，时间升序为缺失、负值、零、正值。
- **并列次级键与降序**：三个轴的降序都是对应升序在**去重前**的行序的**严格反转**：文件夹组、其他文件组、图片组、视频组各自反转，组间位置不变（目录模式随后按 `relativePath` 去重，保留在该方向下首次出现的行）。数值轴（时长 / 大小）上键值相同的行，升序按自然文件名 → `relativePath` → `id` 逐级升序，降序逐级降序；缺失值仍然最小（升序排最前、降序排最后）。文件名轴对图片、视频两组分别按上述三键升序，降序逐组严格反转去重前的行序。其他文件组在三种升序模式下按自然文件名 → `relativePath` → `id` 升序，在三种降序模式下逐级降序；文件夹组在三种升序模式下按自然文件名升序，在三种降序模式下倒序。口径由用户于 2026-12-11 确认（P1、P2 都倒序，以及向三个降序模式的推广），文件夹组按同一规则延伸，取代此前「其他文件固定升序、数值轴并列项两个方向都升序、数值降序下文件夹保持升序」的默认值（[ADR-035](../../DECISIONS.md#adr-035-浏览排序的降序是升序的严格反转数值轴并列项其他文件组与文件夹组随方向倒序)）。
- **不变量与适用范围**：给定相同的已接纳文件行和同一排序模式（轴及方向均固定），文件组的行序与 DAO 返回次序无关。**只重新分配 ID**（方向与其余输入不变）：只有此前各键全平（含适用的数值主键、自然名称及路径）的同组行才可能换位；目录去重保留的记录可能变，路径序列保持相同。平铺保留 SQL 接纳的每行；目录在拼接文件夹与各文件组后按 `relativePath` 保留首行（`distinctBy`）。**只切换排序方向**（行与 ID 不变）：路径序列与同路径保留的记录可以同时变化。限于两模式共同接纳、且在目录拼接后、去重前各自的路径唯一的直属文件：将两边限制到这些文件后，其他文件组、图片组、视频组在六种排序下分别具有相同的相对顺序。回归测试：`BrowseSortOrderTest` 验证输入重排、决胜键、目录去重和四组组内方向；`BrowseSortTwoModeConsistencyTest` 走真实 Room / DAO，反向重建用例逐模式比较该样本的路径序列；`BrowseItemBuilderTest` 验证文件夹组及各模式的单组排序。
- **媒体返回首帧**：打开媒体时在浏览页 ViewModel 内保留一份当前列表引用，离屏停止查询。返回时仅在目录、浏览模式、排序和筛选一致时展示旧列表。后台重新查询完成前不允许对旧列表执行文件操作或消费返回定位。新结果即使为空也替换旧列表，消费定位后释放引用。
- **返回居中定位与回退**：从播放/看图页返回浏览页时，导航层经浏览页 `NavBackStackEntry.savedStateHandle` 写入一次性 `ReturnFocusTarget`（含目标 ID、媒体类型、期望目录、有界邻近队列窗口及退出媒体的紧凑排序兜底字段），浏览页在内容就绪后于当前布局（列表/网格/瀑布流）将对应项居中，并按与当前 `browseItems` 同步发射的 `browseItemsSortMode` 定位。若原目标已消失（如 `UNWATCHED`/回收站筛选隐藏或删除），依次按四级回退解析：① 精确匹配 ID；② 复用 `BrowseItemBuilder.insertionIndexFor`（优先内存起播快照，进程重建后回退到持久化排序字段）按当前列表实际排序插值到所属媒体组内；③ 邻近队列窗口（先右后左最近命中）；④ 所属媒体组边界。请求采用一次性消费（校验 `requestId` 后以 `set(null)` 清空，不用 `remove` 以保持 `StateFlow` 持续监听）：仅在居中完成、用户手势接管、目标不可解析、目录不匹配或非 `Content` 终态时消费；因生命周期或视图模式切换取消协程时不消费也不吞 `CancellationException`，留待新布局继续执行。

## Error Handling（错误处理一致性）

- `SyncException.code` 模式（21 SyncErrorCode + SyncOperation）：结构化、可测试、无文本泄漏。
- `ErrorMessageMapper`：`classifyRemoteError`（code）→ `syncErrorMessage`（R.string）——无文本散布。
- **单一真相表 `syncErrorResources(code): SyncErrorResources(message, previewIssue)`**（`sync/ErrorMessageMapper.kt`）：`SyncErrorCode` × 展现场景 → 字符串资源，`when (code)` 穷尽、无 `else`（新增错误码编译期即暴露）。两列是**有意分开**的场景，不要合并：`message` = toast/dialog 通用文案，`previewIssue` = 预览页 issue 文案（更具体，如 `sync_preview_issue_network`）。资源本身不带格式化参数、不嵌主机名。
  - `syncErrorMessage(e, context)` = 码 → 表 → `context.getString(res.message)`；**唯一例外** INSUFFICIENT_SPACE：`SyncException.expectedBytes / availableBytes` 均可用（`> 0` / `>= 0`）时用带字节数的 `sync_error_insufficient_space`，否则回落表内通用行。
  - `syncPreviewErrorResource(code)` 只是对 `previewIssue` 列的一行委托，新增场景时加列而不是再加一个 `when`。
- **播放器错误**：`PlayerUiState.hasPlayerError: Boolean`（不携带 `PlaybackException.message`）；UI 用固定 `R.string.player_error_generic`；日志保留底层异常供诊断。
- **Provider 错误**：统一安全 `FileNotFoundException`（资源文案），不泄漏 URI/id/path。
- **错误文案不含主机名**：网络类错误（UNKNOWN_HOST / CONNECTION_REFUSED / TIMEOUT）一律映射到通用资源（`error_unknown_host_generic` 等），资源里不预留主机占位符；`SyncException.host` 仅供诊断/日志，绝不格式化进用户可见文案（红线 4）。

## Known Residual Risks（accepted, personal-use）

1. **Generic ViewModel catches show `sync_error_unknown`** for non-sync exceptions (by design — never leak `e.message`). Diagnostics via Log.
2. **`security-crypto 1.1.0`**：已由 `1.1.0-alpha06` 升至稳定版，不再是 alpha 依赖；EncryptedSharedPreferences / MasterKey 仍为凭证与主密钥的唯一封装。该库整体已在上游弃用且没有更新版本：留守是有意决定（`DECISIONS.md` ADR-021），三处声明以 `@Suppress("DEPRECATION")` 加理由标注；迁移到 Keystore 自管存储是单独的安全设计任务。
3. **`SyncEngineBoundaryTest` 重试用例真实退避耗时**（~1-3s），因 `Dispatchers.IO` 上 `delay` 无法被虚拟时间控制。
4. **`androidTest` DAO 测试未在真机执行**（编译验证通过；项目无 CI，本机也无模拟器）。
5. **播放器进度保存 drain 单条有界**：每次 `saveProgress` 以 `saveTimeoutMs`（默认 5s，`@VisibleForTesting` 可注入）为上界，超时放弃该条并继续 drain——挂起的保存不再无限延长 scope 持有 ViewModel 引用，但极端慢 IO 下末次保存可能被放弃。
6. **同步整轮 Throwable 兜底的磁盘一致性边界**：单文件一致性由两阶段提交（tmp→finalize）保证；但 Error（OOM 等）落在 finalize 后、DB 行 PENDING→READY 提交前的元数据窗口时会留下孤儿 tmp/final 文件——由下次 dryRun 的清点自愈，不做即时清理。

其余风险见 [sync.md](sync.md)（listDirectories/isNotFound/classifySmb/two-phase-commit）。
