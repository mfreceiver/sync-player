# Sync Engine & Error Model

> 本文档是 Sync Player 同步引擎与错误模型的权威来源。`AGENTS.md` 仅引用本文。

## Overview

- 镜像同步（remote → local），多源（SyncSource + SyncRelation）。
- **dry-run first**：先预览，用户确认后执行。
- 前台服务（`dataSync` 类型）。
- 并发上限 `Semaphore(3)`。

## 核心流程

```
dryRun(relationId)
  连接 → 分批写扫描暂存 → 完整性确认 → 与本地 DB、回收站比较（一次远端枚举）
  同一 relativePath 互斥产出 DOWNLOAD / DELETE_LOCAL / DELETE_BOTH：DryRunResult
  失败路径：E8（三类计划与 DELETE_BOTH 授权一并清空）与扫描器收尾

用户确认 → 含删除、过期或已变更的计划重扫一致后提交 → PendingSyncActionDao 持久化

consumeAndExecute(key: RunKey) 的统一管线执行路径
  行身份核验 → 确认计划核验与消费、配置核验 → markRunning → runPipeline
  → [若有 DELETE_BOTH] SyncConfigurationWrites.mutex 内复核配置 → SyncDeleteExecutor.executeDeleteRunLocked
     （全量成功且有后续项时保留运行态进入下一阶段；失败/熔断/uncertain/配置漂移则短路停派，不进入下载管线）
  → [若无 DELETE_BOTH 或 DELETE_BOTH 全量成功且有 DELETE_LOCAL / DOWNLOAD]
     SyncDownloadPipeline.executeSyncLocked：空间预检、DELETE_LOCAL 镜像清理、分卷下载、元数据与缩略图、结果簿记
  → 管线结果交付 → 世代清扫（StaleGenerationSweeper.sweep）
  → RunKey 正常结清与回执交付；异常出口见下方“待执行行的终态”

预览始终展示并执行完整计划；selectionKey(TYPE:relativePath) 仅标识动作。含删除、证据过期或计划已变化时，先对当前 planId 确认一次，再重跑 dryRun。范围、动作和版本一致且证据新鲜时，直接使用新 planId 和新授权提交，不再弹窗。计划变化时停留预览并展示差异，旧确认失效，只有用户主动执行新计划时才重新确认。新计划为空时不执行。重建时忽略旧版保存的选择；执行层拒绝计划子集。
```

普通干跑见[扫描器接线](#扫描器接线)。生产服务接 RunKey，legacy relation-only drain 未接线，两入口见[待执行行的终态](#待执行行的终态runkey-运行)。

## 组件拆分（SyncEngine 渐进拆分）

- `SyncEngine`：编排（dryRun/dryRunReview/dryRunDelete/executeSync/consumeAndExecute/setPendingTask/consumePendingTask/abandonPendingRun），持有 `storageOperationMutex`。双端删除已随阶段 3 统一到 `consumeAndExecute(key: RunKey)`，`executeDelete` / `executeConfirmedDeleteWithResult` 已移除（ADR-045）。
- `SyncDownloadPipeline`（`executeSyncLocked`，单文件内分段，ADR-017）：预检通过后为本次运行建一个 `Run`（源查找、目标解析、
  预检、收尾进度、结果落库、取消收尾、最终计数都在 `Run` 上）；每个卷按顺序建 `Lane`（复用自己的远端客户端，负责通道消费与
  客户端关闭）；每个下载项一个 `Download`（空间预约、重试编排、回滚登记与失败计数）；每次重试一个 `Attempt`（写入阶段与
  sink：打开、传输、finalize、探针、CAS）。每次成功尝试两次取得配置锁——第一次核验配置并打开 sink，第二次重新核验配置并完成
  finalize、可读性探测和 CAS；网络传输、正常关流和远端版本复核在两次持锁之间；CAS 后的取消检查仍在第二次锁内。回滚清理恰好一次
  （`cleanUpAttempt` 末尾清零登记）。取消收尾由 `Run.finishCancellation` 处理，见[下载 lane 与入口终态](#下载-lane-与入口终态)。对外签名（`executeSyncLocked`
  的九个参数）与分段前一致；构造参数在分段落地后移除过一次从未被读取的 `mediaFileStoreLazy`（Stage 7b）——管线不再直接
  依赖 `MediaFileStore`，store 只经 `storagePort` 触达。
- 每次开始下载时，`SyncProgressPublisher` 在锁内分配不含路径的 `transferId`。后续进度帧沿用该编号，界面按编号保留动画，允许不同目录的同名文件并发下载。
- `SyncProgressPublisher`：进度 `StateFlow<SyncProgress>` + 500ms 节流 + activeDownloadsMap/completedPaths。 下载进度帧复用未变化的已完成路径不可变快照；新增路径或开始新轮时失效，下次发布重建，终态与阶段转换仍保留完整路径。
- `SyncSpaceChecker`：分卷汇总明文字节，求和溢出饱和为 Long.MAX_VALUE。结果区分空间不足和卷不可用。
- `SyncStoragePort` 端口层按契约 / 实现分文件：`sync/SyncStoragePort.kt` 只放**契约**（接口 + 值类型
  `SyncStorageRef` / `SyncVolumeTarget` / `SyncWriteAttempt` / `SyncSpaceOutcome` / `SyncVolumeInfo` /
  `SyncExternalCandidate` + `VOLUME_ID_INTERNAL` + `StorageAccessFailure.toSyncErrorCode()`）；实现在
  `sync/DualVolumeSyncStoragePort.kt`（v2 双卷，兼实现 `storage.VolumeRestorePort`；arch_check 组件 `sync_port_impl`）——
  生产代码**唯一**的实现，也是 `SyncStoragePort` 唯一的 DI 绑定；十个消费者的 `storagePort` 构造参数一律必填、
  没有默认实现（`SyncEngine`、`SyncDownloadPipeline`、`SyncDeleteExecutor`、`FileOperationsUseCase`、
  `SettingsViewModel`、`MetadataRebuildViewModel`、`StorageManagementViewModel`、`ScanStorageProbe`、
  `VideoMetadataExtractor`、`ImageMetadataExtractor`）。`SyncEngine` 为「两端删除确认」
  在注入端口外包了一层委托对象（只改写 `removeLocalFiles`），不是第二个实现。缩略图写入同样经端口
  （`writeThumb(id, bytes)` / `writeThumb(ref, bytes)`，Stage 7c）：行→ref 的路由留在调用方
  （两个 metadata extractor 的 `writeThumbRouted`，fail-closed 三态，ADR-030：行取不到——查询异常或行不存在——
  不写；外部卷行 `CTR_V2` + iv + generation 齐全走 ref，否则不写；只有内部卷行走 by-id。by-id 重载写的是内部
  明文路径，所以未知路由绝不回退到它），端口与实现都是**纯转发**——
  不捕获、不重试、不翻译、不记录路径，store 抛出的异常原样传播、`CancellationException` 永不被吞；大小上限校验与
  tmp→rename 两阶段提交只在 `MediaFileStore.writeThumb` 里。至此 sync 包内除端口实现（`sync_port_impl`）外
  没有对 `MediaFileStore` 的引用，「sync 只经端口触达 store」对读、写、删路径都成立。单内部卷的
  `LegacySyncStoragePort` 已退出生产代码，只作为测试源集里的测试替身
  （`app/src/test/java/cn/vectory/syncplayer/sync/LegacySyncStoragePort.kt`）。sink 边界的异常翻译在
  `sync/StorageExceptionTranslatingSink.kt`。接线只在 `di/SyncModule.kt`。
- 同步通知打开哪个页面由契约决定：`sync/SyncContentIntentFactory.kt`（`fun interface`，
  `forRelation(context, relationId): PendingIntent`，常量 `ACTION_NAVIGATE_SYNC` / `EXTRA_SYNC_RELATION_ID`）。
  sync 包不命名 Activity——目标 Activity 与导航 extras 只出现在 `di/SyncModule.kt` 的 `@Singleton` provider 里；
  `SyncService` 注入工厂，`SyncNotificationHelper` 只接收构建好的 `PendingIntent`。`arch_check` 分层矩阵禁止
  sync 四个组件引用 `app_root`（ADR-016）。

## SyncException（结构化错误）

所有 sync/data-layer 失败抛：

```
SyncException(code, operation, path?, host?, expectedBytes?/actualBytes?/availableBytes?, cause)
```

- `message` **刻意为 null**（不携带显示文本）。
- `SyncErrorCode`（22）: NETWORK_UNAVAILABLE, UNKNOWN_HOST, CONNECTION_REFUSED, TIMEOUT, AUTHENTICATION_FAILED, ACCESS_DENIED, PATH_NOT_FOUND, NOT_CONNECTED, SCAN_INCOMPLETE, SCAN_QUARANTINE_BLOCKED, DOWNLOAD_FAILED, REMOTE_DELETE_FAILED, INSUFFICIENT_SPACE, FINALIZE_FAILED, STORAGE_ERROR, THUMBNAIL_ERROR, DATABASE_ERROR, STORAGE_UNAVAILABLE, STORAGE_IO_TRANSIENT, KEY_UNAVAILABLE, UNKNOWN, HOST_KEY_MISMATCH。
  - 外部 SD v2 新增三码（任务包 B）：卷不可达/缺卡=`STORAGE_UNAVAILABLE`（终态，不进重试白名单，走整卷 offline 停派）；可恢复存储 IO=`STORAGE_IO_TRANSIENT`（瞬态）；加密密钥不可用=`KEY_UNAVAILABLE`（瞬态）。`StorageAccessFailure.toSyncErrorCode()`（`sync/SyncStoragePort.kt`，契约层）把 `StorageAccessFailure` 映射为上述结构化码，由 sink 边界的 `StorageExceptionTranslatingSink`（`sync/StorageExceptionTranslatingSink.kt`）在 write/flush/close 时翻译为 `SyncException`，直接透传不吞。
- `ErrorMessageMapper.classifyRemoteError(e)` 读 **code**（非 message 子串）→ `RemoteBrowseError`。
- `syncErrorMessage(e, context)` 解析 code → `R.string.*`（UNKNOWN 永不泄漏 `e.message`）。

## 不可违背的契约（均有测试锁定）

### E8 扫描失败保护
部分远端快照绝不用于推导 `DELETE_LOCAL`。扫描阶段未带 `SyncException` 的普通异常统一归一化为 `SCAN_INCOMPLETE`（已结构化的建连/认证/路径等 `SyncException` 保留原码），不进下载重试白名单；普通干跑的 E8 处理与失败计划交付见[扫描器接线](#扫描器接线)，回归见 `SyncEngineDryRunTest`、`SyncRemoteScannerScanIncompleteTest`。

**完整列表才是缺席证明（ADR-052）**。镜像删除（`DELETE_LOCAL` 与下载阶段的镜像清理尾扫）只信同一次扫描建出的完整根索引（`SyncRemoteScanner.CompleteRemoteRoot`），不再逐个 `probePresence`：

- 干跑：本地行仅当 `CompleteRemoteRoot.presence(远端相对路径) == ProvenAbsent` 才计划 `DELETE_LOCAL`；其余结果一律不计划。回收站行远端缺失时仍由此完成清理与自愈。
- 空列表保护：远端**一个媒体文件都没有**时却推导出本地删除 ⇒ 抛 `RemoteScanIncompleteException`，整次扫描按 `SCAN_INCOMPLETE` 走 E8（三组计划清空、FAILED）。尾扫（`SyncEngine.removeMirrorCopies`）遇到空根索引同样把全部镜像删除记为 `held`、`code = SCAN_INCOMPLETE`，不提交任何删除。「空」不是「都没了」的证据——远端可能被挂成空目录、共享根填错，或枚举只看到一部分。远端与本地都为空是正常的无动作。
- `presence` 判定：精确命中远端媒体 ⇒ `Present`；忽略大小写后命中远端文件或阻断路径（端点路径别名）⇒ `Unknown(SCAN_INCOMPLETE)`；候选路径本身或其任一后代是被阻断的子树 ⇒ `Unknown`；候选路径非规范形态（空段、`.`、`..`、首尾斜杠、隔离区目录名），或 SMB 下候选路径 / 扫描根含 URL 元字符（`% ? #`）⇒ `Unknown`；其余 ⇒ `ProvenAbsent`。
- 尾扫时计划里的 `DOWNLOAD` 版本与根索引不符（大小或 mtime 已变）同样整批 `held`。
- 被阻断的子树：符号链接、与媒体文件同名的目录——本地同一个相对路径既可能是它、也可能是它下面的文件，无法从远端证明其下没有媒体，故不递归、不当作文件，只登记为阻断路径（`RemoteFile.blockedSubtree`）；它们及其后代之下的本地行永远不会被判为缺席。`probePresence` 的实现与直测保留，但它不再是删除依据。
- 枚举完整性（传输层，SMB / SFTP 一致）：扫描前复核扫描根确为目录（否则 `PATH_NOT_FOUND / BROWSE`）；每个目录枚举两遍，两遍条目名集合不一致即抛 `RemoteScanIncompleteException`；SFTP 遇到既非目录、普通文件、符号链接的条目同样按扫描未完成处理。回归见 `CompleteRemoteRootPresenceTest`、`SyncEngineDryRunTest`（空远端）、`SyncRemovalIntentTest`、`SyncEngineFailureBookkeepingTest`、`SyncRemoteScannerScanIncompleteTest`。

测试接线：注入 `ScanStagingStore` 时引擎走批量端口 `BatchedRemoteScan.scanFiles` 流式入暂存，未注入时直接 `listFiles` 一次取回（引擎单测即此路径）；「待删行不在远端」的用例让远端仍带着 `keptRemote`（与本地 `keptLocal` 元数据一致——根索引非空，又不添任何计划），见 `CompleteScanTestSupport.kt`。

### 扫描暂存

- SMB 和 SFTP 遍历目录，每满 200 条将媒体条目交给扫描器。字幕、校验清单等非媒体条目在传输层过滤。扫描沿用播放器支持的图片和视频扩展名。
- 枚举完整性（ADR-052）：`scanFiles` 入口先复核扫描根确为目录（SFTP 空根按 `.` 复核），否则 `SyncException(PATH_NOT_FOUND, BROWSE)`；每个目录枚举两遍，两遍的条目名集合不一致即 `RemoteScanIncompleteException`；符号链接与「和媒体文件同名的目录」登记为阻断路径（`blockedSubtree`，不递归、不算文件），既非目录 / 普通文件 / 符号链接的条目按扫描未完成处理。暂存里只存媒体条目（读回条目数与本次追加数不一致同样按未完成），阻断路径在同一次扫描中留在内存，完整根索引由二者重建。
- `ScanStagingStore` 的扫描阶段包括 `openScan`、分批写入、`markComplete` 和 `loadCompleteEntries`。暂存失败处理见[扫描器接线](#扫描器接线)。
- DB 只允许读取 COMPLETE 快照；完整空扫描允许发布空快照。扫描暂存按代次保留近期终态并清理上个进程遗留的 OPEN 快照。重复路径的处理见[扫描器接线](#扫描器接线)。协议库仍可能在内存构建单个目录的条目，计划也会在完整枚举后载入内存。

### 双端删除与远端隔离区

- DELETE_BOTH 授权只在当前进程的最新交互式预览内有效，绑定一次性动作、源及凭证修订、远端根、相对路径、远端大小和 mtime，以及本地 READY 行的 id、卷、generation 和版本。预览仅列出仍在回收站且和远端同版本的条目。
- 执行复核回收标记、本地行及远端属性。批量双端删除按「每次运行 + 每 lane 独立子目录」布局隔离区：`<远端根>/.sync-player-quarantine/<runId>/lane-<n>/<scanId>-<随机标识>`（`runId` 每次删除运行唯一，`lane` 序号从 0 起；无 lane 参数的独立调用回落至根下 `<scanId>-<随机标识>`）。改名成功后重新探测隔离对象的类型、大小和 mtime，并再次复核本地授权。通过后只删除隔离路径。原路径上的同名新文件留在原处。
- 远端确认删除后才进入本地删除，本地阶段还要复核回收标记和行版本。用户重新扫描并确认可获取新授权。预览核验、逐项失败计数与页面终态见[收尾断开规则](#收尾断开规则)的删除执行器段。
- 改名后若有隔离条目遗留，供管理员按大小、mtime 和同步失败记录核对，确认来源后手动恢复或删除。**扫描侧与存在性探针的残留守卫采用递归判定**：`.sync-player-quarantine/` 下**任意层级**存在文件或非目录条目（含历史旧版扁平布局直接位于根下的文件、以及 `<runId>/lane-<n>/` 子目录中的文件）均视为残留，触发 `SCAN_QUARANTINE_BLOCKED` 与 E8（清空 `toDownload`/`toDelete`，避免按隔离中的远端文件推导本地删除）；**空子目录**（含正常运行留下的空 `<runId>/lane-<n>/` 目录）不算残留，不阻断后续扫描或存在性探测；不可读或超深度的隔离区按 fail-closed 判为阻塞。部署时保持该命名空间仅同步账户及管理员可写。应用无定时或按年龄清理。SMB/SFTP 的属性读取和改名之间仍有并发窗口。

### 统一执行归属与页面重连（`SyncService` + `RunKey`，ADR-045）

- 自阶段 3 起，双端删除不再由进程内 `SyncPreviewDeleteTasks`（`@PreviewDeleteScope`）独立运行；`SyncPreviewDeleteTasks`、`@PreviewDeleteScope`、`di/PreviewDeleteScopeModule` 与 `SyncEngine.executeDelete` / `executeConfirmedDeleteWithResult` 均已移除（取代 ADR-004 的双队列拆分）。
- 用户在预览页确认后，无论批次包含 `DELETE_BOTH`、`DELETE_LOCAL` 还是 `DOWNLOAD`，统一由 `SyncPreviewViewModel.submitPlan` 组装带 `RunKey` 与 `ConfirmedMirrorPlan` 的 `PendingSyncTask`，落入 `pending_sync_action` 并启动前台 `SyncService` 经 `SyncServiceDrainCoordinator` → `SyncEngine.consumeAndExecute(key: RunKey)` 串行执行。
- 预览页只有一个计划（ADR-049）：一次扫描同时列出下载、永久删除（`DELETE_BOTH`）与移除本机副本（`DELETE_LOCAL`）三组动作，一次确认后作为**同一个** `PendingSyncTask` 提交；页面没有下载 / 删除模式之分，按钮文案与警告按计划里实际存在的动作组合选择（`executeLabel(summary)`），无变更的判定是三组均为空。
- 离开预览页后任务由前台服务继续运行；同进程内重进预览页时，`SyncPreviewViewModel` 通过 `SyncEngine.activeRunKey(relationId)`（或当前 `progress.isRunning`）重连运行态，并经 `SyncEngine.runReceipts` 按完整 `RunKey` 接收终态回执（`Finished` / `ReviewRequired`）。进程死亡后 `SyncService`（`START_NOT_STICKY`）不自动续跑，已落库的破坏性行也绝不在无 `RunKey` 条件下消费，需用户重新扫描确认。

### 本地删除一致性（删除契约）
本地为双卷（内部 PLAIN + 外部 CTR_V2），所有删除经 `SyncStoragePort.removeLocalFiles(id, intent)`：
- 先 `resolveRemovalRef(id)` → `RefResolution`：`NoRow` / `Pending`（未提交行，直接删行）/ `Ready(snapshot)` /
  `Invalid(code)`（非法组合：内部卷非 PLAIN、外卷非 CTR_V2、iv≠8 字节、generation/datasetId 非法分量…）。
- `RemovalIntent`：`LocalCopy`（DELETE_LOCAL/移除副本）、`BothEnds`（DELETE_BOTH，remote-first）、
  `Orphan(expected)`（元数据重建清理：**必须**与发现阶段的 `RemovalSnapshot` 完全匹配——含
  generation/datasetId/size/mtime——才删；用户确认期间文件被同步按原 id 修复 → `Changed` 不删）。
- 结果 `DeleteOutcome`：`Removed` / `AlreadyMissing` / `NoRow` / `Changed` / `Failed(code)`；只有
  `Removed`/`AlreadyMissing` 才允许删 DB 行；测试源集的单内部卷 `LegacySyncStoragePort` 对任何外部卷行 fail-closed。
- **dryRun 探针同源**：`ScanStorageProbe` 用与 `classifyRemovalRef` 相同的 `resolveRowRef` 分类，
  非法行 → `IO_ERROR`（E8），**绝不**按“iv/generation 缺失”推断缺失；仅显式 PENDING
  且卷可达才报 MISSING；探测前后复核卷可达性。文件级探测只经端口：`storagePort.probeFinalized(ref, size)`
  （ref 级成员，不读 DB；卷不可用 → `IO_ERROR`；store 抛出的非取消异常在端口边界折叠为 `IO_ERROR`，
  仅 `CancellationException` 传播）——探针不接触 `MediaFileStore`，store 的 `StorageAccessFailure`
  因此与其它探测 `IO_ERROR` 同样在扫描器产生 `STORAGE_ERROR`。E8 的结果与异常出口见[扫描器接线](#扫描器接线)。
- 浏览器手动删除（`FileOperationsUseCase`）：文件缺失按成功处理，真实 IO 错误保留 DB 行返回
  FAILED——绝不误删不可恢复的数据。
- **下载两阶段提交**：先写临时文件，close 校验长度，再 `finalize` 原子 rename。外卡使用带 generation 的临时文件和正式密文路径。
- **finalize 不确定**：PRESENT 仅回收本次 tmp。ABSENT 尝试回收本次正式文件。UNKNOWN 保留磁盘产物。内部卷的新旧正式路径相同，ABSENT/UNKNOWN 清除可能失效的旧索引。外卡保留上一代 READY 行及播放记录，新占位行须通过 PENDING 状态、空 generation 和创建时间的条件删除。
- **世代清扫**：在存储互斥锁内扫描外卷当前 dataset。回收无 DB 引用的旧世代正式密文、缩略图和同格式 `.tmp`。目录检查或 DB 批查失败保留文件，卷重新可达后可在后续同步重试。

### 取消优先
按站点区分业务处理、取消清理与恢复业务时的判活。扫描失败标记见[扫描器接线](#扫描器接线)，pending 行清理见[待执行行的终态](#待执行行的终态runkey-运行)，卷预约、lane 客户端收尾及兄弟 lane 的提交窗口见[下载 lane 与入口终态](#下载-lane-与入口终态)。CAS 冲突清理传播取消并保留胜出行。已发布 SFTP 会话的通道关闭与 SSH 断开见 `SftpFileClient.disconnect`。

### 终态簿记（`lastSync` 快照与同步日志）
下载管线、删除执行器、扫描器和预览页的簿记调用点如下。写入和日志后端的异常出口见[收尾断开规则](#收尾断开规则)第 4 条。

ADR-024、025、027、028、029 记录这些调用点的取舍。现行分支由第三列定位。

| 簿记或收尾 | 调用点 | 执行规格 |
|---|---|---|
| 成功或部分失败的快照、旧日志清理 | 管线 `Run.finishRun` | [收尾断开规则](#收尾断开规则)第 4 条 |
| 预检与失败快照 | 管线预检、`recordSyncFailure`、`Run.finishFatal`，执行器通用失败分支 | [收尾断开规则](#收尾断开规则)第 4 条 |
| 失败历史行 | 管线 `recordSyncFailure`、`Run.finishFatal`，执行器通用失败分支 | [收尾断开规则](#收尾断开规则)第 4 条 |
| 删除成功或部分失败的快照、旧日志清理 | 执行器 `executeDeleteRunLocked` | [收尾断开规则](#收尾断开规则)第 4 条 |
| 逐文件失败审计行 | 管线 `recordDownloadFailure` | [下载 lane 与入口终态](#下载-lane-与入口终态) |
| pending 行结清与 RunKey 交付 | 引擎的 RunKey 正常结清、异常收尾与 legacy relation-only 结清入口 | [待执行行的终态](#待执行行的终态runkey-运行) |
| 删除执行器断开 | `executeDeleteRunLocked` | [收尾断开规则](#收尾断开规则)的删除执行器段 |
| 普通干跑失败汇总行 | `dryRunLocked` | [扫描器接线](#扫描器接线) |
| 无动作扫描的快照 | `SyncPreviewViewModel.scanPreview` | [收尾断开规则](#收尾断开规则)第 4 条 |
| 扫描器断开 | `dryRunLocked`、`withCompleteRoot` | [扫描器接线](#扫描器接线) |
| 下载 lane 的客户端释放 | 出口关闭、失败丢弃、两处重连 | [下载 lane 与入口终态](#下载-lane-与入口终态) |
| 关系编辑页断开 | 浏览目录与测试路径 | [收尾断开规则](#收尾断开规则)的关系编辑页段 |

### 收尾断开规则

扫描器、下载 lane、删除执行器与关系编辑页的浏览和测试路径共用 CleanupBoundary。收尾的 primary 是省略本次 close 或 disconnect 后，本应从主体连同其失败分支逃出的异常，普通 Exception 也可成为 primary。 下列共同规则与各站点段是收尾的执行规格。本文中的普通异常指 CE 以外的 Exception，CE 指 CancellationException。已出队的 RunKey 另见本节的[待执行行的终态](#待执行行的终态runkey-运行)。

1. **转换失败。** handling(reason) 包住调用方交给它的整个处理块。非取消失败成功转为值后才能交回结果。reason 为 CE 时，即使处理块正常结束，handling 也重抛同一 CE。若处理块抛出异常，最早的 Error 胜出；普通业务 Exception 正在转换时，处理块的 CE 可以接任；其余情况保留 reason。
2. **执行收尾。** 有 primary 时，收尾的首个 Error 可接任非 Error 的 primary。其余情况保留 primary。两个不同对象竞争时，败者追加到胜者的 suppressed，保留原有顺序和层级。这条路径没有单独的断开 WARN。两个阶段都只跳过本次合流两端为同一实例的情形，跨次可以重复，不做全图去重或环检测。
3. **没有 primary。** 正常收尾保留结果。收尾自身的 CE 和 Error 独立传播。普通断开失败尝试一次安全 WARN。日志后端正常返回或抛普通异常时保留结果，后端抛 CE 或 Error 时由它携带关闭失败逃出。已选定重试或丢弃的站点使用 finish(null, …)。安全摘要只带固定操作标签、类别或码。
4. **簿记的作用域。** 管线、删除执行器、扫描器各有私有 `bestEffort`。写入抛 CE 时直接重抛，Error 越过 catch。普通写失败时尝试写安全 WARN，日志调用返回才回到原调用点继续执行，日志调用逃出的异常交给所在边界。管线的预检、完成及失败快照、失败历史和旧日志清理，执行器通用失败分支的快照及历史行、成功或部分失败分支的快照及旧日志清理，以及普通干跑的失败汇总行按此处理。删除成功或部分失败分支先判定结果，再分别尝试快照和清理，两次调用都返回后才构造带计数的结果。下载失败审计在该文件计数后尝试，后面还有诊断、丢弃和 lane 收尾。预览页的无动作快照仅在合并扫描的 `toDownload`/`toDelete`/`toDeleteBoth` 三组均为空时才尝试写入（合并计划为空：先尽力写 SUCCESS 快照，快照写失败不影响随后展示 NoChanges），使用自己的 try/catch，普通写失败尝试 WARN，随后仍须通过代次检查才写 NoChanges。下载成功审计位于条目提交后。删除审计分别经 logDeleteResult 与 logMirrorRemoval。CONFIRMING 前的 flushScanLogs、引擎的 markRunning 和用户动作属于业务操作。快照写入、旧日志清理、审计行的普通失败可能分别造成卡片陈旧、旧日志留存或历史缺行。
   删除取消、删除致命兜底、下载取消三个快照静默处理普通写失败。前两处把快照的 CE 或 Error 交回所在 handling，下载取消另按[下载 lane 与入口终态](#下载-lane-与入口终态)处理。`finalizeDecidedRun` 的 WARN、回退与回执见[待执行行的终态](#待执行行的终态runkey-运行)。

#### 扫描器接线

- `dryRunLocked` 直接把带 `scan@` 标签的主体交给 `withCleanup`。生产暂存的枚举、批写、判活和 `markComplete` 在同一 try 中，其中的 Exception 触发在 NonCancellable 内尝试 `markFailed`。标记抛 CE 时原异常若为 CE 则保留原 CE，否则传播标记的 CE。标记抛普通异常时尝试 WARN，日志正常返回后重抛原异常。逃出的异常继续走外层扫描边界。暂存读取要求 COMPLETE；普通干跑在读取后还检查远端相对路径重复，重复则抛 RemoteScanIncompleteException。
- 扫描阶段归一化（`wrapSyncException`）：已是 `SyncException` 的结构化异常（建连/认证/路径/隔离区/本地探针等）原样保留其错误码；其余未带 `SyncException` 的普通异常（扫描中段断连、读超时、协议层普通异常、扫描暂存或日志批写失败等）统一归为 `SyncException(SyncErrorCode.SCAN_INCOMPLETE, SyncOperation.SCAN, cause = e)`。CE 直接重抛，Error 越过 catch。`SCAN_INCOMPLETE` 不进入下载重试白名单，E8 守卫不变。
- **一次远端枚举、三类互斥产出**（`dryRunLocked(relationId, reviewPort)`，删除复核与镜像干跑共用）。对每个远端非目录条目按 `storagePaths.toLocalRelativePath(localBasePath, remoteRelativePath)` 找到本地行后依序判定：
  1. **DELETE_BOTH 候选**（优先于镜像对比，避免同一行同时产出 DOWNLOAD）：本地行 `id ∈ getTrashed()` 且 `storageState == READY` 且 `remoteFile.sizeBytes == local.fileSize` 且 `remoteFile.mtimeMillis/1000 == local.remoteModifiedTime/1000`。候选**先过本地 final 探针**（`IO_ERROR` → `SyncException(STORAGE_ERROR, SCAN)` 触发 E8；`MISSING` 仍是 DELETE_BOTH——回收站里的副本缺失不改变"远端同版本"这一事实，也不触发补下载）；通过后登记 `DeleteAuthorization(endpoint, local, remoteRelPath, scanId)` 与带授权的 `PlanRowEvidence`，产出 `DELETE_BOTH`。
  2. 其余（含远端仍在但版本不符的回收站行）按镜像对比：`storageState != VALID`（A8 探针）或 size / mtime(秒) 任一不同 → `DOWNLOAD`；相同则跳过。本地无行 → `DOWNLOAD`。
  3. 本地有行（含回收站行）、`mediaKind != OTHER` 且远端相对路径在同一次扫描的完整根索引里**可证明缺席**（`CompleteRemoteRoot.presence == ProvenAbsent`）→ `DELETE_LOCAL`（回收站行远端缺失时由此完成清理、自愈）。在场、说不清（别名 / 阻断子树 / 非规范路径 / SMB URL 元字符）都不计划；推导出删除而远端没有任何媒体文件时抛 `RemoteScanIncompleteException`（见上文 E8 的空列表保护）。
  同一 relativePath 只会落入一类。`DryRunResult` 形状为 `(toDownload, toDelete, error, toDeleteBoth)`；SCAN 审计日志先缓冲，进入 `CONFIRMING` 发布之前统一 flush。
- 在扫描主体的 try 内，CE 直接重抛（先清授权），Error 越过两个 catch。普通异常进入 E8 的 `handling`，**依次清空 `toDownload`、`toDelete`、`toDeleteBoth`、`deleteAuthorizations`**，发布 FAILED，先归一化扫描根因，再以归一化结果尝试写 SCAN / FAILED 汇总行、写安全 ERROR 诊断并构造失败结果（使日志汇总行与返回给预览页的 `DryRunResult.error` 保持同一错误分类）。部分远端快照绝不推导 DELETE_LOCAL。每次只在两个对象不同时追加 suppressed。处理块构造出三空失败计划且外圈收尾允许交付时，调用方才收到它。
- **授权生命周期**：扫描入口先 `deleteAuthorizations.clear()` 撤销上一轮残留；`planReturned` 守卫——计划经过收尾边界且确认当前协程仍活跃（`ensureActive()`）并实际交回调用方才保留本轮登记的授权，未交回（取消、断开抛出、`Error`）则在 `finally` 清授权。引擎 `dryRun(relationId)` 与 `dryRunReview(relationId)`（单参）入口均先清该关系的 `latestPreviews[relationId]`，后者以实际交回的结果更新 `latestPreviews[relationId]`；`abandonPendingRun` 在清理待执行任务时按预览实例撤销该关系对应的 `latestPreviews` 项，保留其他关系与更新后的预览；镜像与双端删除共用同一份 `PreviewPlanEvidence`，`consumeAndExecute(key)` 在核验 `latestPreviews[relationId]` 与已消费的 `ConfirmedMirrorPlan` 后，经 `plan.deleteAuthorizationsMap()` 装载一次性授权，证据已移除或身份不符时拒绝执行并要求复核。
- `withCompleteRoot` 将连接、完整性扫描与重复路径校验和调用方 `block` 放进同一个收尾边界；其中连接与完整性扫描阶段在 `block` 之前按同一规则归一化普通异常（CE 直接重抛，Error 越过 catch），调用方 `block` 自身的异常不经扫描归一化。镜像移除尾扫描的普通 I/O 失败因此向 `removeMirrorCopies` 与 RunKey 回执传播 `SCAN_INCOMPLETE`（而非退回 `UNKNOWN`）。两个入口的断开分别使用 SCAN disconnect、MIRROR_REMOVAL disconnect 标签，主体交回的值和逃出的异常均按[收尾断开规则](#收尾断开规则)处理。
- **镜像移除尾扫只看完整根索引（ADR-052）**：`removeMirrorCopies` 在 `withCompleteRoot` 的 `block` 里对每个本地快照算 `root.presence(远端相对路径)`，仅 `ProvenAbsent` 才进入 `commitMirrorRemoval`；`Present` / `Unknown` 记 `held`（`Unknown` 时回执 `code` 取其错误码）。根索引为空（远端没有任何媒体）或计划里的 `DOWNLOAD` 版本与索引不符时，整批镜像删除记 `held`、`code = SCAN_INCOMPLETE`。取消点因此落在扫描与每项提交前的本地快照复核上，不再有逐项远端探测。

#### 下载 lane 与入口终态

Lane.consume 用 withCleanup 包住工作循环。downloadOne 的普通失败在 handling 中做必要的回滚、计费、审计和诊断，块正常完成后才丢弃 client。处理故障的胜者见[收尾断开规则](#收尾断开规则)。逐文件 CE 的补偿按需回滚并计入不确定项，再向外抛出。逐文件 try 同时覆盖 downloadOne 和它正常返回后的 ensureActive；其中的 CE 在出口关闭前取消 worker scope 并重抛，出口合流后再对胜出的 CE 幂等取消。 兄弟 lane 在取消检查或可取消调用处观察取消。已经通过提交前检查且探针正常回交的动作仍可能提交并计数。

lane 在首次 connect 前把包装对象赋给 laneClient。失败丢弃前按引用摘下本次会话，再用 finish(null, …) 尝试 disconnect。已有非空 client 时，该次丢弃断开尝试一次，出口对仍已摘下的会话 close 零次。动作 finally 释放已有的卷预约。downloadOne 正常返回即在原 Job 判活，早于取下一项，也覆盖最后一项。出口负责仍持有且没有异常断开登记的包装对象。

两个重连点都在选定下一次尝试后使用 finish(null, …)。建连重试在 disconnect 前向 abortedRetryDisconnects 登记引用，边界正常返回后撤登记，再退避。异常逃出该边界留下的登记由持有它的 lane 在出口取走并跳过 close。登记按引用身份区分值相等的对象。E5 下载重试先退避；delay 交付 CE 时跳过该次重连断开，delay 正常返回后仍可能在断开开始前或执行中收到取消。E5 自己摘下会话、尝试断开，边界正常返回后挂回。建连循环每次调用 client.connect 前都在原 Job 判活。边界正常返回后挂回的包装对象仍可由出口关闭。重试预算与错误码白名单沿用原规则。

出口 close、失败丢弃 disconnect 及两个重连点的 disconnect 都经 releaseClient 在 NonCancellable 内执行，释放结果在保护区外解包，以同一释放异常对象交给所在边界。它保护已开始的释放；若调用永久挂起，出口可能一直等待。

到达 executeSyncLocked 分派处的 CE 进入 finishCancellation。它先发布 CANCELLED，发布正常结束后才在 NonCancellable 内尝试一次取消快照。快照正常或抛普通异常时继续抛原 CE；快照抛 CE 时也重抛原 CE；快照抛 Error 时该 Error 直接离开此 catch，本入口没有把原 CE 挂在它下面，也不经过 finishFatal。发布在快照的 try 之外。到达此入口的 Error 进入 finishFatal；它置 runFailure 为 UNKNOWN，写诊断，按本轮运行计数映射终态并发布（`decidedOutcome`：已有完成、失败、不确定或被扣住的项时为 PARTIAL_FAILED，一个动作都没尝试才为 FAILED），尝试写同一终态的快照和历史行，正常结束时返回 false。对于已进入上述 try 的运行，入口 finally 在返回或抛出前调用 publishRunCounts；计数回调逃出的异常可取代待交付的返回值或异常。相应收尾和计数回调完成时，致命分支才正常交回 false；该分支的相位与快照状态取自同一组运行计数，与回执的映射一致；UNKNOWN 是该分支的 runFailure 和尝试写入的快照码。计数回调优先使用已有的 removals.code。普通异常分支（finishException）同样按这组计数映射 PARTIAL_FAILED 或 FAILED。

#### 适配器的半建连

`SftpFileClient.connect` 将工厂交回的 SSH 句柄登记在局部变量中，握手正常返回后才发布会话。发布前失败时，`cleanupPending` 先取走并清空 pending，对已取到的句柄尝试一次 `SSHClient.disconnect()`。三个 catch 都调用该函数，其 finally 清空 `sshClient` 和 `sftpClient`；越过三个 catch 的握手对象只在 pending 非空时进入该清理。工厂未交回句柄时，本次断开零次。

`SmbFileClient.connect` 采用相同的登记与发布顺序（ADR-034），对取到的未发布 context 尝试一次 `CIFSContext.close()`。工厂未交回 context 时，本次关闭零次。三个 catch 的清理在 finally 中清空 `cifsContext`；越过三个 catch 的握手对象只在 pending 非空时触发清理，此处保留旧字段。成功发布的 context 由 `disconnect()` 接管。SMB URL 主机段统一经 `authority(host, port)` 生成：默认端口（`445` 或视为未填的 `0`）省略端口，其余 `1..65535` 拼为 `host:port`，未加方括号的 IPv6 字面量自动补方括号（已带方括号不重复）；历史主机字段可带内嵌端口（主机名、IPv4 或方括号 IPv6），内嵌端口优先于表单端口；内嵌 `0` 与字段 `0` 均按默认 445 处理。DNS 主机名允许一个末尾根点，URL 和已验证主机字段保留该点；去掉这一个根点后，每个标签仍须非空且符合原标签规则。主机须完整解析，尾随斜线、空白、带符号端口、端口越界或数值溢出在网络检查和工厂之前以 `SyncException(UNKNOWN, CONNECT)` 拒绝；字段端口越界也拒绝。URL 与根浏览守卫共用同一解析结果；仅语法通过校验的主机可写入 `SyncException.host`。

SMB 路径由 `domain/sync/SmbPath.kt` 在探测、浏览、扫描和关系页预览、保存时统一校验。适配器以空串或 `/` 表示服务器根；其余路径可带一个前导 `/`，每段须非空，拒绝实际的 `.`、`..` 段、重复或尾随分隔符、反斜线、问号和井号。共享名与子目录名中的百分号按字面保留，`%2e%2e`、`%2f` 等序列也不做 URL 编解码。

SMB 浏览列表向关系页交付单个可导航路径段作为名称；共享和子目录均只去掉 jcifs 目录名的一个末尾 `/`，余下名称须符合路径段规则。无法表示为单段的条目不提供选择。预览保留调用者所用的前导 `/`；保存须包含共享名，去掉该前导 `/` 后持久化，共享根本身可保存。非法路径建连交付 `UNKNOWN / CONNECT`，已连接的非法路径浏览交付 `UNKNOWN / BROWSE`；非法路径或服务器根的扫描在枚举前按扫描不完整失败。扫描失败按 E8 清空下载和删除计划。

根路径（`/`）探测先调用 `SmbFile.connect()` 经 `IPC$` 完成传输连接、协商与认证（不枚举共享或目录项），以该建连完成作为根探测完成条件，不再二次 `exists()`；探测失败发生在字段发布之前，照常经 `cleanupPending` 释放未发布 context。 网络预检交付已分类失败前判活，根文件工厂交回对象后、`root.connect()` 前也判活。`withContext` 正常返回后、字段发布前再判活，取消可交付 CE 而不发布会话。根路径仍可能因 `IPC$` 树连接返回 `NT_STATUS_BAD_NETWORK_NAME`，按既有分类交付 `PATH_NOT_FOUND`。

下表适用于两个适配器。工厂未交回句柄时，前三个 catch 清理返回后走「释放正常返回」列；兜底直接重抛握手对象。H 是进入该出口的握手对象，R 是直接从释放调用抛出的对象，W 是因普通释放异常而尝试写 WARN 时逃出的对象。CE 指 `CancellationException`，裸对象指既非 `Exception` 也非 `Error` 的 `Throwable`。单元格给出传播对象；单写对象表示不新增 suppressed，A〔B〕表示传播 A，仅当 A 与 B 不是同一实例时调用 `A.addSuppressed(B)`（A 可禁用 suppression）。选择胜者时，最初触发 WARN 的普通释放异常不作为额外的挂接参数。

| 握手出口 | 释放正常返回 | 释放抛非 CE 的 `Exception`，WARN 正常返回 | 释放抛 CE | 释放抛 `Error` | 释放抛裸对象 | WARN 自身抛出 W |
|---|---|---|---|---|---|---|
| CE | H | H | H | R | R | W 是 CE 时为 H，其余为 W |
| `SyncException` | H | H | R | R | R | W |
| 其他 `Exception` | `ensureActive()` 先判活，已取消则交付 Job 的 CE。活跃时 SMB 新建 `SyncException`；SFTP 从 H 起最多查 16 个 cause 链节点，命中 `SyncException` 则交付该实例，落空才新建。新建时均以 H 为 cause、以 `SyncOperation.CONNECT` 为操作 | 同本行左格 | R，跳过判活与分类 | R，跳过判活与分类 | R，跳过判活与分类 | W，跳过判活与分类 |
| 越过三个 catch 的 `Error`，pending 非空 | H | H | H〔R〕 | H〔R〕 | H〔R〕 | H〔W〕 |
| 越过三个 catch 的裸对象，pending 非空 | H | H | H〔R〕 | R〔H〕 | H〔R〕 | W 是 `Error` 时为 W〔H〕，其余为 H〔W〕 |

两侧都用外层 `withContext(NonCancellable)` 保护已开始的释放，内层 `withContext(ioDispatcher)` 执行同步 I/O，以 `Result` 返回调用方后再取出结果。关系编辑页的浏览和路径测试由主线程上的 `viewModelScope` 发起；释放经注入的 IO 调度器执行，返回调用方自己的调度器，两处也可能使用同一线程。取消保护没有为永久挂起的底层断开设置完成时限。释放抛非 CE 的 `Exception` 时尝试写一次安全 WARN，操作标签分别为 `SSH partial connection cleanup` 与 `SMB partial connection cleanup`，消息仅含操作、错误码字段和异常简单类名。调用返回或抛出都不能证明日志已持久化。

适配器对已取得的未发布句柄尝试一次上述释放。SMB 默认工厂为每次连接创建独立的上下文和传输池。凭证上下文与基上下文共用该连接的池门面。关闭凭证上下文时，先由基类尝试摘除 shutdown hook 并关闭自带空池，正常返回后再关闭实际使用的池。摘 hook 抛出时尚未开始池关闭。已登录且满足断开条件时，库可能发 logoff 并等待响应。

jcifs-ng 2.1.10 按主机名建连时，协商失败的 transport 可能在断开前被移出池，失败态和超时重置态也会跳过底层关闭。SMB 适配器记录实际池在建连失败时移除的 transport。无论上述关闭序列返回还是抛出，都对本次记录做一次清理。仅对归属本池且已断开、仍持有打开 socket 的失败对象，通过读取 `SmbTransportImpl.socket` 尝试补关。正常断开回调不登记。读到空值时全批最多复扫两轮，额外主动等待预算共 100 ms。该预算不限制握手、库关闭或系统调度时间。

反射不可用、归属或状态不符、复扫后仍为空及补关的普通失败只尝试安全告警，按原因汇总。新增告警本身的普通失败不重试。库关闭与补关均有异常逃出时，首个 Error 优先，后来的取消可接任先前的非取消 Exception，其余保留先者，异对象尝试挂为 suppressed。合成的释放结果进入原调用点，半建连仍按上表交付。该补偿不保证回收库已清空或覆盖的引用、未经过失败登记的连接或预算后才赋值的 socket。现场证据见[冒烟 D 批](../reviews/2026-12-12-emulator-smoke-d/01-report.md)，该批记录修复前的现象。

S14 设备验收使用同一候选的压缩 release APK。协商失败批末或取消后的底层尝试结束时，以及此后 60 秒内连续两次实采间隔至少 5 秒的恢复样本中，应用到目标的 TCP 连接均须归零（含 ESTAB、CLOSE_WAIT），不得跨批累积。两次恢复样本相对固定基线的 TCP 和非豁免句柄逐键均不得正增，减少不得抵销新增。进程总 fd 与有同期证据的豁免项分列观察。空闲 60 秒后总线程回基线 ±2，SMB 线程和服务端会话回基线。可观测的资源未关闭及 SMB 清理告警须为零，构建裁剪的日志单列不可观测。仅靠 GC 回落或必需证据缺失不得签收。场景、豁免清单与留档见[S14 设备追加裁定](../analysis/20261212-s14-device-closure-astra-advice.md)。

#### 删除执行器

`consumeAndExecute(key)` 的行身份、预览身份、确认计划消费或配置复核拒绝时产出 `FAILED + reviewRequired = true`（配置在进入 `executeDeleteBothPhase` 前发生漂移时另置 `decidedCode = SCAN_INCOMPLETE` 并上报整轮 `notStarted`），不会进入删除执行器或下载管线。通过核验后，`executeDeleteBothPhase` 在 `SyncConfigurationWrites.mutex` 内装载 `plan.deleteAuthorizationsMap()` 并调用 `executeDeleteRunLocked` 消费逐项授权。缺授权在逐项 try 内产生 `REMOTE_DELETE_FAILED`。远端普通失败在 `renameMayHaveRun == true` 时计入不确定，否则计入失败，不确定或隔离区受阻则中止后续项；**逐项边界捕获非 `CancellationException` 的 `Error` 时，若 `renameMayHaveRun == true`，同样先登记该项 `uncertain` 计数、`REMOTE_DELETE_FAILED` 复核码与延迟审计行再原样重抛**，致命兜底按已处理的 `done + failed + uncertain` 计算 `notStarted`，不得把已登记 uncertain 的项重复算入 `notStarted`。改名前失败未必有隔离产物。本地阶段在远端确认删除后再次复核。通过 `DeleteRunOptions` 衔接统一运行：存在后续 `DOWNLOAD`/`DELETE_LOCAL`（`hasFollowUp == true`）且双端删除全量成功（`allOk`）时，`finishDelete` 保持 `isRunning = true`、`phase = SyncPhase.DELETING` 且跳过本阶段 `lastSync` 终态快照与旧日志清理（交由后续 `SyncDownloadPipeline` 统一发布终态与快照）；发生任意失败、部分失败、熔断或取消时直接写入终态（`isRunning = false`）与快照，交回结果由引擎短路停派。
- **失败转换与断开。** 取消、通用 Exception 与 Throwable 兜底各用一次 `handling(e)` 包住本分支的终态处理。FAILED 或 CANCELLED 发布抛普通异常时，转换保留原业务失败或原取消，仅在两个对象不同时追加发布异常。内层授权清理后，外层断开按第 2、3 条合流。例如三个不同对象依次为业务 SyncException S、发布普通异常 O、断开 Error E，转换先得到 S[O]，最终传播 E[S[O]]。断开 Error 同样可以接任运行 CE。
- **通用失败分支的终态。** 逐项 try 之外逃出普通异常时，终态按本轮运行计数映射（`decidedOutcome`）：已有完成、失败或不确定项时为 `PARTIAL_FAILED`，零动作尝试才为 `FAILED`；进度相位、`lastSync` 快照与回执取同一结果（`publishCounts` 交付同一组计数），阶段审计行仍记 `FAILED`。
- **致命兜底。** 原 Error 在兜底的诊断、发布、快照处理或结果构造期间遇到逃出的故障，按第 1 条保留原 Error。兜底正常结束时构造带计数的 FAILED；若 `DeleteRunState` 已有已归并的复核码（如 `REMOTE_DELETE_FAILED`），进度帧 `remoteDeleteReviewCode`、快照 `errorCode` 与回执 `RunCounts.code` 统一保留该复核码，仅在复核码为空时才回退 `UNKNOWN`；内层清理完成且外圈收尾允许交付时执行器才交回该值。
- **快照**：取消分支与兜底分支的 `lastSync` 快照遇普通失败静默吞掉（与迁移前一致，不记摘要）；`CancellationException` / `Error` 交给 `handling` 合流。
- **收尾顺序**：内层 `finally` 先清授权。外层随后进入 `DELETE_BOTH disconnect` 收尾边界，已有 client 才调用其 `disconnect()`。
- **运行身份 `runId` 绑定与外层断开终态交付。** 每次双端删除运行生成唯一 `runId`（与远端隔离区 `<runId>` 子目录共用同一标识）并附着在进度帧的 `SyncProgress.deleteRunId` 上，同时通过 `DeleteRunOptions.runOwner` 绑定到当前 `RunKey` 的引擎运行令牌。执行器在进入外层断开清理**之前**已完成进度发布、`publishCounts` 计数回调与回执构造：若随后外层 `CleanupBoundary.withCleanup` 的 lane 0 `disconnect()` 再抛非 `CancellationException` 的 `Error`，执行器记一条安全 `ERROR` 诊断日志（`DELETE_BOTH disconnect failed:`，仅异常类名/码）并**仍然交付已产出的回执与 `lastSync` 快照**（保留已归并 `reviewCode` 与计数）；仅当本轮尚未产出任何终态（例如 `handling` 内失败或运行取消）时才按不变量 14 继续外抛，断开自身抛出的 `CancellationException` 仍先传播（红线 2）。统一执行下，页面侧不再读取进度帧回退删除终态，而是直接经 `SyncEngine.runReceipts` 按完整 `RunKey`（`relationId` + `nonce`）匹配回执。
- **并发与共同准备阶段（阶段 A 只读 → 创建 lane 子目录 → 阶段 B）。** 通过核验后整轮删除在 `SyncConfigurationWrites.mutex` 内执行（见[配置写门](#配置写门syncconfigurationgate)）。动作经无界通道派给 lane（含 lane 0），**并发度按协议在唯一决策点 `deleteLaneCount(protocol)` 决定：SFTP 为 3（`DELETE_MAX_CONCURRENCY`）、SMB 固定为 1（`DELETE_SMB_CONCURRENCY`，单 lane 串行远端删除，见 ADR-042）**，但两者共用同一套阶段 A 准备、熔断、审计冲刷与进度契约。lane 生命周期严格分阶段，**阶段 A 结束且 lane 子目录就绪前任何 lane 不得领取或发起删除动作**：
  1. **阶段 A（只读共同校验，并行）**：按协议并发上限与动作数的较小值创建全部 lane（lane 0 复用执行器已建连的主客户端；SMB 仅创建 lane 0，不建兄弟连接），并行执行兄弟 lane 建连（`openSiblingClient` / `connectWithRetry`）与全部 lane 的只读 `verifyDeleteQuarantineClean()`——仅递归校验 `.sync-player-quarantine/` 及全部子目录中无任何文件（**阶段 A 零 `mkdir`、零 `rename`、零 `rm`/`delete`**）。任一 lane 出现不可恢复码（`AUTHENTICATION_FAILED` / `HOST_KEY_MISMATCH` / `PATH_NOT_FOUND` / `ACCESS_DENIED` / `SCAN_QUARANTINE_BLOCKED`）或 lane 0 准备失败 → 阶段级 `FAILED`，**零远端变更、零删除**，不派发任何动作；兄弟 lane 可恢复连接失败（重试耗尽）→ 该兄弟不参与本轮并立即释放连接，由剩余就绪 lane（至少 lane 0 可用）继续；准备阶段内的取消由 `CancellationException` 先传播（红线 2）。
  2. **子目录准备与本 lane 复核（阶段 A 全绿之后、阶段 B 之前）**：阶段 A 全部通过且未停派后，由 lane 0 顺序创建缺失的 `.sync-player-quarantine/<runId>/lane-<n>/`（`ensureDeleteQuarantineLanes`，每轮独立 `runId` 与单写者顺序建目录，消除多 lane 并发 `mkdir` 竞争）；随后每个就绪 lane 在进入消费前调用 `verifyDeleteQuarantineLaneEmpty(runId, laneIndex)` 复核自己的子目录为空。任一步失败同样按阶段级 `FAILED` 且零删除处理。**子目录创建阶段的错误分类**：仅「目标路径已存在且不是目录」映射为 `SCAN_QUARANTINE_BLOCKED`；权限、认证、传输、超时等异常分别经 `classifySftpException` / `classifySmbException` 映射（未分类归 `REMOTE_DELETE_FAILED`），不得把网络断连或权限不足误报成「隔离区存在残留需人工复核」。
  3. **阶段 B（派发与消费）**：子目录准备与各 lane 复核全部通过后才将动作写入通道并启动 `consumeLoop`。`DeleteRunState.halt(code)` 置 `halted` 并记录停派码后，各 lane 在取下一条动作前检查一次，之后不再派发；**在途动作不被取消**，各自跑完或失败。阶段 B 停派来源：`renameMayHaveRun == true` 的不确定失败（`REMOTE_DELETE_FAILED`）、动作失败码属 `{SCAN_QUARANTINE_BLOCKED, AUTHENTICATION_FAILED, HOST_KEY_MISMATCH}`。未派发的动作计入 `notStarted`。
- **每 lane 独立子目录 + 逐文件空目录校验（见 ADR-043）。**
  - **SFTP（并发 3 路）与 SMB（并发 1 路，ADR-042）均不再使用会话级跳过**：移除 `SftpFileClient.deleteQuarantineSessionPrepared` 与 `SftpQuarantineRequest.sessionPrepared`；每个文件在 `quarantineAndDelete` 改名之前一律校验**本 lane 专属子目录**（`.sync-player-quarantine/<runId>/lane-<n>/`）为空（只 `lstat`/`ls` 或 `listFiles` 自己的 lane 子目录，不扫描共享隔离根），改名目标路径落在 `<runId>/lane-<n>/<scanId>-<随机标识>`。由于不同 lane 隔离于各自子目录，SFTP 3 路并发不会互相看到兄弟 lane 的在途文件；若批中外部客户端向该 lane 子目录植入未知文件，下一次改名前立即 fail-closed 抛出 `SCAN_QUARANTINE_BLOCKED` 并停派，绝不继续改名。
- **SMB 隔离区清洁判定（jcifs 语义适配）。** `SmbQuarantineOps.verifyClean` 先看 `exists()`：为真要求是目录且递归为空；为假不足以证明缺失（jcifs `exists()` 吞 `UnknownHostException`），须再用共享根 `listFiles(".sync-player-quarantine")` 复核——零匹配返回空数组（不是 `null`），查询抛异常则升级为 `SCAN_QUARANTINE_BLOCKED`。递归清洁检查每层用两次独立枚举（`listFiles()` 与 `list()`）比对名字集合：jcifs `DirFileEntryEnumIteratorBase.next()` 会吞掉后续分页的 `CIFSException` 并静默结束枚举，单次列表不能证明完整；集合不一致或任一枚举失败一律 fail-closed。
- **准备阶段失败＝阶段级 FAILED 且零删除。** 主连接建连失败，或阶段 A 任一 lane 建连/只读隔离区校验、以及子目录创建/lane 复核出现不可恢复码（含 `SCAN_QUARANTINE_BLOCKED`）或 lane 0 准备失败时，阶段 B 不启动，**零次 `rename`/`rm`**（阶段 A 失败时连 `mkdir` 也为零），全部动作计入 `notStarted`，进入通用失败分支发布 FAILED（`remoteDeleteReviewCode` 保留已归并复核码，缺则仅 `SCAN_QUARANTINE_BLOCKED` 透传），写一条**阶段审计**（`DELETE_BOTH` / 空路径 / `FAILED`），交回 `FAILED + 码`。
- **审计批写与取消冲刷。** 逐项审计行（`DELETE_BOTH` / 空路径 / `SUCCESS` 或 `FAILED`）先入 `DeleteAuditBuffer`：满 `DELETE_AUDIT_LOG_FLUSH_THRESHOLD`（64）条即整批 `SyncLogRepository.logAll`，阶段结束再冲刷余量。每批写入包在 `NonCancellable` 里——**已开始的批写在取消下写完**，写完后 `ensureActive()` 重抛挂起的取消（CE-first）；批写的普通失败只记一次安全 WARN、该批丢弃（ADR-027 的 best-effort 语义不变）。取消分支与 Throwable 兜底分支在 `handling(e)` 内**先 `flushAll()` 再构造终态**，已完成动作的审计不因取消丢失。
- **reviewCode 优先级与 `allOk`。** `DeleteRunState.recordReviewCode` 按严重度归并：`REMOTE_DELETE_FAILED`（远端 rename 不确定，隔离区可能留有文件）> `SCAN_QUARANTINE_BLOCKED` > 其它停派码；同级先到先得。早到的认证/隔离错误不能掩盖后来的 rename 不确定性。`allOk = completed == totalActions && reviewCode == null`：`allOk` 才是 `COMPLETED` / `SUCCESS`；全部完成但停派码非空同样判 `PARTIAL_FAILED`。`RunCounts.code`、`SyncOutcome.errorCode` 与页面 `remoteDeleteReviewCode` 取同一停派码；`CancellationException` / `Exception` / `Throwable` 三个异常终态同样统一保留 `DeleteRunState` 已归并的复核码，仅在确实为空时（`Exception`/`Throwable`）才回退 `UNKNOWN`。
- **兄弟 lane 收尾。** 工作体（建连与逐项处理）抛出的 CE 仍取消 worker scope 并重抛。工作体正常结束、**仅兄弟 lane 的 `disconnect()` 抛 CE** 时只记安全 WARN、不取消 worker scope，避免打断仍在 rename→rm 的其它 lane，终态不因此变成 CANCELLED；断开抛 `Error` 或同时有在飞异常时交给 `CleanupBoundary` 合流到外层收尾边界。
- **进度终态。** `beginDelete`/`endDelete` 成对出现在 `processAction` 的 `finally` 两侧，活跃集合必然清空。计数在本轮内单调：`endDelete` 与终态写入都取 `max(已发布, 待发布)`，迟到的 `endDelete` 不回退 `completedFiles`/`stageCompletedFiles`。终态经 `SyncProgressPublisher.finishDelete` 的权威路径写入：锁内直接清空 `activeDeletes` 并置 `isRunning=false`，不经过基线相等合并；下载与删除脏状态并存时两类字段都发布（先删除后下载）。
- **仅路径发布的计数。** `markDeleted` 的调用方不一定有 `beginDelete`/`endDelete`：下载页运行的 DELETE_LOCAL 循环（`SyncEngine.removeMirrorCopies`）只标记路径。只有路径集变脏时，发布器补齐 `completedPaths` 并把 `completedFiles` 抬到本轮已完成路径数（`max(已发布, completedPaths.size)`，只升不降；路径集在 `beginSyncRun` 清空，不累计上一轮）。不抬升的话删除阶段的卡片会停在进入阶段时的计数，直到 `enterDownloadPhase` 才一次性跳变（ADR-050）。`stageCompletedFiles` 不参与同步：DELETE_BOTH → DELETE_LOCAL 交接时 stage 归零而路径集仍含上一阶段。

#### 关系编辑页

浏览目录与测试路径的 launch 各有独立的 `withCleanup`（RELATION_BROWSE disconnect、RELATION_TEST_PATH disconnect），各自的普通失败 UI 写入经 `handling(e)` 处理。

- **列表或建连抛 Error。** 此 Error 进入收尾且断开抛 CE 时，Error 携带该 CE 逃出边界。外层 finally 仍执行状态复位。
- **验证失效。** 浏览入口在边界外捕获最终逃出的 CE，当前请求才清空 `validatedDirectory`，随后重抛。测试路径在最外层 finally 检查请求代次并复位测试状态。
- **状态复位**：保留在最外层 `finally`，旧请求不可覆盖新请求。

上述站点的迁移取舍见 [ADR-031 补记的澄清](../../DECISIONS.md#adr-031-补记的适用范围)。

#### 待执行行的终态（RunKey 运行）

`consumeAndExecute(key: RunKey)` 成功出队并接手后读取待执行行，与入队时的行快照比对（`SyncPendingTaskManager.decode` 按映射后的本机目标路径检查跨类型互斥，同一本机目标出现多个动作即拒绝整批）。身份不符时尝试发布要求复核的 FAILED 回执，发布成功则不调用 `markRunning`、保留待执行行并返回 `task to false`。身份相符后核验确认计划与预览身份，消费计划（覆盖 `toDownload`、`toDelete` 与 `toDeleteBoth`）并核验配置（含每项 `DELETE_BOTH` 的 `matchesRemoval`、`isTrashed == true` 与 `deleteAuthorization != null`）。计划缺失、失效、消费或核验未通过而得到空结果时，选定 FAILED 并要求复核。核验通过后调用 `markRunning`、`runPipeline`。

镜像 `DELETE_LOCAL` 审计按 64 条批量 `logAll`，阶段退出时在 `NonCancellable` 中冲刷余量；日志普通异常只记录诊断，取消仍传播。审计行保留空路径、文件大小及结构化错误对应的文案。读取文案发生普通异常时，保留失败记录并将文案置空，继续处理下一项。进程被强制终止时，尚未满批的最多 63 条记录可能丢失。若终止发生在批次事务提交前，该批最多 64 条记录可能未落库。审计失败不回滚已完成的删除。

`runPipeline` 按「`DELETE_BOTH` → `DELETE_LOCAL` → `DOWNLOAD`」顺序执行统一任务（`DELETE_LOCAL` 与 `DOWNLOAD` 均位于 `SyncDownloadPipeline.executeSyncLocked`，空间预检通过后先执行镜像清理、再转入分卷下载）：
1. **双端删除阶段（`executeDeleteBothPhase`）**：任务含 `toDeleteBoth` 时，在 `SyncConfigurationWrites.mutex` 内先复核 `configuration.isCurrent()`（配置漂移则记 `reviewFailed = true`、`decidedCode = SCAN_INCOMPLETE`，上报整轮 `notStarted` 并短路，不启动执行器或下载管线），再按 `plan.deleteAuthorizationsMap()`、`ConfirmedRemoteDeleteGuard` 与受限本地删除端口 `confirmedBothStoragePort` 调用 `SyncDeleteExecutor.executeDeleteRunLocked`。
2. **短路守卫**：`DELETE_BOTH` 阶段仅当返回 `SyncRunOutcome.SUCCESS` 且任务仍有 `toDelete`/`toDownload` 时，才以 `priorDoneCount = deleteOutcome.counts.done` 进入 `SyncDownloadPipeline.executeSyncLocked`（先执行 `DELETE_LOCAL` 镜像清理并保留完整远端快照、目标版本与本地版本校验及 fail-closed 语义，再进入 `DOWNLOAD`）；若 `DELETE_BOTH` 失败、部分失败、触发 uncertain/blocked 熔断或配置漂移，立即保守停派，**绝不进入下载管线**；仅 `DELETE_BOTH` 且全量成功时直接跳过下载管线返回 `true`。
3. **三类动作计数归并（`combineDeleteBothCounts`）**：仅 `DELETE_BOTH` 直接透传执行器计数；全量成功转入下一阶段前暂记 `done = deleteCounts.done`、`notStarted = followUpDownloads + followUpMirrors`，再由 `SyncDownloadPipeline` 叠加 `priorDoneCount` 产出最终整轮 `RunCounts`（下载/预检/致命失败时同样计入 `priorDoneCount`、已完成的 `DELETE_LOCAL` 以及已尝试下载的失败与不确定项，并与下载阶段的相位、快照一起按同一映射 `decidedOutcome` 归 `PARTIAL_FAILED` 或 `FAILED`）；取消时未开始动作全记 `notStarted`；阶段内至少尝试 1 项后失败/熔断短路时，后续 `DELETE_LOCAL` 计入 `held`（`deleteCounts.held + followUpMirrors`）、后续 `DOWNLOAD` 计入 `notStarted`（`deleteCounts.notStarted + followUpDownloads`）；阶段前失败（阶段 A 受阻/建连失败，零动作尝试）整轮全记 `notStarted = task.actionCount` 并保留错误码。
4. **世代清扫**：管线正常交回 `Boolean` 时记录该结果与已交付的计数，随后尝试已配置的世代清扫。清扫抛 CE 则重抛，普通失败尝试安全 WARN，日志正常返回后交回管线结果。

计划复核失败与 `runPipeline` 正常交回结果时先调用 `finalizeDecidedRun`。finalize 成功返回 true，CE 直接重抛。普通结清异常先尝试 WARN，日志正常结束才调用 `cancelCleanup`，回退正常返回则 helper 返回 false。RunKey 路径忽略该布尔值，按原定结果尝试发布回执，发布成功才交回 `task to false` 或 `task to success`。管线交回 `success` 且 `done` 等于动作数时 `outcome` 为 `SUCCESS`，否则 `failed + uncertain + held > 0` 或 `done > 0` 时为 `PARTIAL_FAILED`，其余为 `FAILED`（统一映射 `decidedOutcome`）。正常管线回执在 `exit.reviewFailed`（含进入双端删除阶段前的配置漂移）、`done` 为零且 `code` 为 `STORAGE_UNAVAILABLE`，或 `done` 为零、没有删除项（`!task.hasDestructiveActions`）且 `code` 为 `SCAN_INCOMPLETE` 时要求复核。

执行体的 CE 和普通 Exception 进入各自处理器。若本 RunKey 仍持有运行中的进度帧（例如 `DELETE_BOTH` 成功后进入下载管线预检前/预检中抛 CE 或普通异常），两处理器先调用 `progressPublisher.finishClaimedRun` 按 `CANCELLED` 或 `decidedOutcome` 对应的相位终结该帧（`isRunning = false`、保留已完成计数与路径），随后调用 `cancelCleanup`（在窄 NonCancellable 内先尝试 `markCancelled`、再尝试 `deleteByRelationId`，每项分别捕获 DAO 的 Exception 含 CE），并尽力补写该终态的 `lastSync` 快照。CE 分支发布 `CANCELLED`；普通 Exception 分支取 `SyncException.code` 或 `UNKNOWN`，按 `decidedOutcome` 发布 `PARTIAL_FAILED` 或 `FAILED`。只有回执构造与发布均正常结束才重抛原异常。这两个处理器自身逃出的异常越过兄弟 catch。

已接手 key 的执行体（含出队后的准备）、上述处理器、结清或回执交付逃出 Error 时，引擎在原 storageOperationMutex 内依次尝试本 key 的回执、本轮进度终态和行清理。已有匹配回执则保留，缺失时补发的回执一律要求复核。补发的结果依序取：RunKey 取消处理器已接收 CE 时取 CANCELLED；已判定复核失败或下载管线已正常交回 Boolean 时沿用该业务结果、完整计数与原 code；其余已进入普通异常处理器时沿用该处理器的 outcome 与 code。以上均未定时取 FAILED，沿用最近交付的 counts，缺码才取 UNKNOWN；尚无计数回调时 notStarted 为本轮动作数。管线在 finally 交付计数而未交回 Boolean 时，计数本身不决定整轮结果。匹配回执的观察者按 reviewRequired 进入 ReviewRequired，否则以 receipt.counts（含 code）构造 Finished。

执行体已退出、runningKey 仍匹配完整 key、本次确已发布运行中帧时，在进度发布器锁内检查当前帧仍属本轮、relationId 相符且 isRunning 为 true，才沿终态 flush 从该帧发布 FAILED 并置 isRunning=false。已有终态与其他运行的帧保留。行快照已核对相符且此前结清或回退尚未返回时，紧急分支至多追加一次 cancelCleanup；未知归属或身份不符时保留现有行。已返回的回退可能因 DAO 故障留下残行。

三步分别尽力执行，一步抛 CE、普通异常或 Error 仍尝试下一步。进入紧急分支的 Error 以同一对象离开 consumeAndExecute(key)。三步及紧急收尾兜底逸出的次生失败按发生顺序尽力挂入该 Error 的 suppressed。引擎在原锁内清除 runningKey，再尝试一次解锁。此时解锁若抛 CE、普通异常或 Error，按同一规则最后挂接，原 Error 仍交回调用方。每次挂接都跳过自抑制，挂接失败即放弃该条诊断。这里不追加日志。已发布的进度、快照和回执可分别观察。

未进入紧急分支时沿用原锁的出口规则。解锁成功则返回原结果或传播在飞的异常（含 CE），解锁失败则传播解锁抛出的对象。解锁若已将许可交给等待者，而调度器未执行也未保留其恢复任务，该等待者和后续取锁操作可能一直停滞。引擎不重试解锁或代为恢复等待者。

本次 key 出队后不可重放，行清理不复位为 PENDING。破坏性行须凭 RunKey 执行，用户需重新扫描确认。生产服务只接 RunKey 执行入口。legacy relation-only drain 没有回执发布调用；它先记录本次 task 与 success，收到 finalizeDecidedRun 返回的 false 即停止循环并交回已记录的结果。

### 重试白名单
仅瞬态码重试：`{TIMEOUT, CONNECTION_REFUSED, UNKNOWN_HOST, NETWORK_UNAVAILABLE, DOWNLOAD_FAILED, UNKNOWN, STORAGE_IO_TRANSIENT, KEY_UNAVAILABLE}`（后两码为外部 SD v2 新增；重试 ≤3 次、1s/2s 退避）。终态码（AUTH/ACCESS/PATH_NOT_FOUND/SPACE/FINALIZE/STORAGE_UNAVAILABLE/`SCAN_INCOMPLETE`/…）立即抛出，不进重试白名单。

建连异常的出口选择见[适配器的半建连](#适配器的半建连)。表中「其他 Exception」在清理返回且判活通过后，按协议分别处理。
SFTP 的 `findSyncException` 从握手对象起沿 cause 链最多查 16 个节点。命中首个 `SyncException` 时，建连出口原样重抛该实例，
保留原码，包括 sshj 包装的信任库读取失败 `ACCESS_DENIED` 和写入失败 `STORAGE_ERROR`。查找落空才重新分类。本地主机密钥拒绝（见下文）、认证及 SFTP 状态按原规则优先处理。`TransportException` 的直接 cause 为 `SocketTimeoutException` 或 `UnknownHostException` 时均取 `TIMEOUT`，裸 `UnknownHostException` 仍取 `UNKNOWN_HOST`，裸 `ConnectException` 取 `CONNECTION_REFUSED`。仅当 `SSHClient.connect()` 自身抛错且客户端可确认尚未解析出服务端 identification 时，才对无明确断开原因（`UNKNOWN` 或 `null`）的外层 `TransportException` 启用 S13。失败时读取本次 sshj 0.41.2 的 `Transport.getServerVersion()`，返回 `null` 或该 getter 抛 `StringIndexOutOfBoundsException` 表示尚未解析，正常返回字符串（包括空串）表示已解析。探测遇取消立即传播，其他普通异常使阶段不可判定，不启用 S13。启用后以下任一形状取 `CONNECTION_REFUSED / CONNECT`。① identification EOF，直接 cause 为同样无明确断开原因且无 cause 的 `TransportException`，并且本次输入流确实读到 EOF。② 复位形状，直接 cause 为 `SocketException`（含子类，允许其下有 errno cause）。不按异常消息分类。S13 未启用或判据落空时沿用原规则，原规则也无匹配才取 `UNKNOWN`。完整超长 identification 的解析失败、TCP 建连时的裸 `SocketException` 本类，以及已解析 identification 后即断导致的首轮 KEX 写失败、读线程 EOF 或复位，在无其他匹配时均取 `UNKNOWN / CONNECT`。`SSHClient.connect()` 返回后的 `authPassword()`、`newSFTPClient()` 和已发布会话的浏览、下载、存在性探测均不启用 S13。此时 `TransportImpl.write()` 的同形复位在无其他匹配时取 `UNKNOWN`，其中下载将该传输失败归为 `DOWNLOAD_FAILED / DOWNLOAD`。
SMB 的 `classifySmbException` 从握手对象起沿 cause 链最多查 16 个节点，取首个匹配的异常类型或 NT 状态码对应的错误码。
没有匹配时，仅当最外层对象是 `SmbException` 才匹配其英文短语，仍无匹配则取 `UNKNOWN`。
建连出口据此新建 `SyncException`，不取回内层实例。例如普通 `IOException` 仅包装一个无 cause 的 `SyncException` 时得到 `UNKNOWN`。SFTP 建连时本地校验器拒绝密钥且 cause 链含 `TransportException(HOST_KEY_NOT_VERIFIABLE)` 才映射 `HOST_KEY_MISMATCH`（仅当拒绝来自已记录密钥的比较；资格失效的回调按原规则分类，取 `UNKNOWN`，不构成密钥变更证据）；仅有该断开原因而无本地拒绝证据时按原规则分类，不能推断密钥变更。`HOST_KEY_MISMATCH` 不进重试白名单。SFTP 的 stat、open、read 同样按 SSHJ 状态分类。路径或权限错误映射 PATH_NOT_FOUND / ACCESS_DENIED 并立即结束该文件，连接丢失映射 NETWORK_UNAVAILABLE。

### 外部 SD v2 · 卷路由（任务包 B）
- 每轮同步在 `storageOperationMutex` 内对默认写入卷做**一次快照**；existing 行按自身 `volumeId` 选目标（切换默认卷只影响新文件）。
- 新行占位 `storageState=PENDING`（Provider 不公开未提交行）；DB 提交走 CAS `updateSyncStorageMetadata(expectedOldGeneration, …)`，**0 行受影响即失败**（不复活并发删除行），成功才置 READY。
- 空间按卷分组预检（`checkSpaceByVolume`）+ 按卷预约账本（`VolumeSpaceReservation`，Long 饱和不溢出）+ 每 attempt 复检（E9）。
- 整卷 offline 停派：action 以 `STORAGE_UNAVAILABLE` 失败后，同卷剩余 action 不再派发（跳过、不重试）。
- 写并发 lane：外部卷 1、内部卷 3（按卷分组顺序执行）。
- E8 卷探针：卷不可用对应 IO_ERROR，缺卡绝不用于推导本地删除。扫描失败的处理见[扫描器接线](#扫描器接线)。
- **卷就绪门**：端口入口先 `ensureVolumesConfigured()`（冷启动恢复登记 + 失败 10s 节流重试，共享
  任务不随等待者取消）；缺卡/恢复失败 → `STORAGE_UNAVAILABLE`，默认卷选择保留、不回落内部卷。
- 扫描探针：`VideoItemDao.getStorageByIds` 批量（`IN (:ids)`，每批 900）只取存储列，不逐行回读。

### 配置写门（`SyncConfigurationGate`）
- 契约定义在 `domain.sync.SyncConfigurationGate`（`mutex` / `revision` / `write {}`，纯契约，仅依赖 `Mutex`）；实现为引擎侧的
  `SyncConfigurationWrites`（`sync/ConfirmedMirrorPlan.kt`），经 DI 绑定——写方与引擎共用**同一个进程级实例**。
- 写方（源 / 关系的保存与删除、卷登记与移除）先经 `gate.write {}` 再拿各自仓库锁；写完成——**含失败 / 取消**——后推进
  `revision`。读方（同步运行、移除根读取）在 `gate.mutex` 下读配置并记下当时的 `revision`；之后复核
  `isCurrent()` 时若 `revision` 已变，则重跑校验（`ConfirmedMirrorPlan.revalidate`）——捕获的配置仍与现状一致则本轮**继续**，
  校验失败（校验抛异常按失败处理，`CancellationException` 照常传播）才放弃本轮。
- **例外：双端删除阶段整段持锁。** `SyncEngine.executeDeleteBothPhase`（`DELETE_BOTH`，破坏性操作）在进入前仍先取得
  `gate.mutex` 并持锁覆盖 `configuration.isCurrent()` 复核、逐项守卫与 `executeDeleteRunLocked` 整段执行；
  单次 revision 读取覆盖不了「复核通过 → 远端 rename/rm 提交」这段窗口，期间关系改指新根或 SFTP 主机指纹被清除后
  走新一轮 TOFU 时，已连旧根的 lane 仍会继续删除（见 [ADR-040](../../DECISIONS.md#adr-040-破坏性删除整轮持有配置写互斥与会话级隔离区校验的适用条件) 与 [ADR-045](../../DECISIONS.md#adr-045-阶段-3同步与双端删除统一执行编排)）。双端删除全量成功释放锁后，后续下载阶段继续按 ADR-017 分段持锁。

## 性能（删除与扫描提速）

三阶段的改动都以「减少远端往返次数」为主，本地写入只做批次化收敛：

1. **删除隔离区会话化 + 审计批量化（ADR-042）**：每批只在阶段 A 做一次隔离区准备（`prepareDeleteQuarantineSession`，O(1) 次 list），逐文件只剩本 lane 子目录的空目录校验（`requireEmptyDeleteQuarantine`）+ rename + delete；删除审计行由逐文件一次 Room 写入改为满 64 条或阶段末 `logAll`。
2. **并发度按协议区分（ADR-042）**：SFTP 3 lane 并行远端删除；SMB 因树连接不可证明、共享隔离区会互相误判 `SCAN_QUARANTINE_BLOCKED`，固定单 lane。
3. **扫描合并（阶段 2）**：一次远端枚举同时产出 `DOWNLOAD` / `DELETE_LOCAL` / `DELETE_BOTH` 三类计划，省掉删除前再枚举一遍；E8 失败时三类计划一并清空。
4. **单 RunKey 编排（ADR-045）**：删除阶段与下载管线在同一 RunKey 下交接，不再重复建连、重复扫描。

预期：远端 RTT 主导的场景（高延迟 SMB/SFTP）删除耗时随文件数线性下降——SFTP 获得约 1/3 的并发收益，SMB 与串行基本持平但省去批次级的逐文件空目录检查；本地 DB 写入从 O(n) 次降到 O(n/64)。

真机粗验：同一关系下准备约 200 个小文件，记录「删除」阶段耗时（进度页阶段计时或同步日志），SFTP 关系应明显下降，SMB 关系应持平或略降；对比时保持服务器与网络条件一致。

## DryRunResult

`DryRunResult(toDownload, toDelete, error: SyncException?, toDeleteBoth)` 携带三组互斥计划与可选的结构化错误，供预览页按错误码显示。`PendingSyncTask` 同样带 `toDeleteBoth`，`SyncPendingTaskManager` 以 `actionGroup` 0/1/2 分别持久化下载、本地删除与双端删除；`consumePendingTaskLocked` 对含 `toDelete`/`toDeleteBoth` 的待执行行拒绝 legacy 消费（删除只走确认计划）；`SyncEngine.setPendingTask` 在 `key == null` 且任务含任何删除动作时抛 `SyncException(SCAN_INCOMPLETE, SCAN)`。失败计划的交付见[扫描器接线](#扫描器接线)。

## Known Residual Risks（accepted, personal-use）

1. `isNotFound()` 仅按类型（`FileNotFoundException`）。provider 用普通 `IOException` 文本信号 not-found 时会被当真实失败（DB 行保留）——保守，绝不误删。
2. `classifySmbException` 从最外层起沿 cause 链最多查 16 个节点，首个匹配的异常类型或 NT 状态决定错误码。`SmbAuthException` 与登录失败状态取 `AUTHENTICATION_FAILED`，拒绝访问与路径不存在类状态分别取 `ACCESS_DENIED`、`PATH_NOT_FOUND`，`ConnectionTimeoutException` 与 `SocketTimeoutException` 取 `TIMEOUT`，`UnknownHostException` 取 `UNKNOWN_HOST`，`ConnectException` 取 `CONNECTION_REFUSED`。遍历落空且最外层为 `SmbException` 时，先按其小写消息中的旧英文状态短语依次判断路径不存在（`bad network name`、`no such file`、`not found`）、拒绝访问（`access denied`、`access is denied`）、登录失败（`logon failure`）。旧短语也未命中才检查 S13。此时须同时满足外层与内层条件才按 NEGOTIATE 断开取 `CONNECTION_REFUSED`。最外层消息转小写后须以 `failed to connect:` 开头（jcifs-ng 2.1.10 `SmbTransportImpl.ensureConnected()` 包装），直接 cause 须为 `jcifs.util.transport.TransportException`，其直接 cause 须为以下两者之一。① 恰为 `java.io.IOException` 本类且消息等于 `negotiatePeek()` 的 EOF 常量 `"transport closed in negotiate"`。② 恰为 `java.net.SocketException` 本类且消息含 `reset`（忽略大小写）。非法净荷长度的裸 `IOException`、`SMBProtocolDecodingException`、`CIFSException`、`SmbException`、`SocketException` 子类、无复位字样的本类 socket 失败、其他内层类型、需再穿过包装才找到的证据、树连接的 `Failed to connect to server` 包装及无 cause 的包装均不足以触发 S13。只有类型、NT 状态、最外层旧状态短语和 S13 全部未命中才取 `UNKNOWN`（建连为 `UNKNOWN / CONNECT`，下载将该结果转为 `DOWNLOAD_FAILED / DOWNLOAD`）。
3. 源与凭据两次持久化（Room + EncryptedSharedPreferences + 文件系统）非事务：以「先 DB 后 prefs + 修订 UUID + 读取对账」收敛——中断后果为 fail-closed 的「凭据缺失」结构化错误（用户重新输入），不会错配；`known_hosts` 写入 tmp + fsync + rename，崩溃最多丢失本次新增条目（重连再 TOFU）。
4. 服务器端版本化清单及内容摘要待实现。若对象被相同大小、同秒 mtime 的内容替换，现有指纹无法区分，SMB/SFTP 也未提供原子条件删除。
5. 大文件断点续传待实现。SFTP 下载重试从偏移零开始。
6. `SyncService` 返回 `START_NOT_STICKY`（防 dataSync 预算受限窗口的崩溃循环）：进程死亡后**不自动续跑**——`pending_sync_action` 行虽持久化但无启动恢复入口，需用户重新扫描触发。
7. 终态快照陈旧或历史缺行时，按进度回退的预览可能读不到本轮错误码。RunKey 收尾再次分配失败或 DAO 失败时，页面仍可能等不到回执、进度可能停在上一帧、待执行行可能残留。挂起的 DAO 可推迟停服，suppressed 诊断可能无人读取。各阶段的可观察结果见[扫描器接线](#扫描器接线)、[下载 lane 与入口终态](#下载-lane-与入口终态)、[收尾断开规则](#收尾断开规则)的删除执行器段及[待执行行的终态](#待执行行的终态runkey-运行)。
8. 非 445 端口下浏览 SMB 根路径 `/`（`listDirectories("/")` → `listShares()`）受 jcifs-ng 2.1.10 DCERPC `doMsrpcShareEnum`（`ncacn_np` / `DcerpcPipeHandle` 丢弃 URL 端口连回 445）会连到错误端口。应用在创建根枚举对象之前拦截有效端口非 445 的请求，返回 `UNKNOWN / BROWSE`，不会采用其他端口的共享表；需直接输入共享名浏览，探测（根/共享）、共享目录浏览、扫描、下载与删除全链路均保留自定义端口。
