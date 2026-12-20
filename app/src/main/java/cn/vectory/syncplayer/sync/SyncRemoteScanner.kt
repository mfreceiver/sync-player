package cn.vectory.syncplayer.sync

import android.content.Context
import cn.vectory.syncplayer.data.local.ScanEntry
import cn.vectory.syncplayer.data.local.ScanStagingStore
import cn.vectory.syncplayer.data.local.entity.SyncLogEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.RemoteFile
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncActionType
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.data.model.SyncProgress
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.domain.model.MediaKind
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.data.repository.SyncLogRepository
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.data.repository.SyncSourceRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.debug.DebugLogger
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.storage.MediaFinalProbe
import cn.vectory.syncplayer.storage.MediaProbeState
import cn.vectory.syncplayer.storage.StoragePaths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.UUID

interface BatchedRemoteScan {
    /**
     * 递归扫描并以批次流式回调。流里除媒体文件外，还可能出现 [RemoteFile.blockedSubtree] 条目
     * （存在但未被枚举的子树）；扫描器把它们计入阻断路径集合，不计入远端索引（ADR-052）。
     */
    suspend fun scanFiles(path: String, onBatch: suspend (List<RemoteFile>) -> Unit)

    companion object {
        const val BATCH_SIZE = 200
    }
}

internal const val QUARANTINE_DIRECTORY = ".sync-player-quarantine"
internal const val MAX_QUARANTINE_SCAN_DEPTH = 16

internal fun syncMediaKind(name: String): MediaKind = MediaKind.fromFileName(name)

/**
 * 远端扫描域（从 [SyncEngine] 上帝类渐进拆分，plan 12.2.0 Task 6；阶段 2 合并单次扫描）。
 *
 * 职责：
 *  - `dryRunLocked`：单次远端枚举全量对比远端/本地索引与回收站，按路径互斥产出
 *    `DELETE_BOTH` / `DELETE_LOCAL` / `DOWNLOAD` 三类计划。
 *
 * **不持有任何锁**：双层互斥（`storageOperationMutex` + relation mutex）由 [SyncEngine] 门面持有后调用。
 *
 * 迁移不变量：
 *  1. **E8（红线 1）**：扫描异常 → toDownload/toDelete/toDeleteBoth/deleteAuthorizations 清空 +
 *     FAILED 相位 + `scanError` 随 DryRunResult 上报——绝不让残缺远端快照派生删除。
 *  2. `RemoteScanIncompleteException` 上限失败语义（listFiles 要么完整要么抛，静默截断禁止）
 *     经同一 catch 路径保持。
 *  3. 两个入口（[dryRunLocked] / [withCompleteRoot]）的收尾断开一律经
 *     [CleanupBoundary.withCleanup]（`ARCHITECTURE.md` 不变量 14）：扫描成功时普通断开失败尝试一次安全 WARN；
 *     日志后端正常返回或抛普通异常时保留结果，抛 CE / Error 时由它携带关闭失败逃出（`docs/specs/sync.md`
 *     「收尾断开规则」第 3 条）；断开自身的 CancellationException / Error 原样传播；有异常正在传播时（扫描体、
 *     失败处理分支抛出的），断开抛出的异常与它合流——最早的 Error 接任，否则正在传播的那个保留，
 *     败者按发生顺序挂为胜者的 suppressed——收尾断开绝不静默替换正在传播的异常。
 *     失败处理分支（E8 清空、撤权、FAILED 发布、汇总行、失败诊断与结果构造）整体包在
 *     [CleanupBoundary.handling] 里：分支里逃出的异常与原扫描失败合流后只抛出胜者——取消接任普通扫描失败，
 *     最早的 Error 接任任何一方，败者挂在胜者之下；处理器正常返回才交回失败结果。
 *     未正常交付结果（含收尾断开抛 CE / Error）时，`finally` 通过 `planReturned` 守卫回收本次删除授权。
 *  4. progress 上报走传入的 [progressPublisher]（Engine 构造一次并共享的同一实例）。
 */
internal class SyncRemoteScanner(
    private val syncRelationRepository: SyncRelationRepository,
    private val syncSourceRepository: SyncSourceRepository,
    private val videoRepository: VideoRepository,
    private val playbackRepository: PlaybackRepository,
    private val syncLogRepository: SyncLogRepository,
    private val remoteFileClientFactory: RemoteFileClientFactory,
    private val storagePaths: StoragePaths,
    private val context: Context,
    private val progressPublisher: SyncProgressPublisher,
    /**
     * A8 起为**必填**依赖契约（不留 null 遗留形态）：任何已有本地行在进入
     * SKIP/下载覆盖决策前必须先过本地 final 完整性探测。生产接线为
     * `MediaFinalProbe { id, size -> mediaFileStoreLazy.get().probeFinalized(id, size) }`。
     * 契约：IO_ERROR ⇒ 整次扫描 fail-closed（清空两计划 + FAILED，绝不伪装
     * NoChanges，也绝不带着未知本地状态进入覆盖写）。
     */
    private val localFinalProbe: MediaFinalProbe,
    private val scanStorageProbe: ScanStorageProbe? = null,
    private val scanStaging: ScanStagingStore? = null,
    private val deleteAuthorizations: DeleteAuthorizations = DeleteAuthorizations()
) {

    private fun getClient(protocol: SyncProtocol): RemoteFileClient = remoteFileClientFactory.create(protocol)

    /**
     * P1-1 / S5: 把扫描阶段的普通异常归一化为 [SyncException]。
     * - 已经是 [SyncException]：原样返回（保留建连/认证/路径/隔离区/本地探针等原始分类）。
     * - 其它未结构化异常（扫描中段断连、读超时、协议层普通异常、暂存 I/O 失败等）：
     *   统一归为 [SyncErrorCode.SCAN_INCOMPLETE] + [SyncOperation.SCAN]。
     * - 取消由各调用点的专门分支直接重抛；[Error] 不进入扫描的 `catch (Exception)`，直接越过，边界由调用处守护。
     * 调用方据此走 [syncErrorMessage] 解析展示文案，不落到「未知错误」，也不进下载重试白名单。
     */
    private fun wrapSyncException(e: Throwable): SyncException =
        if (e is SyncException) e
        else SyncException(SyncErrorCode.SCAN_INCOMPLETE, SyncOperation.SCAN, cause = e)

    /**
     * 终态簿记（SCAN FAILED 汇总行）是 best-effort（ADR-028，与 SyncDeleteExecutor.bestEffort 同形）：
     * 扫描失败这一结果在调用点之前已经定下。写入抛 CE 时直接重抛，Error 越过 catch；写入抛普通
     * 异常时尝试写一条安全日志（SyncSafeLog：仅异常类名/码），日志调用返回才回到调用点继续执行，
     * 不替换带回调用方的扫描错误码。CE / Error / 日志后端逃出的异常交给所在边界，后果见
     * `docs/specs/sync.md`「收尾断开规则」第 4 条与「扫描器接线」。
     * CE-first：簿记自身抛出的 CancellationException 原样传播（不吞、不记为簿记失败）。
     */
    private suspend fun bestEffort(label: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DebugLogger.w(TAG, SyncSafeLog.failure(label, e))
        }
    }

    private fun toScanEntry(file: RemoteFile): ScanEntry? {
        val segments = file.path.split('/')
        if (segments.any { !it.isPathComponent() }) throw RemoteScanIncompleteException()
        val underQuarantine = segments.any { it.equals(QUARANTINE_DIRECTORY, ignoreCase = true) }
        if (underQuarantine && !file.isDirectory) throw RemoteScanQuarantineBlockedException()
        val kind = syncMediaKind(file.name)
        // 隔离区下的普通文件已在上面抛出，走到这里的 underQuarantine 只可能是目录。
        return if (file.blockedSubtree || file.isDirectory || kind == MediaKind.OTHER) {
            null
        } else {
            ScanEntry(file.path, file.name, file.size, file.lastModified, false, kind)
        }
    }

    /** 阻断路径入索引前只接受规范路径（形态在 [CompleteRemoteRoot.presence] 里再判一次）。 */
    private fun blockedPathOf(file: RemoteFile): String {
        if (file.path.split('/').any { !it.isPathComponent() }) throw RemoteScanIncompleteException()
        return file.path.trimEnd('/')
    }

    /** 一次完整远端扫描的本地视图：媒体条目 + 阻断路径（相对扫描根，无尾斜杠）。 */
    internal class CompleteScan(
        val entries: List<ScanEntry>,
        val blockedPaths: Set<String>,
    )

    private suspend fun readCompleteScan(client: RemoteFileClient, relationId: Long, path: String): CompleteScan {
        val staging = scanStaging
        if (staging == null) {
            val files = client.listFiles(path)
            return CompleteScan(
                files.mapNotNull(::toScanEntry),
                files.asSequence().filter { it.blockedSubtree }.mapTo(HashSet(), ::blockedPathOf),
            )
        }

        // The two production transports stream into the OPEN scan. Only a COMPLETE scan
        // is readable by the planner. Abandoned OPEN rows are purged in a later session.
        val batchedClient = checkNotNull(client as? BatchedRemoteScan)
        val blocked = HashSet<String>()
        val scanId = staging.openScan(relationId)
        val appended = appendStagedEntries(batchedClient, staging, scanId, path, blocked)
        val complete = staging.loadCompleteEntries(scanId)
        // 暂存层完整性：读回的条目必须与本次流式追加的有效条目一一对应，任何缺失都按未完成处理。
        if (complete.size != appended) throw RemoteScanIncompleteException()
        try {
            staging.purgeStaleScans()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DebugLogger.w(TAG, SyncSafeLog.failure("SCAN staging retention", e))
        }
        return CompleteScan(complete, blocked)
    }

    /** 流式扫描写入 OPEN 暂存，返回本次追加的有效条目数；失败时先标记暂存失败，再原样上抛。 */
    private suspend fun appendStagedEntries(
        client: BatchedRemoteScan,
        staging: ScanStagingStore,
        scanId: Long,
        path: String,
        blocked: MutableSet<String>,
    ): Int {
        var appended = 0
        try {
            client.scanFiles(path) { files ->
                files.asSequence().filter { it.blockedSubtree }.mapTo(blocked) { blockedPathOf(it) }
                val entries = files.mapNotNull(::toScanEntry)
                if (entries.isNotEmpty()) {
                    staging.appendEntries(scanId, entries)
                    appended += entries.size
                }
            }
            currentCoroutineContext().ensureActive()
            staging.markComplete(scanId)
        } catch (e: Exception) {
            markStagingFailed(staging, scanId, e)
            throw e
        }
        return appended
    }

    /** 标记暂存失败的收尾不允许被打断；收尾自身取消时，原失败是 CE 则保留 CE，否则上抛收尾的 CE。 */
    private suspend fun markStagingFailed(staging: ScanStagingStore, scanId: Long, failure: Exception) {
        try {
            withContext(NonCancellable) { staging.markFailed(scanId) }
        } catch (cleanupCancellation: CancellationException) {
            throw if (failure is CancellationException) failure else cleanupCancellation
        } catch (cleanupError: Exception) {
            DebugLogger.w(TAG, SyncSafeLog.failure("SCAN staging cleanup", cleanupError))
        }
    }

    private inner class ScanAccumulator(
        private val reviewPort: SyncStoragePort?,
        private val finalProbe: MediaFinalProbe,
        private val endpoint: DeleteEndpoint?,
        private val scanId: String,
    ) {
        val toDownload = mutableListOf<SyncAction>()
        val toDelete = mutableListOf<SyncAction>()
        val toDeleteBoth = mutableListOf<SyncAction>()
        val rowEvidence = mutableListOf<PlanRowEvidence>()
        private val logBuffer = ArrayDeque<SyncLogEntity>()

        fun clearPlans() {
            toDownload.clear()
            toDelete.clear()
            toDeleteBoth.clear()
            rowEvidence.clear()
            logBuffer.clear()
        }

        suspend fun flushScanLogs() {
            if (logBuffer.isEmpty()) return
            val batch = logBuffer.toList()
            logBuffer.clear()
            syncLogRepository.logAll(batch)
        }

        suspend fun bufferScanLog(action: String, status: String, fileSize: Long?) {
            logBuffer.addLast(SyncLogEntity(
                dryRun = true,
                action = action,
                relativePath = "",
                fileSize = fileSize,
                status = status,
            ))
            if (logBuffer.size >= LOG_BATCH_SIZE) flushScanLogs()
        }

        private suspend fun probeOrThrow(local: VideoItemEntity): MediaProbeState {
            val state = finalProbe.probe(local.id, local.fileSize)
            if (state == MediaProbeState.IO_ERROR) {
                throw SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.SCAN)
            }
            return state
        }

        private suspend fun captureReadyOrThrow(local: VideoItemEntity): LocalPlanVersion.Ready? {
            val port = reviewPort ?: return null
            return port.capturePlanVersion(local) as? LocalPlanVersion.Ready
                ?: throw SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.SCAN)
        }

        suspend fun planRemoteFile(remoteFile: ScanEntry, local: VideoItemEntity?, trashedIds: Set<Long>) {
            val remoteRelPath = remoteFile.remoteRelativePath
            if (local != null && isDeleteBothCandidate(local, remoteFile, trashedIds)) {
                planDeleteBoth(remoteFile, local, remoteRelPath)
                return
            }
            val shouldDownload = if (local != null) {
                // A8 覆盖范围：已有本地行无论 SKIP 或 DOWNLOAD 都先过探针，IO_ERROR 抛入 E8 catch。
                val state = probeOrThrow(local)
                // E6: 统一截断到秒比较；A7: null DB mtime 不再 ?: 0L 造假相等。
                val remoteMtimeSec = remoteFile.mtimeMillis / 1000L
                val localMtimeSec = local.remoteModifiedTime?.let { it / 1000L }
                val metadataDiffers = remoteFile.sizeBytes != local.fileSize || remoteMtimeSec != localMtimeSec
                state != MediaProbeState.VALID || metadataDiffers
            } else {
                true
            }
            if (shouldDownload) {
                val action = SyncAction(
                    type = SyncActionType.DOWNLOAD,
                    relativePath = remoteRelPath,
                    fileSize = remoteFile.sizeBytes,
                    remoteModifiedTime = remoteFile.mtimeMillis,
                )
                toDownload.add(action)
                reviewPort?.let { port ->
                    rowEvidence.add(PlanRowEvidence(action, port.capturePlanVersion(local), rowEvidence.size))
                }
                bufferScanLog(action = "DOWNLOAD", status = "PENDING", fileSize = remoteFile.sizeBytes)
            } else {
                bufferScanLog(action = "SKIP", status = "SKIPPED", fileSize = remoteFile.sizeBytes)
            }
        }

        private suspend fun planDeleteBoth(remoteFile: ScanEntry, local: VideoItemEntity, remoteRelPath: String) {
            // 优先判断 DELETE_BOTH：先过 E8 探针，IO_ERROR 触发 E8；
            // 即使本地 final 已 MISSING / SIZE_MISMATCH 仍作为 DELETE_BOTH，不进入 DOWNLOAD 分支。
            probeOrThrow(local)
            val action = SyncAction(
                type = SyncActionType.DELETE_BOTH,
                relativePath = local.relativePath,
                fileSize = remoteFile.sizeBytes,
                remoteModifiedTime = remoteFile.mtimeMillis,
            )
            val auth = DeleteAuthorization(checkNotNull(endpoint), local, remoteRelPath, scanId)
            captureReadyOrThrow(local)?.let { ready ->
                rowEvidence.add(PlanRowEvidence(action, ready, rowEvidence.size, deleteAuthorization = auth))
            }
            deleteAuthorizations.add(action, auth)
            toDeleteBoth.add(action)
            bufferScanLog(action = "DELETE_BOTH", status = "PENDING", fileSize = remoteFile.sizeBytes)
        }

        suspend fun planLocalDeletion(localVideo: VideoItemEntity) {
            // P1-6 / E8 红线：DELETE_LOCAL 候选行同样必须过本地 final 探针，IO_ERROR 抛入 E8 catch。
            probeOrThrow(localVideo)
            val action = SyncAction(
                type = SyncActionType.DELETE_LOCAL,
                relativePath = localVideo.relativePath,
                fileSize = localVideo.fileSize,
            )
            toDelete.add(action)
            captureReadyOrThrow(localVideo)?.let { ready ->
                rowEvidence.add(PlanRowEvidence(action, ready, rowEvidence.size))
            }
            bufferScanLog(action = "DELETE_LOCAL", status = "PENDING", fileSize = localVideo.fileSize)
        }
    }

    private fun isDeleteBothCandidate(
        local: VideoItemEntity,
        remoteFile: ScanEntry,
        trashedIds: Set<Long>,
    ): Boolean {
        if (local.id !in trashedIds || local.storageState != "READY") return false
        return remoteFile.sizeBytes == local.fileSize &&
            remoteFile.mtimeMillis / 1000L == local.remoteModifiedTime?.div(1000L)
    }

    /**
     * 合并后的单次远端扫描入口（无锁壳，互斥由 [SyncEngine] 持有）。
     *
     * 一次远端枚举按 `relativePath` 互斥产出 `DELETE_BOTH` / `DELETE_LOCAL` / `DOWNLOAD` 三类计划：
     * - 失败或取消时清空三份计划并撤销本次登记的删除授权；
     * - 主体成功但收尾断开以取消 / `Error` 失败时，由 `planReturned` 守卫在 `finally` 回收授权。
     */
    suspend fun dryRunLocked(relationId: Long, reviewPort: SyncStoragePort? = null): DryRunResult {
        DebugLogger.i(TAG, "dryRun 开始: relationId=$relationId")
        deleteAuthorizations.clear()
        val relation = syncRelationRepository.getById(relationId) ?: return DryRunResult(
            emptyList(), emptyList(),
            if (reviewPort != null) SyncException(SyncErrorCode.DATABASE_ERROR, SyncOperation.SCAN) else null,
        )
        var client: RemoteFileClient? = null
        var acc: ScanAccumulator? = null
        var evidence: PreviewPlanEvidence? = null
        // withCleanup 正常返回（收尾断开未抛 CE / Error）才置位；未交付计划时 finally 回收授权。
        var planReturned = false
        try {
            val result = CleanupBoundary.withCleanup("SCAN disconnect", { client?.disconnect() }) scan@{
                try {
                    val sourceSnapshot = if (reviewPort == null) null
                        else syncSourceRepository.getByIdWithRevision(relation.syncSourceId)
                            ?: throw SyncException(SyncErrorCode.DATABASE_ERROR, SyncOperation.SCAN)
                    val source = (sourceSnapshot?.first ?: syncSourceRepository.getById(relation.syncSourceId))
                        ?: return@scan DryRunResult(emptyList(), emptyList())
                    val activeClient = getClient(source.protocol)
                    client = activeClient
                    progressPublisher.value = SyncProgress(
                        phase = SyncPhase.SCANNING, relationId = relationId, relationName = relation.name,
                        localBasePath = relation.localBasePath
                    )
                    activeClient.connect(source, relation.remotePath)
                    val scan = readCompleteScan(activeClient, relationId, relation.remotePath)
                    val remoteFiles = scan.entries
                    if (remoteFiles.mapTo(hashSetOf()) { it.remoteRelativePath }.size != remoteFiles.size) {
                        throw RemoteScanIncompleteException()
                    }
                    val localVideos = videoRepository.getBySyncRelationId(relationId)
                    val localMap = localVideos.associateBy { it.relativePath }
                    val trashedIds = playbackRepository.getTrashed().mapTo(hashSetOf()) { it.videoItemId }
                    val resolvedSnapshot = sourceSnapshot ?: if (localVideos.any { it.id in trashedIds }) {
                        syncSourceRepository.getByIdWithRevision(relation.syncSourceId)
                            ?: throw SyncException(SyncErrorCode.DATABASE_ERROR, SyncOperation.SCAN)
                    } else null
                    val endpoint = resolvedSnapshot?.let { DeleteEndpoint.from(it.first, it.second, relation) }
                    val finalProbe = scanStorageProbe?.load(localVideos.map { it.id }) ?: localFinalProbe
                    val currentAcc = ScanAccumulator(reviewPort, finalProbe, endpoint, UUID.randomUUID().toString())
                    acc = currentAcc

                    for (remoteFile in remoteFiles) {
                        if (remoteFile.isDirectory) continue
                        val localRelPath = storagePaths.toLocalRelativePath(
                            relation.localBasePath, remoteFile.remoteRelativePath
                        )
                        currentAcc.planRemoteFile(remoteFile, localMap[localRelPath], trashedIds)
                    }

                    // ADR-052：本地行的去留只看同一次扫描的远端根索引——精确在场不处理、可证明缺席才计划
                    // DELETE_LOCAL、其余（端点路径别名 / 阻断路径之下 / 非规范路径 / SMB 路径含 URL
                    // 元字符）一律不计划，绝不带着「说不清」的对象进入删除。
                    val remoteRoot = CompleteRemoteRoot(
                        remoteFiles.associateBy { it.remoteRelativePath },
                        scan.blockedPaths,
                        source.protocol,
                        relation.remotePath,
                    )
                    for (localVideo in localVideos) {
                        if (syncMediaKind(localVideo.relativePath.substringAfterLast('/')) == MediaKind.OTHER) continue
                        val remoteRelPath =
                            storagePaths.toPathUnderBase(relation.localBasePath, localVideo.relativePath)
                        if (remoteRoot.presence(remoteRelPath) == RemotePresence.ProvenAbsent) {
                            currentAcc.planLocalDeletion(localVideo)
                        }
                    }
                    // ADR-052 空远端保护：远端没有任何媒体文件却推导出本地删除 ⇒ 按扫描未完成处理
                    //（本地探针的 IO_ERROR 在上面的循环里先行抛出，不会被这里掩盖）。
                    if (remoteRoot.isEmpty && currentAcc.toDelete.isNotEmpty()) {
                        throw RemoteScanIncompleteException()
                    }

                    // P2: CONFIRMING 边界——先把缓冲整批落库成功，再进入确认相位。
                    currentAcc.flushScanLogs()
                    if (reviewPort != null && endpoint != null) {
                        evidence = PreviewPlanEvidence(
                            PlanScope.capture(endpoint, relation, reviewPort), currentAcc.rowEvidence
                        )
                    }

                    progressPublisher.value = SyncProgress(
                        phase = SyncPhase.CONFIRMING, relationId = relationId, relationName = relation.name,
                        localBasePath = relation.localBasePath
                    )
                } catch (e: CancellationException) {
                    deleteAuthorizations.clear()
                    throw e
                } catch (e: Exception) {
                    return@scan CleanupBoundary.handling(e) {
                        // E8: 扫描失败必须保守——顺序清空三类计划并撤销授权，再发布 FAILED 与写日志。
                        acc?.clearPlans()
                        deleteAuthorizations.clear()
                        evidence = null
                        progressPublisher.value = SyncProgress(
                            phase = SyncPhase.FAILED, relationId = relationId, relationName = relation.name,
                            localBasePath = relation.localBasePath
                        )
                        val recorded = wrapSyncException(e)
                        bestEffort("scan failure history") {
                            syncLogRepository.log(
                                action = "SCAN",
                                relativePath = "",
                                status = "FAILED",
                                dryRun = true,
                                errorMessage = syncErrorMessage(recorded, context)
                            )
                        }
                        DebugLogger.e(TAG, SyncSafeLog.failure("SCAN", recorded))
                        // 复用累加器的（已清空）列表：任何漏清都会把残留计划带进失败结果。
                        DryRunResult(
                            acc?.toDownload.orEmpty(),
                            acc?.toDelete.orEmpty(),
                            recorded,
                            acc?.toDeleteBoth.orEmpty(),
                        )
                    }
                }

                val finished = checkNotNull(acc)
                DebugLogger.i(
                    TAG,
                    "dryRun 完成: ${finished.toDownload.size} 个待下载, " +
                        "${finished.toDelete.size} 个待删除, ${finished.toDeleteBoth.size} 个待双端删除"
                )
                DryRunResult(
                    finished.toDownload, finished.toDelete, null, finished.toDeleteBoth
                ).also { it.evidence = evidence }
            }
            currentCoroutineContext().ensureActive()
            planReturned = true
            return result
        } finally {
            if (!planReturned) deleteAuthorizations.clear()
        }
    }

    /**
     * 尾扫得到的远端根完整索引（ADR-052）：把「远端是否还有这个路径」变成纯本地查询，镜像删除
     * 不再逐文件探测远端。[presence] 的判定全部在本地相对路径空间完成：
     * - 精确命中远端媒体文件 ⇒ [RemotePresence.Present]；
     * - 忽略大小写后命中远端文件或阻断路径（端点路径别名）⇒ Unknown(SCAN_INCOMPLETE)；
     * - 阻断路径本身或其任一后代 ⇒ Unknown(SCAN_INCOMPLETE)——该子树没有被枚举；
     * - 非规范路径，或 SMB 下候选路径 / 扫描根含 URL 元字符（`% ? #`）⇒ Unknown(SCAN_INCOMPLETE)；
     * - 其余 ⇒ [RemotePresence.ProvenAbsent]。
     */
    class CompleteRemoteRoot(
        private val files: Map<String, ScanEntry>,
        blockedPaths: Set<String>,
        private val protocol: SyncProtocol,
        private val remoteRoot: String,
    ) {
        private val presentIgnoreCase = files.keys.asSequence().map { it.lowercase() }.toHashSet()
        private val blocked = blockedPaths.mapTo(HashSet()) { it.trimEnd('/') }
        private val blockedIgnoreCase = blocked.asSequence().map { it.lowercase() }.toHashSet()

        /** 远端没有任何媒体文件：此时不可能从「空列表」证明任何本地行的缺席。 */
        val isEmpty: Boolean get() = files.isEmpty()

        fun matchesDownload(action: SyncAction): Boolean {
            val entry = files[action.relativePath] ?: return false
            return entry.sizeBytes == action.fileSize && entry.mtimeMillis == action.remoteModifiedTime
        }

        fun presence(path: String): RemotePresence {
            if (!path.isCanonicalSyncPath()) return RemotePresence.Unknown(SyncErrorCode.SCAN_INCOMPLETE)
            if (protocol == SyncProtocol.SMB && (hasUrlMeta(path) || hasUrlMeta(remoteRoot))) {
                return RemotePresence.Unknown(SyncErrorCode.SCAN_INCOMPLETE)
            }
            if (path in files) return RemotePresence.Present
            val lower = path.lowercase()
            if (lower in presentIgnoreCase) return RemotePresence.Unknown(SyncErrorCode.SCAN_INCOMPLETE)
            if (underAny(path, blocked) || underAny(lower, blockedIgnoreCase)) {
                return RemotePresence.Unknown(SyncErrorCode.SCAN_INCOMPLETE)
            }
            return RemotePresence.ProvenAbsent
        }

        private fun underAny(path: String, roots: Set<String>): Boolean =
            roots.any { path == it || path.startsWith("$it/") }

        private fun hasUrlMeta(p: String) = p.any { it == '%' || it == '?' || it == '#' }
    }

    suspend fun <T> withCompleteRoot(scope: PlanScope, block: suspend (CompleteRemoteRoot) -> T): T {
        val endpoint = scope.endpoint
        val (source, revision) = syncSourceRepository.getByIdWithRevision(endpoint.sourceId)
            ?: throw SyncException(SyncErrorCode.DATABASE_ERROR, SyncOperation.SCAN)
        if (revision != endpoint.sourceRevision) {
            throw SyncException(SyncErrorCode.SCAN_INCOMPLETE, SyncOperation.SCAN)
        }
        val client = getClient(source.protocol)
        // 一次收尾边界（[CleanupBoundary.withCleanup]，不变量 14）：块抛出的任何异常在 finally 断开前
        // 被记下，断开异常与它合流——只有原异常非 Error 时断开自己的 Error 才可以接任（原异常挂到它下面）；
        // 块成功时断开的取消 / Error 原样传播；普通断开失败尝试一次安全 WARN，日志后端正常返回或抛
        // 普通异常时保留结果，抛 CE / Error 时由它携带关闭失败逃出（`docs/specs/sync.md`「收尾断开规则」第 3 条）。
        return CleanupBoundary.withCleanup("MIRROR_REMOVAL disconnect", { client.disconnect() }) {
            val root = try {
                client.connect(source, endpoint.root)
                val scan = readCompleteScan(client, endpoint.relationId, endpoint.root)
                val byPath = scan.entries.associateBy { it.remoteRelativePath }
                if (byPath.size != scan.entries.size) throw RemoteScanIncompleteException()
                CompleteRemoteRoot(byPath, scan.blockedPaths, source.protocol, endpoint.root)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw wrapSyncException(e)
            }
            block(root)
        }
    }

    companion object {
        private const val TAG = "SyncEngine"
        /** P2: 扫描日志批量落库阈值（满 128 行或 CONFIRMING 边界 flush）。 */
        private const val LOG_BATCH_SIZE = 128
    }
}
