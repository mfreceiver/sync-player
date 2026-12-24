# Storage, ContentProvider & Security

> 本文档是 Sync Player 存储与安全约束的权威来源。`AGENTS.md` 仅引用本文。

## Storage Layout

**双卷**（外部 SD v2）。每行的 `volumeId`/`storageFormat` 决定落盘布局，sync 侧只经
`SyncStoragePort` 端口访问，不直接拼路径：

```
filesDir/
├── userdata/                 ← 内部卷（PLAIN 明文，MediaFileStore 管辖）
│   ├── 0/1/2/…               ← 数字桶目录（MediaPaths.mediaRelPath: "<id/1000>/<id>"）
│   └── thumbs/               ← 缩略图（"thumbs/<id>"；写入时先落 "thumbs/<id>.tmp" 再原子 rename）
└── debug-logs/               ← 调试日志（StoragePaths）

databases/
└── sync-player.db            ← Room（Context.getDatabasePath）

<externalFilesDir>/userdata-v2/<datasetId>/   ← 已登记外部卷（CTR_V2 加密，FileVolume）
├── 0/1/2/…/<id>.<generation>.enc             ← 正文（MediaPaths.externalMediaRelPath）
└── thumbs/<id>.<generation>.enc              ← 缩略图（GCM）
```

- `MediaFileStore`（`storage/MediaFileStore.kt`）是存储 facade：下载 sink / 文件解析 /
  缩略图 / 删除 / 空间 / 孤儿清扫。所有相对路径仅由 Long id / datasetId / generation 派生，
  无用户输入参与路径拼接。
  缩略图写入入口是 `writeThumb(id, bytes)` / `writeThumb(ref, bytes)`，两个入口共用同一段落盘实现（rename 未发生同样算写失败：
  既有 final 不变，尽力删 tmp 后抛 `IOException`）：
  `CryptoScheme.THUMB_MAX_PLAIN` 大小上限校验（按明文计）+ tmp→rename 两阶段写只在这里（by-id 的 final 就是 `thumbs/<id>`，
  打开 / 写入失败时既有 final 不变）。行→ref 的路由不在这个 facade 里，在调用方（两个 metadata extractor 的
  `writeThumbRouted`），完整路由只有两种会写：外部卷行且 `CTR_V2` + iv + generation 齐全 ⇒ 按已提交 ref 走
  by-ref 重载；确切的 internal + PLAIN 行 ⇒ 走 by-id（落内部明文路径）。其余一律不写、只记安全日志，绝不回退到
  by-id：行读不到（`ROW_UNREADABLE`）、行不存在（`ROW_MISSING`）、外部卷行元数据不全（`METADATA_INCOMPLETE`）、
  其他卷 / 格式组合——未知卷 ID、内部卷但非 PLAIN（`ROUTE_MISMATCH`）（fail-closed 三态，见 `DECISIONS.md`
  ADR-030）。两种写入抛出的异常不同：by-id 把 store 的 `IOException` 原样抛出；by-ref 经 store 的 `storageIo`
  包装上抛 `StorageAccessFailure(IO_TRANSIENT)`，cause 就是 store 抛出的那个 `IOException`（权限 / 空间不足的
  IOException 另分类为 `SyncException` 的 `ACCESS_DENIED` / `INSUFFICIENT_SPACE`，卷缺失为
  `StorageAccessFailure(VOLUME_UNAVAILABLE)`）。写失败的后果由调用方决定：视频的缩略图 pass 独立于元数据提取，
  写失败只记安全日志、元数据照常提交（非致命 miss）；图片的缩略图写入在同一个提取保护区内，写失败按提取失败
  处理——记安全日志并原样返回实体，宽高 / 拍摄时间不提交（早退不触 DB，既有列值保留）。`CancellationException`
  原样传播。sync 侧经 `SyncStoragePort.writeThumb` 纯转发触达，
  端口不做捕获 / 翻译。
- 图片提取的 pass 顺序（`ImageMetadataExtractor.extractAndSave`，ADR-051）：bounds → EXIF（拍摄时间 + 显示
  方向）→ 缩略图。缩略图按 EXIF 方向转正后落盘，DB 提交的是**显示宽高**（方向 5–8 时宽高互换）；查看页的转正
  由解码层独立完成，两者不共享代码。EXIF 读取失败（null 流 / OOM / 异常）**不早退**：缩略图仍按原像素落盘，
  失败在缩略图之后收敛为提取失败（既有列值保留）。已知缺口：HEIC 的方向由容器层给出、不在 JPEG EXIF 段，
  当前读不到（按原像素落盘）。已入库的行不会因本修复被自动重做——「重建元数据」只收 `width == null` 的行。
- `datasetId` 为 Room 单行随机值（`StorageDatasetEntity`，DatabaseModule callback +
  `StorageBootstrap` 初始化）；外部卷内容密钥 = `CryptoScheme.deriveContentKey(masterKey, generation)`，
  MasterKey 仅在首次访问加密卷时惰性初始化（`Provider` 注入，密钥故障不阻塞应用启动）。
- 外部卷以 `MediaVolumeRegistry`（`storage/MediaVolumeRegistry.kt`，同文件声明 `VolumeResolver` 契约与
  `ExternalCandidate` / `VolumeMeta`；`storage/volume/` 只剩 `FileVolume` / `MediaVolume` 两个叶子类型）登记
  （uuid → `FileVolume`），登记 uuid 集合与默认写入卷持久化于 `UserPreferencesRepository`（DataStore）。
- 历史版本（v12–v13）的 SAF 外部卷与 AEAD 静态加密已在 DB v4 退役。

### 下载两阶段提交（崩溃安全，与加密无关，历史沿用）

1. 下载写入 `"<id>.tmp"`；`LengthVerifyingOutputStream` 在 close 时校验写入字节数
   == 预期长度，不等抛 `IOException`。
2. `finalize(attempt)` 原子 rename 为 final。结果未确认时，`probePendingTmp` 返回
   PRESENT（清理 tmp）、ABSENT（清理本次尝试的 final）或 UNKNOWN（保留磁盘上的候选 final）。
   外部卷每次尝试独占 generation，因此 ABSENT 与 UNKNOWN 均保留旧 READY 行及其文件。
   新建占位行在失败时清除。内部卷复用 final 路径，ABSENT 与 UNKNOWN 时清除索引行。
3. `verifyReadable(attempt)` 在 finalize 后检查文件存在且长度一致，失败进入回滚。
   通过检查后由 Room CAS 提交存储列，将本次副本置为 READY。

### 清扫

- **generation 清扫**（`sync/StaleGenerationSweeper`，每轮同步末尾在 `storageOperationMutex`
  内执行）：CAS 换 generation 后旧正文/缩略图不再被任何行引用，清扫只扫**已登记外部卷**的
  `userdata-v2/<datasetId>/`，按 `<id>.<generation>.enc` 回查 DB 行——行仍指向该 generation、
  行格式非 CTR_V2/PLAIN、或卷根/目录属性与预期不符 → **保留**；DB 查询/目录列举失败、条目
  超过 100,000 → **整卷跳过**；回收中断下载遗留的未引用 `.tmp`（仅删不匹配任何 DB 行
  final 名的 tmp，在途下载保留）；每删一个前复核卷根与目录均为真实目录
  （`NOFOLLOW_LINKS`）。
- **存储管理**：每个已登记卷显示可用/总容量、容量使用比例、默认位置和加密状态。媒体占用及文件数按 `ready_media` 的卷统计，不包含缩略图或临时文件；查询失败显示未知。卷列表查询失败时显示容量不可用、清除旧卡片和待确认的解除登记，并禁用重置。默认卷不可用时不以内部空间冒充。重置与解除登记分别确认。
- **重置存储**（存储管理页，外部 SD v2）：`SyncStoragePort.removeOwned(volumeId, datasetId)`
  返回 `OwnedRemovalResult`——`Complete` / `VolumeUnavailable` / `DatasetMissing` / `Partial`；
  **只有所有持有数据的卷都 `Complete`** 才在单个 Room 事务（`clearMediaForStorageReset`）
  中清空三张业务表，任一卷非 Complete（含 dataset 行缺失、卷枚举读失败）→ **拒绝全库 reset**
  （fail-closed，避免误判"外部卡数据不存在"）。递归删除**不跟随目录符号链接**
  （`FileVolume.listOwned` / `MediaFileStore.isRealDirectory` 以 `NOFOLLOW_LINKS` 校验，
  非真实目录计失败）；`deleted` 只计文件。
- **默认写入卷 / 外部卡登记**（外部 SD v2，任务包 B）：默认卷与已登记外部卡 UUID 持久化于
  `UserPreferencesRepository`（DataStore）；登记/注销为设置页显式用户操作（`listExternalCandidates()`
  枚举多卡候选并提供脱敏且消重编号的显示标签，绝不暴露路径/UUID/控制字符；`registerExternalVolume`
  通过写/读/改名/删能力探测才登记成功，重激活已持久化默认卷时同步恢复运行时默认目标并清除重试退避）；
  注销经确认框两步确认，支持对列表中离线/拔出的已登记卡执行注销；**缺卡时保留已登记 UUID 与默认卷选择，
  不回落内部卷**（D1：用户插入的卡可能只是暂时拔出，回落会让新文件静默写到错误卷）。
- **卷就绪门**（`storage/VolumeReadiness`，`SyncStoragePort.ensureVolumesConfigured`）：应用启动
  `initStorage` 触发 `restoreVolumesAtStartup()`；端口入口按卷调用同一共享恢复任务
  （`SupervisorJob` 作用域，等待者取消不影响他人），后台恢复失败后至少间隔 10s 才重试，但设置页显式
  刷新（`listVolumes()`）跳过 10s 退避并列出已持久化的离线外部卷；首次恢复尝试结束后门在 `finally`
  中开放（仅表示"已尝试"，各卷仍须复核可达性）。`MediaContentProvider` 首开最多等待 5s，超时返回脱敏
  `FileNotFoundException`。恢复失败/缺卡的卷仍按 `STORAGE_UNAVAILABLE` / `IO_ERROR` fail-closed，
  **绝不回落内部卷**。

## Room v6

- `AppDatabase` 使用 v6 破坏性基线，`fallbackToDestructiveMigration(dropAllTables = true)`
  重建表，首次打开补种 `storage_dataset`。云备份与换机规则均排除数据库。
- 浏览列表、搜索、列表计数及 Provider 以 `ready_media` 为读取入口。该视图仅包含
  `video_item.storageState = 'READY'` 的行。同步、CAS 与清理仍可通过底表定位 PENDING 行。
  `parentPath` 索引用于直属目录查询。
- `video_item.mediaType` 是文本列，约定值为 VIDEO、IMAGE、OTHER、UNKNOWN。实体默认按 `fileName` 分类，SQL 列默认 UNKNOWN。扫描将接纳项的类别写入 `scan_entry.mediaKind`，新建下载占位时按文件名生成 `video_item.mediaType`。两处使用与浏览侧相同的 `MediaKind.fromFileName` 扩展名清单。平铺 DAO 按 `relativePath`、`id` 返回候选。浏览侧直接用落库值筛选或汇总的查询共四条，分三类：
  1. `getFlatItemsFiltered` 的媒体条件按落库 VIDEO / IMAGE 取行；播放条件通过左联检查未播放状态；星级条件按 OFF、EQ、GT、LT 及阈值处理。入口实参启用的条件取交集。例如，只启用媒体条件时，落库 OTHER 的 `legacy.jpg` 被排除，落库 VIDEO 的 `sidecar.nfo` 可通过。
  2. `getRecursiveFolderStats` 按落库 VIDEO 和 IMAGE 分别计数；总文件数与总字节数覆盖查询
     路径内的全部 READY 行。
  3. `getChildVideoStats` 与 `getDescendantVideoStats` 分别查直接子目录内的行和路径范围内任意深度的行。两条查询均限定落库 VIDEO / IMAGE。前者投影直属统计所需的播放、完成和回收站字段；后者按文件名 NOCASE、路径 BINARY、ID 升序返回拼图候选。视频后缀行的落库类型跨过此闸门时，所在查询的候选集可随之变化。

  `getDescendantFilterStats` 按与拼图查询相同的路径条件取各类型的 READY 行，返回文件名、播放事实、星级及落库类型。落库类型在这里仅作投影。已有行的存储提交与元数据提取按列更新，保留原类型。测试使用注入的错型行，现有用户库的存量分布待设备取证。文件接纳、N、直属统计对显隐的影响、拼图取材和排序去重见 [Browse 排序约定](conventions.md#browse-排序约定浏览排序)。
- `video_item.syncRelationId` 可空，删除关系由 SET NULL 解除绑定并保留本地副本、星级与播放记录。
  `pending_sync_action.relationId` 与 `scan.relationId` 随关系 CASCADE，`scan_entry.scanId`
  随扫描 CASCADE。同步终态存结构化状态、错误码和失败数量。
- 每轮远端扫描写入一行 `scan`，以事务分批写入 `scan_entry`，条目以扫描 ID 和远端相对路径
  定位。完整枚举后置 COMPLETE，只有该状态能读取快照生成计划。FAILED、未完成和已清理的
  快照读取均失败。清理保留最近的终态扫描与当前进程在途扫描，回收前一次进程中断留下的 OPEN 行。
- v6.x/v7 演进路线包括将 source、relation、media、binding、local_copy、dataset 的职责落实到
  独立实体，显式迁移并校验现有媒体 ID、用户状态、加密世代和 READY/PENDING 状态。

## ContentProvider

`MediaContentProvider`（`ContentProvider`，**不是** DocumentsProvider）向 ExoPlayer / Coil /
MediaMetadataRetriever / 分享接收方暴露本地媒体与缩略图：

- 内部卷（PLAIN）：`ParcelFileDescriptor.open(file, MODE_READ_ONLY)`；外部卷（CTR_V2）：
  `openProxyFileDescriptor` + `DecryptingFdCallback`（按 `contentKey(ref)` 流式解密，不落明文）。
- 缩略图：冷进程先等待卷就绪门（≤5s），就绪后再获取管道写入槽位，避免冷启动排队打穿槽位；
  `readThumbBytes` 在分配前校验磁盘声明长度 ∈ (0, 4 MiB]，短读/读取期间增长视为损坏返回 null
  （不 OOM）；管道写入线程池上限 8，槽位等待上限 2s（`THUMB_SLOT_WAIT_MS`），超时前无法取得槽位则在
  读取前即失败。
- Provider 查询 `ready_media`，数据库查询与阻塞文件操作在注入的 `@IoDispatcher` 上执行。
- `openFile` 将内部异常映射为使用资源文案的 `FileNotFoundException`。`getType` 和 `query` 遇到
  内部异常分别返回 null 与空 Cursor。错误响应不包含 URI、id、路径或底层异常文案。
  `CancellationException` 单独传播。
- 分享用 3 段 URI `content://…/media/<id>/<fileName>`（`MediaUris.mediaUri(id, fileName)`），
  兼容只看 URI 末段的收件方；`idOf` 对两段/三段 URI 均取第 2 段为 id。 分享前逐项检查 READY 并通过 Provider 打开只读描述符，任一项不可用则整批失败；
  此检查是瞬时的，分享后文件或卷仍可能发生变化。单项使用 ACTION_SEND，多项使用 ACTION_SEND_MULTIPLE，
  ClipData 包含全部 URI，只授予临时读取权限；Provider 与分享 Intent 共用按扩展名（不区分大小写）的具体 MIME 映射，
  例如 MP4 为 `video/mp4`、MKV 为 `video/x-matroska`，HEIC 与 HEIF 分别为 `image/heic` 和 `image/heif`；
  未知类型为 `application/octet-stream`。多项 MIME 相同则保留具体类型，同属一个主类型则使用 `主类型/*`，
  混合主类型则使用 `*/*`。
- 外部媒体的代理描述符共享一个 Provider 回调线程：慢或阻塞的加密卡读取会排队并拖慢其他代理读取，
  预检仅验证能打开描述符，不保证后续读取不阻塞。

## Security

### App Lock
- 生物识别（BIOMETRIC_WEAK），后台切换自动锁定。
- `AppLockManager` 进程生命周期观察者。
- 应用窗口允许截屏和录屏。应用锁继续控制业务页面是否显示，已解锁的内容可能被系统捕获。

### SSH Host Key
- **TOFU (Trust On First Use)** 验证（`known_hosts.properties`，mismatch fail-closed）。
- `SyncPlayerHostKeyVerifier`（fail-closed）：每次 `verify` 重新加载；文件不存在 → 空库（允许首次
  连接）；**读取失败、0 字节、键/值格式非法 → `SyncException(ACCESS_DENIED, CONNECT)`，不首次
  信任、不覆盖既有库**（避免解析失败 + 重检丢条目导致丢失已有主机绑定）；写入走 tmp + `fd.sync()`
  + rename，写回失败抛 `SyncException(STORAGE_ERROR, CONNECT)`，重新信任删到最后一条记录时整文件
  删除失败同码。读取失败与写删失败因此可区分，两者都保持 fail-closed。
- 密钥不匹配仍拒绝且保留旧信任，分类为 `HOST_KEY_MISMATCH` 且不重试。数据源编辑页经确认后可对卡片所示主机和端口显式重新信任，清除影响该主机和端口的所有 SFTP 数据源；下次连接再次 TOFU。清除与保存、删除共用配置写锁，信任库 I/O 在注入的 I/O dispatcher 执行；信任库在 TOFU 同一锁内比较完整确认记录并返回 `HostFingerprintForgetResult`：仅相等时清除（`CLEARED`），已有替代指纹（`REPLACED`）或记录已移除（`ALREADY_REMOVED`）时不清除；三种结果都刷新信任库变更信号。重新信任的结果按发起时的协议、主机和端口归属。只有重新确认提示带指纹条件：`REPLACED` 且仍停留在发起端点时，仅当页面当前显示指纹卡片才提示重新确认；`ALREADY_REMOVED` 与 `CLEARED` 不提示核对指纹。清除失败不带指纹条件，按当前端点收到的结构化错误码显示文案。重新信任结果按代次与发起端点守卫发布时，`CLEARED` 与 `ALREADY_REMOVED` 同时作废当前连接测试：清空当前连接测试结果，按表单变更的同一规则取消在途连接测试并作废其结果的发布；`REPLACED` 与清除失败不触碰当前连接测试。端点按归一后的值比较（主机去首尾空格后按原字符串比较，大小写变化算变化；端口去首尾空格后按数值；归一后的端点相同不算变化）；切换协议或归一后的端点变化即清除结果并作废在途结果的发布，切回原端点也不恢复。删除最后一个引用该主机和端口的 SFTP 数据源仍清理信任。主机密钥回调在信任库锁内区分未发布尝试与已发布会话：每次建连在握手前领取同端点当前代次的尝试资格；未发布尝试仅当状态仍为开放、块内 Job 与进入 `withContext` 前捕获的调用方 Job 均未取消且端点代次未变时才进入信任库校验或首次信任，任一条件不满足则因资格失效返回本地拒绝，不写入信任库、不发变更信号、不打首次信任日志，也不记作密钥变更拒绝证据。`forget` 与 `forgetIfMatches` 在 `CLEARED` 或 `ALREADY_REMOVED` 时在同一锁内递增该端点代次，使清除前发起的未发布尝试失去首次信任资格（调用方仍活跃时本地拒绝、不写信任库并以 `UNKNOWN / CONNECT` 结束，调用方已取消时按取消结束；之后新发起的尝试领取新代次照常首次信任）；`REPLACED` 与清除失败不改代次。已发布会话记住本会话首次握手里已验过的密钥指纹，其再次密钥交换不具有首次信任资格：端点代次未变时按信任库记录比较（同钥放行、异钥按密钥不匹配拒绝且保留旧记录，库条目缺失时不重写库而退回按本会话已验指纹比对）；端点代次变化后（如已执行清除）原会话按本会话已验指纹复核——同钥放行、异钥按真实密钥比较拒绝，均不写入信任库、不重建被清除的记录、不发变更信号。取消（含 `withContext` 块正常完成至调用方恢复前的回程取消窗口）或未发布异常收场的尝试拒绝迟到回调。协程取消不会打断底层阻塞，取消后线程和已取得的 socket 可能留到当前阻塞操作结束及后续清理；TCP 建连、单次读取、KEX 事件等待各有超时边界（应用设置的前两项是 5000 ms，KEX 事件等待用库默认值 30000 ms，应用未覆盖）；文档不承诺整个握手的固定时限。
- sshj 在 reader 线程把 verifier 抛出的异常包成 `TransportException(SSHException(cause))`：
  `SftpFileClient.connect` 在 `findSyncException` 沿 cause 链找到原 `SyncException` 时原样重抛该实例，错误码不变：首次信任时
  `verify` 同样会写入信任库，所以读取失败的 ACCESS_DENIED 与写入失败的 STORAGE_ERROR 都经这条路径保留，
  不降级为可重试的 UNKNOWN。这条规则的查找范围与落空时的处理见
  [同步规格 · 适配器的半建连](sync.md#适配器的半建连)；该机制只有 SFTP 适配器具备。
- 端口 / 适配器归属：读取与遗忘指纹、`trustStoreChanges` 由 data 侧窄契约 `data.repository.HostFingerprintStore`
  定义，`sync.sftp.SyncPlayerHostKeyVerifier` 为其唯一实现，`SyncSourceRepository` 只依赖端口。适配器经 DI 惰性
  构造，进程不因信任库损坏而启动失败。信任库不可读时的错误边界：**DI 端口原样抛
  `SyncException(ACCESS_DENIED, CONNECT)`**；`SyncSourceRepository` 在既有错误边界内捕获——两个指纹订阅者
  （当前源指纹 / 指纹刷新）收到 `null`、连接预检拒绝；`forget` 记录结构化失败后继续（不中断源删除）。

### Credentials
- `EncryptedSharedPreferences`（`secure_prefs`，AES256_SIV keys / AES256_GCM values），
  仅存远端凭证；与 `MasterKey` 均以 `Provider` 惰性注入，密钥故障不阻塞应用启动。
- **源与凭据一致性**（`SyncSourceRepository`）：`save()` 先写 Room 行（`encryptedPassword` 列存
  修订 UUID 作占位）再写 prefs（`"<revision>\\n<password>"`）；读取时修订不匹配/凭据缺失 →
  `SyncSourceCredentialUncertainException`（MISSING/UNCERTAIN，code=AUTHENTICATION_FAILED）
  **fail-closed**，绝不用旧主机配新密码或把占位当密码；每进程首次订阅 `getAllFlow()` 对账一次，
  清理 prefs 中无对应行的孤儿凭据（对账失败则下次订阅重试）。删除源先删行再清凭据。

### 凭证不泄漏
- 密码、密钥、完整远端凭据**不进入**用户可见错误或普通日志。
- 用户界面不显示异常原文、主机路径或凭据相关信息。
- **主机名同理**：实现保证在 `sync/ErrorMessageMapper.kt`——网络类错误全部映射到不含主机名的通用资源（`error_unknown_host_generic` / `error_connection_refused_generic` / `error_connection_timeout_generic`），该文件没有任何主机名格式化；`SyncException.host` 只进诊断日志。
- **路径歧义澄清**：用户可见 UI 文案**不**暴露主机/远端完整路径；logcat 诊断日志
  **允许** relativePath（用于定位问题），与红线 4 的 "path 不暴露给用户" 不冲突——
  禁止的是 UI 文案中的完整路径。
