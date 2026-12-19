package cn.vectory.syncplayer.sync

import android.content.Context
import androidx.annotation.VisibleForTesting
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.SyncRelation
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncOutcome
import cn.vectory.syncplayer.data.model.SyncProgress
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.debug.DebugLogger
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.data.repository.SyncLogRepository
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.data.repository.SyncSourceRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import cn.vectory.syncplayer.storage.StoragePaths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.IdentityHashMap
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Destructive operations are opt-in for a transport that can rename within the connected root. */
interface QuarantinedRemoteDelete {
    /** 阶段 A（只读）：递归校验根隔离目录及其全部子目录不含任何文件（不 mkdir / rename / delete）。 */
    suspend fun verifyDeleteQuarantineClean() = Unit

    /** 阶段 A 通过后由单连接顺序创建本轮 `<runId>/lane-<n>` 独立隔离子目录。 */
    suspend fun ensureDeleteQuarantineLanes(runId: String, laneIndices: List<Int>) = Unit

    /** 进入阶段 B 消费前复核本 lane 隔离子目录存在且为空。 */
    suspend fun verifyDeleteQuarantineLaneEmpty(runId: String, laneIndex: Int) = Unit

    suspend fun quarantineAndDelete(
        path: String,
        expected: RemoteDownloadVersion,
        scanId: String,
        quarantineLaneDir: String? = null,
        stillAuthorized: suspend () -> Boolean,
    )
}

/** A transport that cannot report its stage is treated as potentially having issued the rename. */
internal class RemoteDeleteAttempt : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<RemoteDeleteAttempt>

    var renameMayHaveRun = true
    var preStatNanos = 0L
    var renameNanos = 0L
    var postStatNanos = 0L
    var rmNanos = 0L
}

internal data class BothEndsDeleteResult(
    val outcome: SyncRunOutcome,
    val counts: RunCounts = RunCounts(),
)

/**
 * 统一编排调用 [SyncDeleteExecutor.executeDeleteRunLocked] 的可选上下文：
 * - [overallTotalFiles]：整轮三类动作总数（`toDeleteBoth + toDownload + toDelete`）；
 * - [hasFollowUp]：本阶段全量成功后是否还有后续 `DOWNLOAD` / `DELETE_LOCAL` 阶段；
 * - [runOwner]：运行帧归属标记，供 RunKey Error 逃逸时的 `terminateDeadRun` 核对；
 * - [publishCounts]：各终态与阶段出口回传的计数回调（在进度写与簿记之前回调，确保 Error 逃逸不丢计数）。
 */
internal data class DeleteRunOptions(
    val overallTotalFiles: Int,
    val hasFollowUp: Boolean = false,
    val runOwner: Any? = null,
    val publishCounts: (RunCounts, SyncRunOutcome) -> Unit = { _, _ -> },
)

internal suspend inline fun requireEmptyDeleteQuarantine(isEmpty: () -> Boolean) {
    val empty = try {
        isEmpty()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        throw SyncException(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, SyncOperation.DELETE, cause = e)
    }
    if (!empty) throw SyncException(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, SyncOperation.DELETE)
}

internal fun quarantineRunRelativeDir(runId: String): String {
    if (!runId.isPathComponent() || runId.equals(QUARANTINE_DIRECTORY, ignoreCase = true)) {
        throw SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)
    }
    return "$QUARANTINE_DIRECTORY/$runId"
}

internal fun quarantineLaneRelativeDir(runId: String, laneIndex: Int): String {
    if (laneIndex < 0) {
        throw SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)
    }
    return "${quarantineRunRelativeDir(runId)}/lane-$laneIndex"
}

internal fun requireValidQuarantineLaneDir(laneDir: String) {
    val segments = laneDir.trimEnd('/').split('/')
    if (segments.size < 2 ||
        !segments.first().equals(QUARANTINE_DIRECTORY, ignoreCase = true) ||
        segments.any { !it.isPathComponent() }
    ) {
        throw SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)
    }
}

internal fun quarantinePath(
    path: String,
    scanId: String,
    quarantineDir: String = QUARANTINE_DIRECTORY,
): String {
    if (path.split('/').any { !it.isPathComponent() || it.equals(QUARANTINE_DIRECTORY, ignoreCase = true) }) {
        throw SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)
    }
    val dir = quarantineDir.trimEnd('/')
    if (dir.isEmpty() || dir.split('/').any { !it.isPathComponent() }) {
        throw SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)
    }
    return "$dir/$scanId-${UUID.randomUUID()}"
}

internal data class DeleteEndpoint(
    val relationId: Long,
    val sourceId: Long,
    val sourceRevision: String,
    val protocol: SyncProtocol,
    val host: String,
    val port: Int,
    val user: String,
    val root: String,
    val localRoot: String,
) {
    companion object {
        fun from(source: SyncSource, revision: String, relation: SyncRelation) = DeleteEndpoint(
            relation.id, source.id, revision, source.protocol, source.host, source.port, source.username,
            relation.remotePath, relation.localBasePath,
        )
    }
}

internal class DeleteAuthorization(
    val endpoint: DeleteEndpoint,
    val local: VideoItemEntity,
    val remotePath: String,
    val scanId: String,
) {
    fun matches(row: VideoItemEntity): Boolean =
        local.id == row.id && local.syncRelationId == row.syncRelationId &&
            local.relativePath == row.relativePath && local.fileSize == row.fileSize &&
            local.remoteModifiedTime == row.remoteModifiedTime && local.dateSynced == row.dateSynced &&
            local.volumeId == row.volumeId && local.generation == row.generation &&
            local.storageFormat == row.storageFormat && local.iv.contentEquals(row.iv) && row.storageState == "READY"
}

/** Engine's storage lock guards the latest interactive preview and its one-use action instances. */
internal class DeleteAuthorizations {
    private val lock = Any()
    private val entries = IdentityHashMap<SyncAction, DeleteAuthorization>()

    fun clear() = synchronized(lock) { entries.clear() }
    fun add(action: SyncAction, authorization: DeleteAuthorization) = synchronized(lock) {
        entries[action] = authorization
    }
    fun consume(action: SyncAction): DeleteAuthorization? = synchronized(lock) {
        entries.remove(action)
    }
}

/**
 * DELETE_BOTH 执行域（从 [SyncEngine] 上帝类渐进拆分，plan 12.2.0 Task 5）。
 *
 * 职责：回收站清理流程中「本地媒体 + 缩略图 + DB 行 + 远端文件」四位一体的删除执行，
 * 本地阶段与镜像同步共用存储删除契约。
 *
 * **不持有任何锁**：`executeDeleteLocked` 的双层互斥（`storageOperationMutex` +
 * relation mutex）由 [SyncEngine] 门面持有后调用——一次同步的生命周期编排留在 Engine。
 *
 * 迁移不变量（与原 [SyncEngine] 内联实现逐条等价）：
 *  1. remote-first（BUG-001）：远端 ack 前不动本地——远端失败保留全部本地状态
 *     （行留在回收站标记下，下次清理重推 DELETE_BOTH，防复活循环）；远端成功后本地
 *     失败由下次镜像同步推导 DELETE_LOCAL 自愈。
 *  2. 仅删除经版本复核且已移入隔离区的对象。
 *  3. CancellationException rethrow 分支保留；收尾 `disconnect()` 由 [CleanupBoundary.withCleanup] 负责
 *     （不变量 14）。失败处理分支整体包在 [CleanupBoundary.handling] 里：有异常正在传播（本次运行的取消、
 *     兜底的原始 Error，以及发布 / 簿记 / 诊断抛出并与之合流后的异常）时，收尾断开的首个 Error 可以
 *     接任非 Error 的在飞异常；其余情况保留在飞异常，两个不同对象时把败者追加为胜者的 suppressed，
 *     这条路径没有单独的断开 WARN。终态发布抛普通异常时也不替换原始异常，只在两个对象不同时追加
 *     发布异常；发布抛出的取消 / Error 按合流规则处理（`docs/specs/sync.md`「收尾断开规则」第 1、2 条）。
 *     没有异常在传播时，断开的普通失败尝试记一次安全 WARN，日志后端正常返回或抛普通异常时保留
 *     已定结果（ADR-028）。
 *  4. 进度上报走传入的 [progressPublisher]（Engine 构造一次并共享的同一实例）。
 */
internal class SyncDeleteExecutor(
    private val syncRelationRepository: SyncRelationRepository,
    private val syncSourceRepository: SyncSourceRepository,
    private val videoRepository: VideoRepository,
    private val playbackRepository: PlaybackRepository,
    private val syncLogRepository: SyncLogRepository,
    private val remoteFileClientFactory: RemoteFileClientFactory,
    private val storagePaths: StoragePaths,
    private val context: Context,
    private val progressPublisher: SyncProgressPublisher,
    private val storagePort: SyncStoragePort,
    private val deleteAuthorizations: DeleteAuthorizations = DeleteAuthorizations(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    private fun getClient(protocol: SyncProtocol): RemoteFileClient =
        remoteFileClientFactory.create(protocol)

    /** 迁自原 [SyncEngine.executeDeleteLocked]（无 relation-mutex 壳，互斥由 Engine 持有）。仅供测试保留；生产入口是 [executeDeleteRunLocked]。 */
    @VisibleForTesting
    suspend fun executeDeleteLocked(relationId: Long, actions: List<SyncAction>): Boolean =
        executeDeleteRunLocked(relationId, actions).outcome == SyncRunOutcome.SUCCESS

    suspend fun executeDeleteRunLocked(
        relationId: Long,
        actions: List<SyncAction>,
        runId: String = UUID.randomUUID().toString(),
        options: DeleteRunOptions = DeleteRunOptions(overallTotalFiles = actions.size),
    ): BothEndsDeleteResult {
        val relation = syncRelationRepository.getById(relationId) ?: return BothEndsDeleteResult(
            SyncRunOutcome.FAILED, RunCounts(notStarted = actions.size, code = SyncErrorCode.DATABASE_ERROR)
        ).also { options.publishCounts(it.counts, it.outcome) }

        val totalActions = actions.size
        val overallTotalFiles = options.overallTotalFiles
        val state = DeleteRunState(totalActions, overallTotalFiles)
        val metrics = DeleteRunMetrics()
        val auditBuffer = DeleteAuditBuffer(syncLogRepository, context, metrics)

        progressPublisher.startRun(
            options.runOwner,
            SyncProgress(
                isRunning = true,
                totalFiles = overallTotalFiles,
                stageTotalFiles = totalActions,
                phase = SyncPhase.DELETING,
                relationId = relationId,
                relationName = relation.name,
                localBasePath = relation.localBasePath,
                startTimeMs = System.currentTimeMillis(),
                deleteRunId = runId,
            ),
        )

        // Credential resolution fails closed (MISSING / UNCERTAIN) as a SyncException. It
        // used to run outside the guarded block, so the relation outcome, progress and sync
        // log never recorded that failure. Same guarded scope as SyncRemoteScanner.
        var client: RemoteFileClient? = null
        var terminalResult: BothEndsDeleteResult? = null
        // 终态簿记是 best-effort（ADR-024 / ADR-027）：写入抛普通异常时由 [bestEffort] 尝试记安全
        // 日志，日志调用返回后继续。本包装捕获后立即重抛、不另加保护：逃出的 CE / Error 与日志
        // 后端逃出的异常都原样外抛、交给所在边界处理，后果按调用点不同，见 `docs/specs/sync.md`
        // 「收尾断开规则」第 4 条与「删除执行器」段。捕获之后、重抛之前不得插入挂起调用
        // （ADR-031 残余风险 (1)）。
        suspend fun bookkeeping(label: String, operation: suspend () -> Unit) {
            runCatching { bestEffort(label, operation) }.exceptionOrNull()?.let { throw it }
        }
        // 执行体与失败处理分支都跑在收尾边界内（[CleanupBoundary.withCleanup]，不变量 14）：逃出处理分支的
        // 异常在收尾断开之前记下，断开的首个 Error 可以接任它，其余断开异常只挂在它下面；没有异常在
        // 传播时，断开的普通失败由守卫尝试记一次安全 WARN，日志后端正常返回或抛普通异常时保留已定
        // 结果（ADR-028），断开自己的取消原样传播；断开抛 Error 且本轮已产出终态时记安全诊断并
        // 交付已构造回执，避免丢弃已归并的复核码与计数。
        return try {
            CleanupBoundary.withCleanup(DISCONNECT_LABEL, { client?.disconnect() }) run@{
                try {
                    // A missing source row is a structured failure, not a silent early return: the guarded
                    // path below is what resets the published isRunning/DELETING progress.
                    val (source, revision) = syncSourceRepository.getByIdWithRevision(relation.syncSourceId)
                        ?: throw SyncException(SyncErrorCode.DATABASE_ERROR, SyncOperation.DELETE)
                    val activeClient = getClient(source.protocol)
                    client = activeClient
                    val connectStart = System.nanoTime()
                    try {
                        activeClient.connect(source, relation.remotePath)
                    } finally {
                        metrics.connectNanos.addAndGet(System.nanoTime() - connectStart)
                    }

                    val laneCount = minOf(deleteLaneCount(source.protocol), totalActions)
                    if (laneCount > 0) {
                        val target = DeleteRunTarget(
                            relation, source, DeleteEndpoint.from(source, revision, relation), runId,
                        )
                        val ports = DeleteRunPorts(
                            videoRepository, playbackRepository, remoteFileClientFactory,
                            storagePaths, progressPublisher, storagePort, deleteAuthorizations,
                        )
                        val session = DeleteRunSession(target, activeClient, state, metrics, auditBuffer, ports)
                        runConcurrentLanes(actions, laneCount, session)
                    }

                    val completedActions = state.completed.get()
                    val failedActions = state.failed.get()
                    val uncertainActions = state.uncertain.get()
                    val reviewCode = state.reviewCode.get()
                    val noActionRecorded = completedActions == 0 && failedActions == 0 && uncertainActions == 0
                    val stageFailedBeforeAnyAction = totalActions > 0 && noActionRecorded
                    if (stageFailedBeforeAnyAction && reviewCode != null) {
                        throw SyncException(reviewCode, SyncOperation.DELETE)
                    }

                    auditBuffer.flushAll()
                    DebugLogger.i(TAG, metrics.format(totalActions, laneCount))

                    val allOk = completedActions == totalActions && reviewCode == null
                    val continueToFollowUp = allOk && options.hasFollowUp
                    val runOutcome = if (allOk) SyncRunOutcome.SUCCESS else SyncRunOutcome.PARTIAL_FAILED
                    val result = BothEndsDeleteResult(runOutcome, state.counts())
                    options.publishCounts(result.counts, result.outcome)

                    progressPublisher.finishDelete(
                        completedFiles = completedActions,
                        failedFiles = failedActions,
                        uncertainFiles = uncertainActions,
                        totalFiles = overallTotalFiles,
                    ) { base ->
                        base.copy(
                            isRunning = continueToFollowUp,
                            phase = when {
                                continueToFollowUp -> SyncPhase.DELETING
                                allOk -> SyncPhase.COMPLETED
                                else -> SyncPhase.PARTIAL_FAILED
                            },
                            remoteDeleteReviewCode = reviewCode,
                            deleteRunId = runId,
                            relationId = relationId,
                            relationName = relation.name,
                            localBasePath = relation.localBasePath,
                        )
                    }

                    if (!continueToFollowUp) {
                        // F02: 结构化终态入库——部分失败与成功可区分，失败数为展示所需最小计数。
                        val outcome = if (allOk) {
                            SyncOutcome(SyncOutcome.Status.SUCCESS)
                        } else {
                            SyncOutcome(
                                SyncOutcome.Status.PARTIAL_FAILED,
                                errorCode = reviewCode?.name,
                                failedCount = failedActions.takeIf { uncertainActions == 0 },
                            )
                        }
                        // 终态簿记是 best-effort（ADR-024 / ADR-027）：删除结果在此之前已经定下。写入抛普通
                        // 异常时尝试记安全日志，日志调用返回后继续尝试下一笔。两笔写入互不依赖：后一笔调用要等
                        // 前一笔正常回到调用点，两次调用都返回后才构造结果。逃出的异常（簿记的 CE / Error、
                        // 日志后端逃出的异常）不在本分支处理：取消分支、通用失败分支与致命兜底各在下方接手，
                        // 通用失败分支的码取自它收到的 SyncException，未分类才是 UNKNOWN
                        // （`docs/specs/sync.md`「收尾断开规则」第 4 条与「删除执行器」段）。
                        bookkeeping(LASTSYNC_BOOKKEEPING) {
                            syncRelationRepository.updateLastSync(relationId, outcome)
                        }
                        bookkeeping("old-log pruning") {
                            syncLogRepository.clearOldLogs()
                        }
                    }
                    terminalResult = result
                    return@run result
                } catch (e: CancellationException) {
                    options.publishCounts(state.counts(), SyncRunOutcome.CANCELLED)
                    // 整个取消处理分支包在 [CleanupBoundary.handling] 里（不变量 14）：先在 NonCancellable 下
                    // 冲刷已完成审计，再发布终态与快照。普通异常挂在本次取消之下，取消不被替换；快照抛出的取消
                    // 同样挂在它下面，Error 则接任。块正常返回后由下方重抛原始取消（CE-first）。
                    CleanupBoundary.handling(e) {
                        auditBuffer.flushAll(checkActiveAfter = false)
                        val completedActions = state.completed.get()
                        val reviewCode = state.reviewCode.get()
                        progressPublisher.finishDelete(
                            completedFiles = completedActions,
                            failedFiles = state.failed.get(),
                            uncertainFiles = state.uncertain.get(),
                            totalFiles = overallTotalFiles,
                        ) { base ->
                            base.copy(
                                phase = SyncPhase.CANCELLED,
                                remoteDeleteReviewCode = reviewCode,
                                deleteRunId = runId,
                                relationId = relationId,
                                relationName = relation.name,
                                localBasePath = relation.localBasePath,
                            )
                        }
                        // F02: 取消收尾是**有限操作数**的 best-effort（单条 UPDATE；NonCancellable
                        // 只保证在已取消协程内仍能执行这一条写入）——它不承诺取消等待时间有上界。
                        // 快照的普通失败不改变取消语义（吞掉）；它抛出的取消 / Error 交给 handling 合流。
                        runCatching {
                            withContext(NonCancellable) {
                                syncRelationRepository.updateLastSync(
                                    relationId,
                                    SyncOutcome(SyncOutcome.Status.CANCELLED, errorCode = reviewCode?.name)
                                )
                            }
                        }.onFailure { failure ->
                            if (failure is CancellationException || failure is Error) throw failure
                        }
                    }
                    throw e
                } catch (e: Exception) {
                    // 整个失败处理分支包在 [CleanupBoundary.handling] 里（不变量 14）：先冲刷已入队审计，
                    // 再转换终态、后断开。FAILED 发布与簿记期间抛出的异常先与本轮失败合流——发布抛普通异常
                    // 时不替换本轮失败（只在两个对象不同时追加，业务码保留）；发布抛出的取消 / Error 接任、
                    // 原失败挂在它下面。随后收尾断开的 Error 只在此时 primary 非 Error 时接任。
                    // 依据 `docs/specs/sync.md`「收尾断开规则」第 1、2 条与「删除执行器」段。
                    CleanupBoundary.handling(e) {
                        auditBuffer.flushAll()
                        val exceptionCode = (e as? SyncException)?.code
                        val reviewCode = state.mergedReviewCode(
                            exceptionCode?.takeIf { it == SyncErrorCode.SCAN_QUARANTINE_BLOCKED }
                        )
                        val code = state.mergedReviewCode(exceptionCode) ?: SyncErrorCode.UNKNOWN
                        val counts = state.counts(code)
                        val outcome = decidedOutcome(false, counts, totalActions)
                        options.publishCounts(counts, outcome)
                        val completedActions = state.completed.get()
                        progressPublisher.finishDelete(
                            completedFiles = completedActions,
                            failedFiles = state.failed.get(),
                            uncertainFiles = state.uncertain.get(),
                            totalFiles = overallTotalFiles,
                        ) { base ->
                            base.copy(
                                phase = outcome.progressPhase(),
                                remoteDeleteReviewCode = reviewCode,
                                deleteRunId = runId,
                                relationId = relationId,
                                relationName = relation.name,
                                localBasePath = relation.localBasePath,
                            )
                        }
                        // F02: 结构化终态入库（FAILED / PARTIAL_FAILED + 错误码原样持久化），不再写文案。
                        // best-effort：本轮失败在此之前已经定下，簿记写失败时尝试记安全日志，日志调用返回后
                        // 继续——不遮蔽真正的错误码、也不把失败结果变成异常外抛（文件两端的删除结果不会
                        // 因此改变）。簿记或日志后端逃出的异常交给 handling 与原失败合流，其后的历史行与
                        // 结果构造不再执行（`docs/specs/sync.md`「收尾断开规则」第 1 条与「删除执行器」段）。
                        bookkeeping(LASTSYNC_BOOKKEEPING) {
                            syncRelationRepository.updateLastSync(
                                relationId,
                                SyncOutcome(
                                    outcome.outcomeStatus(),
                                    errorCode = code.name
                                )
                            )
                        }
                        bookkeeping("delete history bookkeeping") {
                            syncLogRepository.log(
                                action = "DELETE_BOTH",
                                relativePath = "",
                                status = "FAILED",
                                dryRun = false,
                                errorMessage = syncErrorMessage(e, context)
                            )
                        }
                        BothEndsDeleteResult(outcome, counts).also { terminalResult = it }
                    }
                } catch (e: Throwable) {
                    // P2-9（opus 复审，与 SyncDownloadPipeline H1 同构）：非 Exception 的
                    // Throwable（OOM/LinkageError 等）兜底。无此分支时未捕获 Error 会经默认
                    // CoroutineExceptionHandler 交线程 uncaughtExceptionHandler 杀进程，且
                    // progressPublisher 的 isRunning/DELETING 永不复位（页面永卡删除中）。
                    // CE 已在上层先行传播；兜底优先保留已归并的复核码，无复核码才回退 UNKNOWN，
                    // 复位进度终态后返回 FAILED（致命兜底不按完成计数升级为 PARTIAL_FAILED，
                    // `docs/specs/sync.md`「致命兜底」；与引擎失败终态的计数对齐留待后续）。
                    // 从诊断第一行起就在 [CleanupBoundary.handling] 的保护下（不变量 14）：诊断、审计冲刷、
                    // 终态发布、快照、回执构造再抛出的任何异常都挂在这个 Error 之下（较早的 Error 胜出）；
                    // 只有兜底走到正常返回才交回结果 + 复核码/UNKNOWN。
                    CleanupBoundary.handling(e) {
                        auditBuffer.flushAll(checkActiveAfter = false)
                        val completedActions = state.completed.get()
                        val reviewCode = state.reviewCode.get()
                        val code = reviewCode ?: SyncErrorCode.UNKNOWN
                        val counts = state.counts(code)
                        options.publishCounts(counts, SyncRunOutcome.FAILED)
                        DebugLogger.e(TAG, SyncSafeLog.failure("DELETE_BOTH", e))
                        progressPublisher.finishDelete(
                            completedFiles = completedActions,
                            failedFiles = state.failed.get(),
                            uncertainFiles = state.uncertain.get(),
                            totalFiles = overallTotalFiles,
                        ) { base ->
                            base.copy(
                                phase = SyncPhase.FAILED,
                                remoteDeleteReviewCode = reviewCode,
                                deleteRunId = runId,
                                relationId = relationId,
                                relationName = relation.name,
                                localBasePath = relation.localBasePath,
                            )
                        }
                        // 同取消收尾：快照的普通失败不改变兜底语义（吞掉）；取消 / Error 交给 handling 合流。
                        runCatching {
                            withContext(NonCancellable) {
                                syncRelationRepository.updateLastSync(
                                    relationId,
                                    SyncOutcome(
                                        SyncOutcome.Status.FAILED,
                                        errorCode = code.name
                                    )
                                )
                            }
                        }.onFailure { failure ->
                            if (failure is CancellationException || failure is Error) throw failure
                        }
                        BothEndsDeleteResult(SyncRunOutcome.FAILED, counts).also { terminalResult = it }
                    }
                } finally {
                    // 清理删除授权先于断开（按资源所有权嵌套）：这里只清本层的授权，外圈的收尾断开随后执行；
                    // 无论执行体如何退出，两步都会被尝试。
                    deleteAuthorizations.clear()
                }
            }
        } catch (e: CancellationException) {
            if (terminalResult != null && options.hasFollowUp) {
                options.publishCounts(state.counts(), SyncRunOutcome.CANCELLED)
                progressPublisher.finishDelete(
                    completedFiles = state.completed.get(),
                    failedFiles = state.failed.get(),
                    uncertainFiles = state.uncertain.get(),
                    totalFiles = overallTotalFiles,
                ) { base ->
                    base.copy(
                        phase = SyncPhase.CANCELLED,
                        remoteDeleteReviewCode = state.reviewCode.get(),
                        deleteRunId = runId,
                        relationId = relationId,
                        relationName = relation.name,
                        localBasePath = relation.localBasePath,
                    )
                }
            }
            throw e
        } catch (e: Throwable) {
            val produced = terminalResult ?: throw e
            runCatching { DebugLogger.e(TAG, SyncSafeLog.failure(DISCONNECT_LABEL, e)) }
            produced
        }
    }

    private suspend fun runConcurrentLanes(
        actions: List<SyncAction>,
        laneCount: Int,
        session: DeleteRunSession,
    ) {
        val lanes = List(laneCount) { laneIndex -> DeleteLane(laneIndex, session) }
        var escaping: Throwable? = null
        try {
            runCatching {
                // 阶段 A（只读共同准备，并行）：全部 lane 建连与递归只读隔离区校验完成前，不做任何远端变更。
                coroutineScope {
                    val prepareScope = this
                    lanes.forEach { lane ->
                        prepareScope.launch(ioDispatcher) { lane.prepare(prepareScope) }
                    }
                }
                if (session.state.halted.get()) return@runCatching
                val readyLanes = lanes.filter { it.isReady }
                if (readyLanes.none { it.laneIndex == 0 }) return@runCatching
                // 阶段 A 全部通过后，由 lane 0 顺序创建缺失的 `<runId>/lane-<n>` 子目录，避免并发 mkdir 竞争。
                ensureQuarantineLanes(session, readyLanes)
                if (session.state.halted.get()) return@runCatching
                // 进入消费前每条就绪 lane 在各自连接上复核自己的独立子目录为空。
                coroutineScope {
                    val verifyScope = this
                    readyLanes.forEach { lane ->
                        verifyScope.launch(ioDispatcher) { lane.verifyOwnQuarantineLaneEmpty(verifyScope) }
                    }
                }
                if (session.state.halted.get()) return@runCatching
                // 阶段 B（派发与消费）：所有已就绪 lane 均完成独立子目录校验后才入队并启动消费。
                val actionChannel = Channel<SyncAction>(Channel.UNLIMITED)
                for (action in actions) actionChannel.trySend(action)
                actionChannel.close()
                coroutineScope {
                    val workerScope = this
                    readyLanes.forEach { lane ->
                        workerScope.launch(ioDispatcher) {
                            lane.consumePrepared(workerScope, actionChannel)
                        }
                    }
                }
            }.getOrElse {
                escaping = it
                throw it
            }
        } finally {
            finalizeSiblingLanes(lanes, escaping, session)
        }
    }

    private suspend fun ensureQuarantineLanes(
        session: DeleteRunSession,
        readyLanes: List<DeleteLane>,
    ) {
        val remote = session.lane0Client as? QuarantinedRemoteDelete ?: return
        val start = System.nanoTime()
        try {
            remote.ensureDeleteQuarantineLanes(session.runId, readyLanes.map { it.laneIndex })
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            currentCoroutineContext().ensureActive()
            val mapped = (e as? SyncException)
                ?: SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE, cause = e)
            session.state.halt(mapped.code)
            throw mapped
        } finally {
            session.metrics.sessionInitNanos.addAndGet(System.nanoTime() - start)
        }
    }

    private suspend fun finalizeSiblingLanes(
        lanes: List<DeleteLane>,
        escaping: Throwable?,
        session: DeleteRunSession,
    ) {
        var primary = escaping
        for (lane in lanes) {
            val closeError = runCatching { lane.closeOwnedClient(primary) }.exceptionOrNull()
            if (closeError != null) primary = closeError
        }
        val closeFailure = session.takeSiblingCloseFailure()
        // 兄弟 lane 工作体正常结束、仅 disconnect() 抛 CE 时不取消外层也不把终态误判为 CANCELLED；
        // 存在在飞异常（按 CleanupBoundary 合流）或断开本身抛 Error 时交给外层收尾边界。
        if (closeFailure != null && (primary != null || closeFailure is Error)) {
            CleanupBoundary.finish(primary, "DELETE_BOTH lane close") { throw closeFailure }
        }
        if (primary != null && primary !== escaping) throw primary
    }

    /**
     * 终态簿记（relation.lastSync 快照 / 旧日志清理 / DELETE_BOTH 历史行）是 best-effort（ADR-024 /
     * ADR-025 / ADR-027）：删除结果在此之前已经定下。写入抛 CE 时直接重抛，Error 越过 catch；
     * 写入抛普通异常时尝试写一条安全日志（SyncSafeLog：仅异常类名/码），日志调用返回才回到调用点
     * 继续执行——此时本轮真正的错误码与已定结果不因这次写失败改变。CE / Error / 日志后端逃出的
     * 异常交给所在边界，后果按调用点不同，见 `docs/specs/sync.md`「收尾断开规则」第 4 条与
     * 「删除执行器」段。CE-first：簿记自身抛出的 CancellationException 原样传播（不吞、不记为
     * 失败）——调用点都不在取消收尾中。取消收尾与致命兜底里的快照语义不同（NonCancellable；
     * 普通写失败静默，快照的 CE / Error 交回所在 handling 合流），不共用本 helper。
     */
    private suspend fun bestEffort(label: String, operation: suspend () -> Unit) {
        try {
            operation()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DebugLogger.w(TAG, SyncSafeLog.failure(label, e))
        }
    }

    companion object {
        private const val TAG = "SyncEngine"
        // lastSync 快照簿记的安全日志标签（ADR-024 / ADR-027）；成功 / 部分失败分支与通用失败分支共用。
        private const val LASTSYNC_BOOKKEEPING = "lastSync bookkeeping"
        // 收尾断开交给 [CleanupBoundary.withCleanup] 时的标签：没有异常在传播时，断开的普通失败按它
        // 尝试记一次安全 WARN，日志后端正常返回或抛普通异常时继续（ADR-028，
        // `docs/specs/sync.md`「收尾断开规则」第 3 条）。
        private const val DISCONNECT_LABEL = "DELETE_BOTH disconnect"
    }
}


/** Shared local phase for synchronization actions. Caller holds the storage lock. */
internal suspend fun removeSyncLocalCopy(
    port: SyncStoragePort,
    repository: VideoRepository,
    id: Long,
    intent: RemovalIntent,
): SyncErrorCode? {
    when (val outcome = port.removeLocalFiles(id, intent)) {
        DeleteOutcome.NoRow -> return null
        DeleteOutcome.Changed -> return SyncErrorCode.STORAGE_ERROR
        is DeleteOutcome.Failed -> return outcome.code
        DeleteOutcome.Removed, DeleteOutcome.AlreadyMissing -> Unit
    }
    return try {
        repository.deleteMediaRecord(id)
        null
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        SyncErrorCode.DATABASE_ERROR
    }
}
