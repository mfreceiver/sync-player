package cn.vectory.syncplayer.sync

import android.content.Context
import cn.vectory.syncplayer.data.local.ScanStagingStore
import cn.vectory.syncplayer.data.local.dao.PendingSyncActionDao
import cn.vectory.syncplayer.data.local.dao.VideoItemDao
import cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity
import cn.vectory.syncplayer.data.local.entity.SyncLogEntity
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncActionType
import cn.vectory.syncplayer.data.model.SyncOutcome
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.data.model.SyncProgress
import cn.vectory.syncplayer.data.model.SyncRelation
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.data.repository.SyncLogRepository
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.data.repository.SyncSourceRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.debug.DebugLogger
import cn.vectory.syncplayer.domain.coroutines.IoDispatcher
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import cn.vectory.syncplayer.storage.StoragePaths
import cn.vectory.syncplayer.storage.MediaFinalProbe
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

data class PendingSyncTask(
    val relationId: Long,
    val relationName: String,
    val localBasePath: String,
    val toDownload: List<SyncAction>,
    val toDelete: List<SyncAction>,
    val toDeleteBoth: List<SyncAction> = emptyList(),
) {
    internal var runKey: RunKey? = null
    internal var confirmedPlan: ConfirmedMirrorPlan? = null
    internal val actionCount: Int get() = toDownload.size + toDelete.size + toDeleteBoth.size
    internal val hasDestructiveActions: Boolean get() = toDelete.isNotEmpty() || toDeleteBoth.isNotEmpty()
    internal fun allActions(): List<SyncAction> = toDownload + toDelete + toDeleteBoth
}

/**
 * `dryRun` 的返回值。
 *
 * P1-1: 扫描失败时把根因 [SyncException] 带回调用方（ViewModel），避免一律显示「连接失败」。
 * 成功路径 [error] 为 null；扫描异常路径三份列表必为空（E8 guard），且 [error] 非空。
 */
data class DryRunResult(
    val toDownload: List<SyncAction>,
    val toDelete: List<SyncAction>,
    val error: SyncException? = null,
    val toDeleteBoth: List<SyncAction> = emptyList(),
) {
    internal var evidence: PreviewPlanEvidence? = null
}

@Singleton
class SyncEngine @Inject constructor(
    private val syncSourceRepository: SyncSourceRepository,
    private val syncRelationRepository: SyncRelationRepository,
    private val videoRepository: VideoRepository,
    private val playbackRepository: PlaybackRepository,
    private val syncLogRepository: SyncLogRepository,
    private val videoMetadataExtractor: VideoMetadataExtractor,
    private val imageMetadataExtractor: ImageMetadataExtractor,
    private val pendingSyncActionDao: PendingSyncActionDao,
    private val remoteFileClientFactory: RemoteFileClientFactory,
    private val storagePaths: StoragePaths,
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    // 外部 SD v2（任务包 B）：存储端口，必填——生产由 di/SyncModule.kt 绑定
    // DualVolumeSyncStoragePort；手工构造/测试显式传入（默认 legacy 单内部卷已退出生产代码，T8）。
    private val storagePortCtor: SyncStoragePort,
    private val scanStorageProbe: ScanStorageProbe? = null,
    private val staleGenerationSweeper: StaleGenerationSweeper? = null,
    private val scanStaging: ScanStagingStore? = null,
    videoItemDao: VideoItemDao? = null
) {

    /**
     * 外部 SD v2（任务包 B）：存储端口。所有卷决策经此抽象；实现由 DI 绑定（生产：
     * DualVolumeSyncStoragePort；测试：显式传入），与删除执行器/下载管线/探针共享同一实例
     * （默认卷快照/目标选择/CAS 提交一致性）。
     */
    internal val storagePort: SyncStoragePort = storagePortCtor

    // 进度状态已迁入 SyncProgressPublisher（上帝类拆分第一轮）。
    // 对外仍暴露只读 StateFlow<SyncProgress>，签名不变；内部通过 progressPublisher 读写。
    // internal 仅供同模块测试安装 SyncProgressPublisher.frameWriteProbe；对外仍只暴露只读 progress。
    internal val progressPublisher = SyncProgressPublisher()
    val progress: StateFlow<SyncProgress> get() = progressPublisher.progress

    private val syncMutexMap = ConcurrentHashMap<Long, Mutex>()

    /** Global mutex coordinating sync operations with storage reset/switch (prevents TOCTOU). */
    val storageOperationMutex = Mutex()

    private fun getMutexForRelation(relationId: Long): Mutex =
        syncMutexMap.computeIfAbsent(relationId) { Mutex() }

    // Pending task 簿记已迁入 SyncPendingTaskManager（Task 4）；锁编排保留在 Engine。
    private val pendingTaskManager = SyncPendingTaskManager(pendingSyncActionDao)
    private val queuedRuns = ConcurrentHashMap<Long, QueuedRun>()
    private val _runReceipts = MutableStateFlow<Map<Long, SyncRunReceipt>>(emptyMap())
    internal val runReceipts: StateFlow<Map<Long, SyncRunReceipt>> get() = _runReceipts
    @Volatile private var runningKey: RunKey? = null
    @Volatile private var runningTask: PendingSyncTask? = null

    internal fun activeRunKey(relationId: Long): RunKey? =
        runningKey?.takeIf { it.relationId == relationId } ?: queuedRuns[relationId]?.key

    internal fun activeRunIsDeleteOnly(relationId: Long): Boolean {
        val task = runningTask?.takeIf { it.relationId == relationId } ?: queuedRuns[relationId]?.task ?: return false
        return task.toDeleteBoth.isNotEmpty() && task.toDownload.isEmpty() && task.toDelete.isEmpty()
    }

    private fun publishReceipt(receipt: SyncRunReceipt) {
        runKeyExitProbe?.invoke(RunKeyExitPoint.RECEIPT_PUBLISHING)
        _runReceipts.update { it + (receipt.key.relationId to receipt) }
        runKeyExitProbe?.invoke(RunKeyExitPoint.RECEIPT_PUBLISHED)
    }

    /** RunKey 收尾路上可供测试观察或注入故障的定点；生产代码不设置。 */
    internal enum class RunKeyExitPoint {
        /** 成功出队之后、首次调用执行体之前（用于模拟第一个子调用续体分配失败）。 */
        GUARDED_RUN_ENTER,

        /** 回执发布之前（StateFlow 尚未更新）。 */
        RECEIPT_PUBLISHING,

        /** 回执发布之后（StateFlow 已更新）。 */
        RECEIPT_PUBLISHED,

        /** 执行体把已定的返回值交回调用点之后。 */
        RESULT_DELIVERED,

        /** 紧急收尾边界入口（第一步之前，涵盖紧急调用自身失败）。 */
        EXIT_ENTER,

        /** 紧急回执步骤入口。 */
        EXIT_RECEIPT,

        /** 紧急进度终态步骤入口。 */
        EXIT_PROGRESS,

        /** 紧急行清理步骤入口。 */
        EXIT_CLEANUP,
    }

    /** 内部接缝：只供测试在 [RunKeyExitPoint] 观察顺序或注入故障，不对外暴露。 */
    @Volatile
    internal var runKeyExitProbe: ((RunKeyExitPoint) -> Unit)? = null

    internal fun rejectQueuedRun(key: RunKey, cancelled: Boolean = false) {
        val pending = queuedRuns[key.relationId]?.takeIf { it.key == key } ?: return
        if (!queuedRuns.remove(key.relationId, pending)) return
        val outcome = if (cancelled) SyncRunOutcome.CANCELLED else SyncRunOutcome.FAILED
        publishReceipt(SyncRunReceipt(key, RunCounts(notStarted = pending.task.actionCount), outcome))
    }

    private val latestPreviews = mutableMapOf<Long, PreviewPlanEvidence>()

    // DELETE_BOTH 执行域已迁入 SyncDeleteExecutor（Task 5）；进度走共享 progressPublisher。
    private val deleteAuthorizations = DeleteAuthorizations()
    private var activeBothSnapshots: Map<Long, RemovalSnapshot> = emptyMap()
    private val confirmedBothPort: SyncStoragePort = confirmedBothStoragePort(storagePort) { activeBothSnapshots[it] }
    private val deleteExecutor = SyncDeleteExecutor(
        syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
        syncLogRepository, remoteFileClientFactory, storagePaths,
        context, progressPublisher,
        // P0-7（sol）：DELETE_BOTH 接存储端口——ref-aware 删除 + 外卡不可达守卫。
        confirmedBothPort, deleteAuthorizations
    )

    // 远端扫描域已迁入 SyncRemoteScanner（Task 6）；E8 守卫随迁，进度走共享 progressPublisher。
    // A8 接线：本地 final 完整性探针（必填契约）——经存储端口：行所在卷不可用时返回
    // IO_ERROR，scanner 按既有 E8 语义清空 toDownload/toDelete（绝不按缺卡推导删除）。
    private val remoteScanner = SyncRemoteScanner(
        syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
        syncLogRepository, remoteFileClientFactory, storagePaths, context, progressPublisher,
        localFinalProbe = MediaFinalProbe { id, size -> this.storagePort.probeFinalized(id, size) },
        scanStorageProbe = scanStorageProbe,
        scanStaging = scanStaging,
        deleteAuthorizations = deleteAuthorizations
    )

    // 下载主管线已迁入 SyncDownloadPipeline（Task 7）；复用同一 deleteExecutor 与 progressPublisher。
    // 外部 SD v2：共享同一 storagePort 实例（默认卷快照/目标选择/CAS 提交一致性）。
    // Stage 7b：Engine 不再把 MediaFileStore 透传给管线——store 只经 storagePort 触达。
    private val downloadPipeline = SyncDownloadPipeline(
        syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
        syncLogRepository, videoMetadataExtractor, imageMetadataExtractor,
        remoteFileClientFactory, storagePaths, context,
        progressPublisher, deleteExecutor, ioDispatcher, this.storagePort, videoItemDao
    )

    suspend fun setPendingTask(task: PendingSyncTask) {
        storageOperationMutex.withLock {
            val key = task.runKey
            val keyRejected = if (key == null) task.hasDestructiveActions else key.relationId != task.relationId
            if (keyRejected || queuedRuns.containsKey(task.relationId)) {
                throw SyncException(SyncErrorCode.SCAN_INCOMPLETE, SyncOperation.SCAN)
            }
            pendingTaskManager.setPendingTaskLocked(task)
            if (key != null) {
                val rows = pendingTaskManager.readExactRows(task)
                    ?: throw SyncException(SyncErrorCode.DATABASE_ERROR, SyncOperation.SCAN)
                queuedRuns[task.relationId] = QueuedRun(key, task, rows, task.confirmedPlan)
            }
        }
    }

    suspend fun consumePendingTask(relationId: Long): PendingSyncTask? = storageOperationMutex.withLock {
        if (queuedRuns.containsKey(relationId)) return@withLock null
        pendingTaskManager.consumePendingTaskLocked(relationId)
    }

    internal suspend fun abandonPendingRun(key: RunKey, cancelled: Boolean = false) =
        storageOperationMutex.withLock {
            val pending = queuedRuns[key.relationId]?.takeIf { it.key == key } ?: return@withLock
            queuedRuns.remove(key.relationId)
            val preview = pending.plan?.preview
            if (preview != null && latestPreviews[key.relationId] === preview) latestPreviews.remove(key.relationId)
            if (cancelled) {
                val counts = RunCounts(notStarted = pending.task.actionCount)
                publishReceipt(SyncRunReceipt(key, counts, SyncRunOutcome.CANCELLED))
            }
            if (pendingTaskManager.readExactRows(pending.task) == pending.rows) {
                if (cancelled) pendingTaskManager.cancelCleanup(key.relationId)
                else pendingTaskManager.finalize(key.relationId, false)
            }
        }

    /**
     * 已出队 key 的入口与 Error 保护边界：比较删除成功后立即进入受保护区间，覆盖首次调用
     * [executeQueuedRun]、执行体及结果交付。逸出 Error 时在原锁内走 [exitAfterDeadRun] 并清 `runningKey`，
     * 再尝试一次解锁并将解锁失败尽力挂入 suppressed，最终交回同一 Error；未进紧急分支时沿用原锁出口规则。
     */
    internal suspend fun consumeAndExecute(key: RunKey): Pair<PendingSyncTask?, Boolean> {
        var primary: Error? = null
        storageOperationMutex.lock()
        try {
            val pending = queuedRuns[key.relationId]?.takeIf { it.key == key } ?: return null to false
            // 收尾依据在出队前备好；比较删除失败说明已不归本次调用，复位 key 后早退，不进保护边界。
            val exit = RunKeyExitRecord(key, pending.task, pending.rows)
            runningKey = key
            runningTask = pending.task
            return if (!queuedRuns.remove(key.relationId, pending)) {
                runningKey = null
                runningTask = null
                null to false
            } else try {
                runKeyExitProbe?.invoke(RunKeyExitPoint.GUARDED_RUN_ENTER)
                val decided = executeQueuedRun(exit, pending.plan)
                runKeyExitProbe?.invoke(RunKeyExitPoint.RESULT_DELIVERED)
                decided
            } catch (@Suppress("TooGenericExceptionCaught") escaping: Error) {
                primary = escaping
                try {
                    runKeyExitProbe?.invoke(RunKeyExitPoint.EXIT_ENTER)
                    exitAfterDeadRun(exit)
                } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
                    exit.emergencyFailure = failure
                }
                attachSuppressed(escaping, exit.receiptFailure)
                attachSuppressed(escaping, exit.progressFailure)
                attachSuppressed(escaping, exit.cleanupFailure)
                attachSuppressed(escaping, exit.emergencyFailure)
                throw escaping
            } finally {
                runningKey = null
                runningTask = null
            }
        } finally {
            val e = primary
            if (e == null) storageOperationMutex.unlock() else try {
                storageOperationMutex.unlock()
            } catch (@Suppress("TooGenericExceptionCaught") unlockFailure: Throwable) {
                attachSuppressed(e, unlockFailure)
            }
        }
    }

    /**
     * 死运行的紧急收尾（`docs/specs/sync.md`「收尾断开规则」的「待执行行的终态（RunKey 运行）」）：
     * 依次尝试本 key 的回执、本轮进度终态、行清理，等待结果的页面因此先拿到回执。三步各自尽力，
     * 一步逸出的任何 Throwable（含与原 Error 同一对象）只记入预置槽位而不阻断后两步；逃出边界的
     * 始终是原 Error，本方法自身没有出口。
     */
    private suspend fun exitAfterDeadRun(exit: RunKeyExitRecord) {
        try {
            runKeyExitProbe?.invoke(RunKeyExitPoint.EXIT_RECEIPT)
            publishEmergencyReceipt(exit)
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            exit.receiptFailure = failure
        }
        try {
            runKeyExitProbe?.invoke(RunKeyExitPoint.EXIT_PROGRESS)
            progressPublisher.terminateDeadRun(exit.progressToken, exit.key.relationId)
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            exit.progressFailure = failure
        }
        try {
            runKeyExitProbe?.invoke(RunKeyExitPoint.EXIT_CLEANUP)
            // 行身份已核对相符、且正常结清或其回退尚未返回时才追加一次清行；其余情况保留现有行。
            if (exit.rowsConfirmed && !exit.settleReturned) pendingTaskManager.cancelCleanup(exit.key.relationId)
        } catch (@Suppress("TooGenericExceptionCaught") failure: Throwable) {
            exit.cleanupFailure = failure
        }
    }

    /**
     * 紧急回执。已有本 key 的回执（含原发布先更新 StateFlow、随后才抛错的情形）则不发布，保留首次
     * 发布值；另一 nonce 的旧回执不算数。补发的回执一律要求复核，结果取自 [RunKeyExitRecord] 已记下的
     * 结论，选取次序见 `docs/specs/sync.md`「收尾断开规则」的「待执行行的终态（RunKey 运行）」。
     */
    private fun publishEmergencyReceipt(exit: RunKeyExitRecord) {
        if (_runReceipts.value[exit.key.relationId]?.key == exit.key) return
        publishReceipt(buildEmergencyReceipt(exit))
    }

    /**
     * 已接手 key 的执行体：[decideQueuedRun] 加 CE／普通异常两个处理器。每一步的结论记入 [exit]；
     * 本函数自身没有 Error 出口，逸出的 Error（含两个处理器自身逸出的）交给 [consumeAndExecute] 的 `catch (escaping: Error)`。
     */
    private suspend fun executeQueuedRun(
        exit: RunKeyExitRecord,
        plan: ConfirmedMirrorPlan?,
    ): Pair<PendingSyncTask?, Boolean> =
        try {
            decideQueuedRun(exit, plan)
        } catch (e: CancellationException) {
            exit.cancellationReceived = true
            val closed = closeAndCleanQueuedRun(exit, SyncPhase.CANCELLED, progressPublisher, pendingTaskManager)
            if (closed) recordCancelledLastSync(syncRelationRepository, exit.key.relationId)
            publishReceipt(SyncRunReceipt(exit.key, exit.counts(), SyncRunOutcome.CANCELLED))
            throw e
        } catch (e: Exception) {
            val counts = exit.counts()
            val code = (e as? SyncException)?.code ?: SyncErrorCode.UNKNOWN
            val outcome = decidedOutcome(false, counts, exit.actionCount)
            exit.handlerOutcome = outcome
            exit.handlerCode = code
            val closed = closeAndCleanQueuedRun(exit, outcome.progressPhase(), progressPublisher, pendingTaskManager)
            publishReceipt(SyncRunReceipt(exit.key, counts.copy(code = code), outcome))
            if (closed) recordFailedLastSync(syncRelationRepository, exit.key.relationId, outcome, code)
            throw e
        }

    /**
     * 行身份核对、计划核验、管线与结清，返回已定的 (task, success)；结论随步骤记入 [exit]。
     * 行身份不符时行原样保留；计划复核失败与管线正常交回都先走 [finalizeDecidedRun]，再发布回执。
     */
    private suspend fun decideQueuedRun(
        exit: RunKeyExitRecord,
        plan: ConfirmedMirrorPlan?,
    ): Pair<PendingSyncTask?, Boolean> {
        val key = exit.key
        val task = exit.task
        val actions = task.allActions()
        if (pendingTaskManager.readExactRows(task) != exit.rows) {
            exit.reviewFailed = true
            publishReceipt(SyncRunReceipt(key, exit.counts(), SyncRunOutcome.FAILED, reviewRequired = true))
            return task to false
        }
        exit.rowsConfirmed = true
        val success = getMutexForRelation(key.relationId).withLock relationLock@{
            val confirmed = plan ?: return@relationLock null
            if (confirmed.preview.scope.endpoint.relationId != key.relationId ||
                latestPreviews[key.relationId] !== confirmed.preview
            ) return@relationLock null
            latestPreviews.remove(key.relationId)
            val configuration = SyncConfigurationWrites.mutex.withLock {
                if (confirmed.consume(actions)) verifyPlanSafely(confirmed) else null
            } ?: return@relationLock null
            pendingTaskManager.markRunning(key.relationId)
            runPipeline(task, confirmed, configuration, publishCounts = { exit.delivered = it }, keyExit = exit)
        }
        if (success == null) {
            exit.reviewFailed = true
            finalizeDecidedRun(key.relationId, false)
            exit.settleReturned = true
            publishReceipt(SyncRunReceipt(key, exit.counts(), SyncRunOutcome.FAILED, reviewRequired = true))
            return task to false
        }
        finalizeDecidedRun(key.relationId, success)
        exit.settleReturned = true
        val counts = exit.counts()
        val outcome = decidedOutcome(success, counts, actions.size)
        val unstartedScanIncomplete = !task.hasDestructiveActions && counts.code == SyncErrorCode.SCAN_INCOMPLETE
        val reviewRequired = exit.reviewFailed ||
            (counts.done == 0 && (counts.code == SyncErrorCode.STORAGE_UNAVAILABLE || unstartedScanIncomplete))
        publishReceipt(SyncRunReceipt(key, counts, outcome, reviewRequired))
        return task to success
    }

    /**
     * 结清本次运行接手的 `pending_sync_action` 行（ADR-027）。运行结果在调用点已经定下，清行只是
     * 簿记：finalize 正常完成返回 true，它抛出的 CancellationException 原样传播，Error 越过 catch。
     * finalize 抛普通异常时先尝试写一条安全日志，日志调用返回后才改走
     * [SyncPendingTaskManager.cancelCleanup]（与通用失败分支同一条路：行只清除、不复位为 PENDING），
     * 回退正常返回则返回 false。本方法自身也有出口：日志后端逃出的异常跳过 cancelCleanup 直接离开，
     * 回退逃出的异常同样离开，都交给所在外层边界处理（`docs/specs/sync.md`「收尾断开规则」的
     * 「待执行行的终态」）。finalize 正常返回为 true；走了回退且回退正常结束为 false，此时行
     * 可能已经清掉、也可能因 DAO 故障留下——legacy relation-only drain 收到 false 即停止，
     * 不把同一批动作重新执行。
     */
    private suspend fun finalizeDecidedRun(relationId: Long, success: Boolean): Boolean = try {
        pendingTaskManager.finalize(relationId, success)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (ignored: Exception) {
        DebugLogger.w("SyncEngine", SyncSafeLog.failure("pending-row finalize", ignored))
        pendingTaskManager.cancelCleanup(relationId)
        false
    }

    /**
     * Atomically consume and execute every pending task under [storageOperationMutex].
     * Eliminates TOCTOU race where reset/switch could intervene between consume and execute.
     * Real protocol (BUG-018, plan v3.1): tasks enqueued while a pass of this drain is running
     * block on [storageOperationMutex] and necessarily land **after** this drain releases it —
     * they are consumed by the caller's *next* pass, not by the running one. [SyncService]'s
     * drain coordinator guarantees a follow-up pass while the service lives: every start
     * request is buffered (UNLIMITED channel, single confined-thread protocol) and discarded
     * **only** on user cancel / system timeout / destroy, after which the relation recovers
     * by being started again.
     * Returns the last executed task and its result, or null/false if the queue was empty.
     */
    internal suspend fun consumeAndExecute(
        relationId: Long
    ): Pair<PendingSyncTask?, Boolean> = storageOperationMutex.withLock {
        if (queuedRuns.containsKey(relationId)) return@withLock null to false
        var lastTask: PendingSyncTask? = null
        var lastSuccess = false
        // Rows that cannot be settled end the drain: the same actions must not run twice.
        var rowsSettled = true
        while (rowsSettled) {
            val task = pendingTaskManager.consumePendingTaskLocked(relationId) ?: break
            val success = try {
                executeSyncLocked(
                    relationId, task.toDownload, task.toDelete,
                    task.relationName, task.localBasePath
                )
            } catch (e: CancellationException) {
                // cancelCleanup 在 NonCancellable 内执行：协程已取消时也会尝试 DAO 清理。
                pendingTaskManager.cancelCleanup(relationId)
                throw e
            }
            lastTask = task
            lastSuccess = success
            rowsSettled = finalizeDecidedRun(relationId, success)
        }
        lastTask to lastSuccess
    }

    val isSyncRunning: Boolean get() = progressPublisher.value.isRunning

    private suspend fun dryRunLocked(relationId: Long, reviewPort: SyncStoragePort?): DryRunResult =
        storageOperationMutex.withLock {
            getMutexForRelation(relationId).withLock {
                latestPreviews.remove(relationId)
                remoteScanner.dryRunLocked(relationId, reviewPort).also { res ->
                    if (reviewPort != null) res.evidence?.let { latestPreviews[relationId] = it }
                }
            }
        }

    suspend fun dryRun(relationId: Long): DryRunResult = dryRunLocked(relationId, null)

    internal suspend fun dryRunReview(relationId: Long): DryRunResult = dryRunLocked(relationId, storagePort)

    suspend fun executeSync(
        relationId: Long,
        toDownload: List<SyncAction>,
        toDelete: List<SyncAction>,
        relationName: String = "",
        localBasePath: String = ""
    ): Boolean = storageOperationMutex.withLock {
        executeSyncLocked(relationId, toDownload, toDelete, relationName, localBasePath)
    }

    internal suspend fun executeSyncLocked(
        relationId: Long,
        toDownload: List<SyncAction>,
        toDelete: List<SyncAction>,
        relationName: String = "",
        localBasePath: String = ""
    ): Boolean = getMutexForRelation(relationId).withLock {
        runPipeline(PendingSyncTask(relationId, relationName, localBasePath, toDownload, toDelete))
    }

    private suspend fun runPipeline(
        task: PendingSyncTask,
        plan: ConfirmedMirrorPlan? = null,
        configuration: VerifiedMirrorConfiguration? = null,
        publishCounts: (RunCounts) -> Unit = {},
        keyExit: RunKeyExitRecord? = null,
    ): Boolean {
        val hasFollowUp = task.toDownload.isNotEmpty() || task.toDelete.isNotEmpty()
        var priorDoneCount = 0
        var shouldContinue = true
        var success = false
        if (task.toDeleteBoth.isNotEmpty()) {
            if (plan == null || configuration == null) {
                throw SyncException(SyncErrorCode.SCAN_INCOMPLETE, SyncOperation.SCAN)
            }
            val deleteOutcome = executeDeleteBothPhase(task, plan, configuration, publishCounts, keyExit)
            if (deleteOutcome == null || deleteOutcome.outcome != SyncRunOutcome.SUCCESS) {
                shouldContinue = false
                success = false
            } else if (!hasFollowUp) {
                shouldContinue = false
                success = true
            } else {
                priorDoneCount = deleteOutcome.counts.done
            }
        }
        if (shouldContinue) {
            success = downloadPipeline.executeSyncLocked(
                task.relationId, task.toDownload, task.toDelete, task.relationName, task.localBasePath,
                publishCounts = publishCounts,
                confirmedPlan = plan,
                verifiedConfiguration = configuration,
                removeMirrorCopies = if (plan == null || configuration == null) null
                else { result -> removeMirrorCopies(plan, configuration, result) },
                runOwner = keyExit?.progressToken,
                priorDoneCount = priorDoneCount,
            )
        }
        // 管线交回即记下结果：随后的世代清扫即使逸出 Error，收尾仍按已定的运行结果出账。
        keyExit?.pipelineResult = success
        try {
            staleGenerationSweeper?.sweep()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DebugLogger.w("SyncEngine", SyncSafeLog.failure("GENERATION_SWEEP", e))
        }
        return success
    }

    private suspend fun executeDeleteBothPhase(
        task: PendingSyncTask,
        plan: ConfirmedMirrorPlan,
        configuration: VerifiedMirrorConfiguration,
        publishCounts: (RunCounts) -> Unit,
        keyExit: RunKeyExitRecord?,
    ): BothEndsDeleteResult? = SyncConfigurationWrites.mutex.withLock {
        if (!configuration.isCurrent()) {
            keyExit?.reviewFailed = true
            keyExit?.decidedCode = SyncErrorCode.SCAN_INCOMPLETE
            publishCounts(RunCounts(notStarted = task.actionCount, code = SyncErrorCode.SCAN_INCOMPLETE))
            return@withLock null
        }
        val scope = plan.preview.scope
        val snapshots = plan.bothEndsRemovals
        val hasFollowUp = task.toDownload.isNotEmpty() || task.toDelete.isNotEmpty()
        try {
            activeBothSnapshots = snapshots.values.associateBy { it.ref.id }
            deleteAuthorizations.clear()
            plan.deleteAuthorizationsMap().forEach { (action, auth) -> deleteAuthorizations.add(action, auth) }
            val guard = ConfirmedRemoteDeleteGuard { path ->
                val localPath = storagePaths.toLocalRelativePath(scope.endpoint.localRoot, path)
                val expected = snapshots[localPath]
                val relation = syncRelationRepository.getById(task.relationId)
                expected != null && relation != null && matchingSource(scope, relation) != null &&
                    storagePort.matchesRemoval(expected)
            }
            val options = DeleteRunOptions(
                overallTotalFiles = task.actionCount,
                hasFollowUp = hasFollowUp,
                runOwner = keyExit?.progressToken,
                publishCounts = { deleteCounts, outcome ->
                    publishCounts(combineDeleteBothCounts(task, deleteCounts, outcome))
                },
            )
            withContext(guard) {
                deleteExecutor.executeDeleteRunLocked(task.relationId, task.toDeleteBoth, options = options)
            }
        } finally {
            activeBothSnapshots = emptyMap()
            deleteAuthorizations.clear()
        }
    }

    private suspend fun matchingSource(scope: PlanScope, relation: SyncRelation): SyncSource? {
        if (!scope.matchesRelation(relation)) return null
        val (source, revision) = syncSourceRepository.getByIdWithRevision(relation.syncSourceId) ?: return null
        val current = PlanScope.capture(DeleteEndpoint.from(source, revision, relation), relation, storagePort)
        return source.takeIf { scope.matches(current) }
    }

    private suspend fun verifyPlanSafely(plan: ConfirmedMirrorPlan): VerifiedMirrorConfiguration? = try {
        verifyPlan(plan)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        DebugLogger.w("SyncEngine", SyncSafeLog.failure("PLAN verification", e))
        null
    }

    private suspend fun verifyPlan(plan: ConfirmedMirrorPlan): VerifiedMirrorConfiguration? {
        val scope = plan.preview.scope
        val relation = syncRelationRepository.getById(scope.endpoint.relationId) ?: return null
        val source = matchingSource(scope, relation) ?: return null
        val rowsMatch = plan.rows.all { entry ->
            when (entry.action.type) {
                SyncActionType.DOWNLOAD -> {
                    val path = storagePaths.toLocalRelativePath(relation.localBasePath, entry.action.relativePath)
                    val row = videoRepository.getByRelativePathAndRelationId(path, relation.id)
                    entry.local.matches(storagePort.capturePlanVersion(row))
                }
                SyncActionType.DELETE_LOCAL ->
                    (entry.local as? LocalPlanVersion.Ready)?.snapshot?.let { storagePort.matchesRemoval(it) } == true
                SyncActionType.DELETE_BOTH -> {
                    val expected = (entry.local as? LocalPlanVersion.Ready)?.snapshot ?: return@all false
                    entry.deleteAuthorization != null && storagePort.matchesRemoval(expected) &&
                        playbackRepository.getByVideoId(expected.ref.id)?.isTrashed == true
                }
                SyncActionType.SKIP -> false
            }
        }
        if (!rowsMatch) return null
        return VerifiedMirrorConfiguration(relation, source) {
            val current = syncRelationRepository.getById(relation.id)
            current != null && matchingSource(scope, current) != null
        }
    }

    private suspend fun removeMirrorCopies(
        plan: ConfirmedMirrorPlan,
        configuration: VerifiedMirrorConfiguration,
        result: MirrorRemovalResult,
    ) {
        val audit = MirrorRemovalAudit(syncLogRepository, context)
        CleanupBoundary.withCleanup("DELETE_LOCAL audit", close = audit::flush) {
            try {
                executeMirrorRemovals(plan, configuration, result, audit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                result.code = (e as? SyncException)?.code ?: SyncErrorCode.UNKNOWN
                result.held = plan.localMirrorRemovals.size - result.done - result.uncertain
            }
        }
        currentCoroutineContext().ensureActive()
    }

    private suspend fun executeMirrorRemovals(
        plan: ConfirmedMirrorPlan,
        configuration: VerifiedMirrorConfiguration,
        result: MirrorRemovalResult,
        audit: MirrorRemovalAudit,
    ) {
        val scope = plan.preview.scope
        val snapshots = plan.localMirrorRemovals
        if (!SyncConfigurationWrites.mutex.withLock { configuration.isCurrent() }) {
            result.held = snapshots.size
            result.code = SyncErrorCode.SCAN_INCOMPLETE
            return
        }
        remoteScanner.withCompleteRoot(scope) { root ->
            if (plan.rows.any { it.action.type == SyncActionType.DOWNLOAD && !root.matchesDownload(it.action) }) {
                result.held = snapshots.size
                result.code = SyncErrorCode.SCAN_INCOMPLETE
                return@withCompleteRoot
            }
            // ADR-052 空列表保护：尾扫没有看到任何远端媒体文件（含「计划覆盖该关系全部 READY 行」
            // 的整库移除形态）时不提交任何镜像删除——空列表不是缺席证明。
            if (root.isEmpty) {
                result.held = snapshots.size
                result.code = SyncErrorCode.SCAN_INCOMPLETE
                return@withCompleteRoot
            }
            for ((path, expected) in snapshots) {
                currentCoroutineContext().ensureActive()
                val remotePath = storagePaths.toPathUnderBase(scope.endpoint.localRoot, path)
                if (storagePaths.toLocalRelativePath(scope.endpoint.localRoot, remotePath) != path) {
                    result.held++
                    continue
                }
                val presence = root.presence(remotePath)
                if (presence != RemotePresence.ProvenAbsent) {
                    if (presence is RemotePresence.Unknown) result.code = presence.code
                    result.held++
                    continue
                }
                when (val outcome = commitMirrorRemoval(configuration, expected, result)) {
                    is DeleteOutcome.Failed -> audit.add(expected, "FAILED", outcome.code)
                    DeleteOutcome.AlreadyMissing, DeleteOutcome.Removed -> {
                        audit.add(expected, "SUCCESS")
                        progressPublisher.markDeleted(path)
                    }
                    else -> Unit
                }
                audit.flushIfFull()
            }
        }
    }

    private suspend fun commitMirrorRemoval(
        configuration: VerifiedMirrorConfiguration,
        expected: RemovalSnapshot,
        result: MirrorRemovalResult,
    ): DeleteOutcome? = SyncConfigurationWrites.mutex.withLock {
        if (!configuration.isCurrent()) {
            result.code = SyncErrorCode.SCAN_INCOMPLETE
            result.held++
            return@withLock null
        }
        if (!storagePort.matchesRemoval(expected)) {
            result.held++
            return@withLock null
        }
        currentCoroutineContext().ensureActive()
        result.uncertain++
        val outcome = try {
            storagePort.removeConfirmedFiles(expected)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            result.code = (e as? SyncException)?.code ?: SyncErrorCode.STORAGE_ERROR
            return@withLock null
        }
        when (outcome) {
            DeleteOutcome.Changed, DeleteOutcome.NoRow -> {
                result.uncertain--
                result.held++
            }
            is DeleteOutcome.Failed -> {
                // A failed probe or thumbnail operation can follow removal of the media file.
                result.code = outcome.code
            }
            DeleteOutcome.AlreadyMissing, DeleteOutcome.Removed -> {
                if (!storagePort.matchesRemoval(expected)) {
                    result.code = SyncErrorCode.STORAGE_ERROR
                    return@withLock null
                }
                currentCoroutineContext().ensureActive()
                try {
                    // Record the result in the same cancellation boundary as the transaction.
                    withContext(NonCancellable) {
                        videoRepository.deleteMediaRecord(expected.ref.id)
                        result.done++
                        result.uncertain--
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    result.code = SyncErrorCode.DATABASE_ERROR
                    return@withLock null
                }
            }
        }
        outcome
    }

    fun resetProgress() {
        if (isSyncRunning) return
        progressPublisher.reset()
    }

    /**
     * P1-3（opus 复审）：startForeground 被拒时由 SyncService 调用——以当前快照发布
     * FAILED 终态（错误码语义为 UNKNOWN：前台化被拒不是引擎内部失败，无更贴切的结构化码）。
     * 不发布的话 UI 侧 observeSyncCompletion 永远等不到终态、预览页永卡 Running。
     */
    fun publishForegroundStartRejected() {
        progressPublisher.value = progressPublisher.value.copy(
            isRunning = false, phase = SyncPhase.FAILED, deleteRunId = null, remoteDeleteReviewCode = null,
        )
    }

    suspend fun dryRunDelete(relationId: Long): Pair<List<SyncAction>, String?> {
        val result = dryRunReview(relationId)
        return result.toDeleteBoth to result.error?.let { syncErrorMessage(it, context) }
    }
}

private class QueuedRun(
    val key: RunKey,
    val task: PendingSyncTask,
    val rows: List<PendingSyncActionEntity>,
    val plan: ConfirmedMirrorPlan?,
)

private fun confirmedBothStoragePort(
    storagePort: SyncStoragePort,
    lookup: (Long) -> RemovalSnapshot?,
): SyncStoragePort = object : SyncStoragePort by storagePort {
    override suspend fun removeLocalFiles(id: Long, intent: RemovalIntent): DeleteOutcome {
        val expected = lookup(id) ?: return DeleteOutcome.Changed
        val outcome = storagePort.removeConfirmedFiles(expected)
        return when (outcome) {
            DeleteOutcome.NoRow -> DeleteOutcome.Changed
            DeleteOutcome.AlreadyMissing, DeleteOutcome.Removed ->
                if (storagePort.matchesRemoval(expected)) outcome else DeleteOutcome.Changed
            else -> outcome
        }
    }
}

/** 尽力把次生失败挂到原 [escaping] 的 suppressed（为空或同一对象跳过）；addSuppressed 自身失败也容忍。 */
private fun attachSuppressed(escaping: Error, later: Throwable?) {
    if (later == null || later === escaping) return
    try {
        escaping.addSuppressed(later)
    } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") ignored: Throwable) {
        // 附加次生失败受阻时仍以原 Error 离开。
    }
}

private fun buildEmergencyReceipt(exit: RunKeyExitRecord): SyncRunReceipt {
    val counts = exit.counts()
    val delivered = exit.pipelineResult
    val handlerOutcome = exit.handlerOutcome
    return when {
        exit.cancellationReceived ->
            SyncRunReceipt(exit.key, counts, SyncRunOutcome.CANCELLED, reviewRequired = true)
        exit.reviewFailed ->
            SyncRunReceipt(
                exit.key,
                counts.copy(code = exit.decidedCode),
                SyncRunOutcome.FAILED,
                reviewRequired = true,
            )
        delivered != null -> {
            val outcome = decidedOutcome(delivered, counts, exit.actionCount)
            SyncRunReceipt(exit.key, counts, outcome, reviewRequired = true)
        }
        handlerOutcome != null ->
            SyncRunReceipt(exit.key, counts.copy(code = exit.handlerCode), handlerOutcome, reviewRequired = true)
        else -> {
            val code = counts.code ?: SyncErrorCode.UNKNOWN
            SyncRunReceipt(exit.key, counts.copy(code = code), SyncRunOutcome.FAILED, reviewRequired = true)
        }
    }
}

/**
 * 一次已接手 key 的收尾依据：出队前备好，此后只做赋值。执行体或处理器逸出 Error 时，
 * 紧急回执据此选结果，不回读数据库、日志或异常文案（`docs/specs/sync.md`「收尾断开规则」的
 * 「待执行行的终态（RunKey 运行）」）。运行帧归属只传专用标记 [progressToken]，记录本身留在持锁调用栈里。
 */
private class RunKeyExitRecord(
    val key: RunKey, val task: PendingSyncTask, val rows: List<PendingSyncActionEntity>,
) {
    /** 传入发布器的专用身份标记：只用于本轮运行帧归属核对，不把本轮记录留到发布器里。 */
    val progressToken: Any = Any()
    /** 管线最近一次交付的计数；null 表示尚无交付。 */
    var delivered: RunCounts? = null
    /** 行快照已完整读回且与接手时相等：此后才允许紧急清行。 */
    var rowsConfirmed = false
    /** 已判定行身份不符或计划复核失败。 */
    var reviewFailed = false
    /** 复核失败时已选定的结构化错误码；紧急补发回执沿用，null 表示按原语义不带码。 */
    var decidedCode: SyncErrorCode? = null
    /** 下载管线已正常交回的 Boolean；null 表示尚未交回。 */
    var pipelineResult: Boolean? = null
    /** RunKey 的 CE 处理器已接到 CancellationException。 */
    var cancellationReceived = false
    /** 普通异常处理器已选定的结果；null 表示未进入或尚未选定。 */
    var handlerOutcome: SyncRunOutcome? = null
    var handlerCode: SyncErrorCode? = null
    /** 正常结清、其回退或处理器清理已返回：无论成败，行都已处理过。 */
    var settleReturned = false
    /** 紧急收尾各步及兜底边界记录的次生失败（进入保护边界前一次性备好槽位，catch 里不再分配对象）。 */
    var receiptFailure: Throwable? = null
    var progressFailure: Throwable? = null
    var cleanupFailure: Throwable? = null
    var emergencyFailure: Throwable? = null
    /** 本轮动作数，由三份列表的 size 求和。 */
    val actionCount: Int = task.actionCount
    /** 最近交付的计数；尚无回调时只有 notStarted 等于动作数。 */
    fun counts(): RunCounts = delivered ?: RunCounts(notStarted = actionCount)
}

/**
 * 终结本 RunKey 仍持有的运行中进度帧并清理待执行行（跨阶段交接或预检抛错时避免预览页卡在
 * `DELETING / isRunning=true`）；留在类外控制 [SyncEngine] 体积。
 */
private suspend fun closeAndCleanQueuedRun(
    exit: RunKeyExitRecord,
    phase: SyncPhase,
    progressPublisher: SyncProgressPublisher,
    pendingTaskManager: SyncPendingTaskManager,
): Boolean {
    val closed = progressPublisher.finishClaimedRun(exit.progressToken, exit.key.relationId, phase)
    pendingTaskManager.cancelCleanup(exit.key.relationId)
    exit.settleReturned = true
    return closed
}

private suspend fun recordCancelledLastSync(repo: SyncRelationRepository, relationId: Long) {
    runCatching {
        withContext(NonCancellable) {
            repo.updateLastSync(relationId, SyncOutcome(SyncOutcome.Status.CANCELLED))
        }
    }.onFailure { failure ->
        if (failure is Error) throw failure
    }
}

private suspend fun recordFailedLastSync(
    repo: SyncRelationRepository,
    relationId: Long,
    outcome: SyncRunOutcome,
    code: SyncErrorCode,
) {
    try {
        repo.updateLastSync(relationId, SyncOutcome(outcome.outcomeStatus(), errorCode = code.name))
    } catch (ce: CancellationException) {
        throw ce
    } catch (@Suppress("TooGenericExceptionCaught") ignored: Exception) {
        DebugLogger.w("SyncEngine", SyncSafeLog.failure("lastSync bookkeeping", ignored))
    }
}

/**
 * 将 `DELETE_BOTH` 阶段计数与统一任务中的后续 `DOWNLOAD` / `DELETE_LOCAL` 归并成整轮 [RunCounts]：
 *  - 仅双端删除任务直接透传；
 *  - 全量成功进入下一阶段前：后续动作暂记 `notStarted`；
 *  - 取消：未开始动作全部记 `notStarted`；
 *  - 阶段内已尝试至少一项后发生失败/熔断短路：本地镜像清理记 `held`，下载记 `notStarted`；
 *  - 阶段前失败（阶段 A 受阻/建连失败，无动作尝试）：整轮全部记 `notStarted`，映射为 `FAILED`。
 */
private fun combineDeleteBothCounts(
    task: PendingSyncTask,
    deleteCounts: RunCounts,
    outcome: SyncRunOutcome,
): RunCounts {
    val followUpDownloads = task.toDownload.size
    val followUpMirrors = task.toDelete.size
    if (followUpDownloads == 0 && followUpMirrors == 0) return deleteCounts
    val anyAttempted = deleteCounts.done + deleteCounts.failed + deleteCounts.uncertain > 0
    return when {
        outcome == SyncRunOutcome.SUCCESS -> RunCounts(
            done = deleteCounts.done,
            notStarted = followUpDownloads + followUpMirrors,
            code = deleteCounts.code,
        )
        outcome == SyncRunOutcome.CANCELLED -> deleteCounts.copy(
            notStarted = deleteCounts.notStarted + followUpDownloads + followUpMirrors,
        )
        anyAttempted -> deleteCounts.copy(
            held = deleteCounts.held + followUpMirrors,
            notStarted = deleteCounts.notStarted + followUpDownloads,
        )
        else -> RunCounts(
            notStarted = task.actionCount,
            code = deleteCounts.code,
        )
    }
}

private class MirrorRemovalAudit(
    private val logs: SyncLogRepository,
    private val context: Context,
) {
    private val pending = mutableListOf<SyncLogEntity>()

    suspend fun add(snapshot: RemovalSnapshot, status: String, code: SyncErrorCode? = null) {
        var message: String? = null
        if (code != null) {
            CleanupBoundary.finish(null, "DELETE_LOCAL audit") {
                message = syncErrorMessage(SyncException(code, SyncOperation.DELETE), context)
            }
        }
        pending.add(
            SyncLogEntity(
                action = "DELETE_LOCAL", relativePath = "", status = status, dryRun = false,
                fileSize = snapshot.ref.plainSize,
                errorMessage = message,
            )
        )
    }

    suspend fun flushIfFull() {
        if (pending.size < DELETE_AUDIT_LOG_FLUSH_THRESHOLD) return
        CleanupBoundary.finish(null, "DELETE_LOCAL audit") { flush() }
        currentCoroutineContext().ensureActive()
    }

    suspend fun flush() {
        if (pending.isEmpty()) return
        val batch = pending.toList()
        pending.clear()
        withContext(NonCancellable) { logs.logAll(batch) }
    }
}
