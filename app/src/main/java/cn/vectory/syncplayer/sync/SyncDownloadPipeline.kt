package cn.vectory.syncplayer.sync

import android.content.Context
import android.util.Log
import cn.vectory.syncplayer.data.local.dao.VideoItemDao
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncOutcome
import cn.vectory.syncplayer.data.model.SyncProgress
import cn.vectory.syncplayer.data.model.SyncRelation
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.data.repository.SyncLogRepository
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.data.repository.SyncSourceCredentialUncertainException
import cn.vectory.syncplayer.data.repository.SyncSourceRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.debug.DebugLogger
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import cn.vectory.syncplayer.storage.StoragePaths
import cn.vectory.syncplayer.storage.TmpProbeState
import cn.vectory.syncplayer.ui.util.extractParentPath
import cn.vectory.syncplayer.ui.util.isImageFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 下载主管线（DOWNLOAD/更新 + DELETE_LOCAL tail，从 [SyncEngine] 上帝类渐进拆分，
 * plan 12.2.0 Task 7）。
 *
 * 职责：原 `SyncEngine.executeSyncLocked` 的完整执行体——空间预检副作用分支、
 * 并发下载（AND-010 通道级客户端复用：W = [MAX_CONCURRENCY] 个长驻 lane 各持一个 client
 * 从 Channel 消费 action；E5 重连重试 / E9 逐文件空间复检 / 两阶段提交 sink /
 * 可读性探针回滚 / NonCancellable 取消清理）与 DELETING 阶段的 DELETE_LOCAL tail。
 *
 * 双层互斥（`storageOperationMutex` + relation mutex）由 [SyncEngine]
 * 门面持有后调用——一次同步的生命周期编排（pending mark/finalize/NonCancellable 清理）
 * 留在 Engine。
 *
 * 迁移不变量（与原 [SyncEngine] 内联实现逐字符等价）：
 *  - 重试白名单 [RETRYABLE_CODES]（P1-2）与 E5 重试前重连；
 *  - 无 DB 行的 DELETE_LOCAL 计成功（本地已不存在即已删除）；
 *  - CancellationException 先传播（worker 内 NonCancellable 清理；逐文件动作交上的 CE 在 lane 出口关闭开始之前
 *    就取消 worker scope，lane 出口只对最终胜出的 CE 取消）；
 *  - dry-run 语义不变（本类只执行，计划由 [SyncRemoteScanner] 产出）；
 *  - 空间检查走 [SyncSpaceChecker]；
 *  - 进度/计数上报走传入的 [progressPublisher]（Engine 构造一次并共享的同一实例）；
 *  - 存储删除原语复用 Task 5 的 [SyncDeleteExecutor]。
 */
internal class SyncDownloadPipeline(
    private val syncRelationRepository: SyncRelationRepository,
    private val syncSourceRepository: SyncSourceRepository,
    private val videoRepository: VideoRepository,
    private val playbackRepository: PlaybackRepository,
    private val syncLogRepository: SyncLogRepository,
    private val videoMetadataExtractor: VideoMetadataExtractor,
    private val imageMetadataExtractor: ImageMetadataExtractor,
    private val remoteFileClientFactory: RemoteFileClientFactory,
    private val storagePaths: StoragePaths,
    private val context: Context,
    private val progressPublisher: SyncProgressPublisher,
    private val deleteExecutor: SyncDeleteExecutor,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    // 存储端口（外部 SD v2 任务包 B）：所有卷相关决策（目标卷选择/空间/三阶段写/
    // CAS 提交/离线卷停派）经由该抽象。必填：由 Engine 注入与其探针共享的同一实例
    // （默认卷快照/目标选择/CAS 提交一致性）；测试显式传入。
    // Stage 7b：管线不再持有 MediaFileStore / Lazy<MediaFileStore>——store 只经本端口触达。
    internal val storagePort: SyncStoragePort,
    private val videoItemDao: VideoItemDao? = null
) {

    /** 按卷空间预约账本（内部卷 3 lane 并发下保证 E9 复检 + 预约总量不超卖）。 */
    private val volumeReservation = VolumeSpaceReservation()

    private val spaceChecker = SyncSpaceChecker()

    /**
     * 重试前断开已异常退出（抛出 CE / Error）的 client 登记簿。[connectWithRetry] 属于外层类、看不到 lane 的
     * 所有权（`Lane.laneClient`），只能在这里登记；拥有它的 lane 退出时据此跳过对它的二次关闭——那次断开
     * 已经是该实例的最后一次释放。条目要么在断开正常结束时撤回，要么被拥有它的 lane 在退出时取走。
     *
     * 登记按**引用身份**比较：工厂契约只要求每次返回新对象，并不禁止值相等的实现。若按 equals / hashCode
     * 查找，同一轮里两条 lane 各自拿到、值相等的 client 会共用一条登记——B 的 lane 退出取走的是 A 的登记
     * （B 漏关），而 A 那次断开已经是它的最后释放，lane 退出又对它 close 一次。
     * 集合线程安全（lane 并发增删；不迭代，逐操作同步即可）。
     */
    private val abortedRetryDisconnects: MutableSet<RemoteFileClient> =
        Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap<RemoteFileClient, Boolean>()))

    private fun getClient(protocol: SyncProtocol): RemoteFileClient = remoteFileClientFactory.create(protocol)

    private suspend fun extractMetadata(entity: VideoItemEntity) {
        if (isImageFile(entity.fileName)) {
            imageMetadataExtractor.extractAndSave(entity)
        } else {
            videoMetadataExtractor.extractAndSave(entity)
        }
    }

    /**
     * BUG-007：单次下载尝试的三阶段提交状态。清理语义据此分派：
     *  - [NOT_FINALIZED]：本尝试未进入 finalize——磁盘提交面未被本尝试触碰，旧 final 必然完好，绝不删；
     *  - [FINALIZE_UNCERTAIN]：已进入 finalize、未取得 true 确认——由三态 tmp 探测收束；
     *  - [COMMITTED]：finalize 返回 true——final=新内容，可安全删。
     */
    private enum class AttemptPhase { NOT_FINALIZED, FINALIZE_UNCERTAIN, COMMITTED }

    /**
     * BUG-010：初始建连纳入 P1-2 白名单重试（与单文件下载重试同参：3 次、
     * `delay(1000L * attempt)`、[isRetryableSyncException] 白名单、终态码立即抛）。
     * 失败的 connect 可能残留半建连状态，重试前按 E5 语义先 disconnect（经 CleanupBoundary：
     * 普通断开失败尝试记一次安全 WARN，边界正常返回才退避重试；断开或日志后端抛 CE / Error 时
     * 中止重连并穿过 lane 边界，见 `docs/specs/sync.md`「收尾断开规则」第 3 条与「下载 lane 与入口终态」）。
     * CE 不重试；终态码（AUTH/ACCESS/...）立即上抛由外层计一次失败——
     * connect 重试预算与下载重试预算独立，失败计数不放大。
     */
    private suspend fun connectWithRetry(
        client: RemoteFileClient,
        source: SyncSource,
        remotePath: String
    ) {
        var attempt = 0
        while (true) {
            attempt++
            // 判活：上一次尝试的断开在 NonCancellable 里做完、所有权交接完之后正常回到这里，Job 可能
            // 已被取消——协程框架不会再主动抛 CE。下一次建连（业务）之前先判活：已取消的 lane 不进入
            // 这一次 connect。检查在 try 之前，它抛出的取消不进下面的建连 catch，由调用侧的逐文件
            // CE 边界原样上抛（红线 2）。
            currentCoroutineContext().ensureActive()
            try {
                client.connect(source, remotePath)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isRetryableSyncException(e) || attempt >= 3) throw e
                // 已选定下一次 connect 尝试：旧尝试已消费，断开没有 primary——普通断开失败尝试记一次
                // 安全 WARN，边界正常返回才退避重试；断开或日志后端抛 CE / Error 时中止重连并穿过
                // lane 边界（`docs/specs/sync.md`「收尾断开规则」第 3 条与「下载 lane 与入口终态」）。
                // 这里看不到 lane 的所有权：先登记为「已解除」、边界正常返回才撤回——断开异常退出时
                // lane 退出不会再关它一次。
                abortedRetryDisconnects.add(client)
                CleanupBoundary.finish(null, "connect retry disconnect") { releaseClient { client.disconnect() } }
                abortedRetryDisconnects.remove(client)
                delay(1000L * attempt)
            }
        }
    }

    /** 迁自原 [SyncEngine.executeSyncLocked]（无 relation-mutex 壳，互斥由 Engine 持有）。 */
    suspend fun executeSyncLocked(
        relationId: Long,
        toDownload: List<SyncAction>,
        toDelete: List<SyncAction>,
        relationName: String = "",
        localBasePath: String = "",
        removeMirrorCopies: (suspend (MirrorRemovalResult) -> Unit)? = null,
        publishCounts: (RunCounts) -> Unit = {},
        confirmedPlan: ConfirmedMirrorPlan? = null,
        verifiedConfiguration: VerifiedMirrorConfiguration? = null,
        runOwner: Any? = null,
        priorDoneCount: Int = 0,
    ): Boolean {
        val input = RunInput(
            PendingSyncTask(relationId, relationName, localBasePath, toDownload, toDelete),
            removeMirrorCopies, publishCounts, confirmedPlan, verifiedConfiguration, runOwner, priorDoneCount,
        )
        val run = prepareRun(input) ?: return false

        return try {
            run.runMirrorRemoval()
            run.enterDownloadPhase()
            run.runVolumeLanes()
            run.finishRun()
        } catch (e: CancellationException) {
            run.finishCancellation(e)
        } catch (e: Exception) {
            run.finishException(e)
        } catch (e: Throwable) {
            run.finishFatal(e)
        } finally {
            run.publishRunCounts()
        }
    }

    private data class RunInput(
        val task: PendingSyncTask,
        val removeMirrorCopies: (suspend (MirrorRemovalResult) -> Unit)?,
        val publishCounts: (RunCounts) -> Unit,
        val confirmedPlan: ConfirmedMirrorPlan?,
        val verifiedConfiguration: VerifiedMirrorConfiguration?,
        /** 本轮运行帧的持有者标记；由引擎按 RunKey 传入，供运行中断后的收尾辨认。 */
        val runOwner: Any?,
        /** 同一统一运行中前置 DELETE_BOTH 阶段已完成的动作数（默认 0）。 */
        val priorDoneCount: Int = 0,
    ) {
        val overallTotalActions: Int = priorDoneCount + task.toDownload.size + task.toDelete.size

        fun reportWithoutStarting(code: SyncErrorCode) = publishCounts(RunCounts(
            done = priorDoneCount, held = task.toDelete.size, notStarted = task.toDownload.size, code = code,
        ))
    }

    private class WriteInput(
        val localRelPath: String,
        val fileName: String,
        val existingRef: SyncStorageRef?,
        val expected: RemoteDownloadVersion?,
        val expectedDataset: String?,
    )

    private suspend fun prepareRun(input: RunInput): Run? {
        val (relationId, relationName, localBasePath, toDownload, toDelete) = input.task
        val verifiedConfiguration = input.verifiedConfiguration
        DebugLogger.i(TAG, "同步开始: relationId=$relationId, 待下载=${toDownload.size}, 待删除=${toDelete.size}")
        val relation = verifiedConfiguration?.relation ?: syncRelationRepository.getById(relationId)
        if (relation == null) {
            input.reportWithoutStarting(SyncErrorCode.DATABASE_ERROR)
            if (input.priorDoneCount > 0) {
                finishPreflightFailure(input, relationName, localBasePath, SyncErrorCode.DATABASE_ERROR)
            }
            return null
        }
        val name = relationName.ifEmpty { relation.name }
        val basePath = localBasePath.ifEmpty { relation.localBasePath }
        return resolveSource(input, relation, name, basePath)?.let { source ->
            val targets = resolveTargets(input, relation)
            if (passesPreflight(input, targets, name, basePath)) {
                Run(input, relation, source, name, basePath, targets).also { it.publishInitialFrame() }
            } else null
        }
    }

    private suspend fun resolveSource(
        input: RunInput,
        relation: SyncRelation,
        name: String,
        basePath: String,
    ): SyncSource? {
        return try {
            val source = input.verifiedConfiguration?.source ?: syncSourceRepository.getById(relation.syncSourceId)
            if (source == null) {
                input.reportWithoutStarting(SyncErrorCode.DATABASE_ERROR)
                if (input.priorDoneCount > 0) {
                    finishPreflightFailure(input, name, basePath, SyncErrorCode.DATABASE_ERROR)
                }
            }
            source
        } catch (e: SyncSourceCredentialUncertainException) {
            input.reportWithoutStarting(e.code)
            recordSyncFailure(input.task.relationId, name, basePath, e, partial = input.priorDoneCount > 0)
            null
        }
    }

    private suspend fun resolveTargets(input: RunInput, relation: SyncRelation): List<SyncVolumeTarget> {
        val confirmedPlan = input.confirmedPlan
        // 外部 SD v2：每轮同步在 storageOperationMutex 内对默认卷做一次快照（Engine
        // 持锁后调用本方法）。existing 行按其自身 volumeId 选目标——切换默认卷只影响
        // 新文件；legacy 端口无卷列，全部解析为内部卷（与旧行为等价）。
        val defaultTarget = confirmedPlan?.preview?.scope?.defaultVolume ?: storagePort.snapshotDefaultVolume()
        return input.task.toDownload.map { action ->
            val confirmedLocal = confirmedPlan?.preview?.rows?.getValue(action.selectionKey)?.local
            if (confirmedLocal != null) return@map when (confirmedLocal) {
                LocalPlanVersion.Missing -> defaultTarget
                is LocalPlanVersion.Ready -> SyncVolumeTarget(confirmedLocal.snapshot.ref.volumeId)
                is LocalPlanVersion.Pending -> SyncVolumeTarget(confirmedLocal.row.volumeId)
            }
            val rel = storagePaths.toLocalRelativePath(relation.localBasePath, action.relativePath)
            val existingRow = videoRepository.getByRelativePathAndRelationId(rel, input.task.relationId)
            val ref = existingRow?.let { storagePort.resolveRef(it.id) }
            ref?.let { SyncVolumeTarget(it.volumeId) } ?: defaultTarget
        }
    }

    private suspend fun passesPreflight(
        input: RunInput,
        targets: List<SyncVolumeTarget>,
        name: String,
        basePath: String,
    ): Boolean {
        // 空间预检按卷分组（溢出降级、诊断日志在 SyncSpaceChecker）；任何卷
        // Insufficient/Unavailable 都中止整轮（沿用旧“预检失败即中止”语义，
        // fail-closed：不允许部分卷放行后中途耗尽）。
        return when (val spaceCheck = spaceChecker.checkSpaceByVolume(input.task.toDownload, targets, storagePort)) {
            is SyncSpaceChecker.VolumeResult.Insufficient -> {
                input.reportWithoutStarting(SyncErrorCode.INSUFFICIENT_SPACE)
                DebugLogger.e(TAG, "空间不足(volume 索引=${spaceCheck.volumeIndex})，中止同步")
                finishPreflightFailure(input, name, basePath, SyncErrorCode.INSUFFICIENT_SPACE)
                false
            }
            is SyncSpaceChecker.VolumeResult.Unavailable -> {
                input.reportWithoutStarting(spaceCheck.code)
                DebugLogger.e(TAG, "卷不可用，中止同步")
                finishPreflightFailure(input, name, basePath, spaceCheck.code)
                false
            }
            is SyncSpaceChecker.VolumeResult.Ok -> true
        }
    }

    private suspend fun finishPreflightFailure(
        input: RunInput,
        name: String,
        basePath: String,
        code: SyncErrorCode,
    ) {
        val relationId = input.task.relationId
        val partial = input.priorDoneCount > 0
        // F02: 结构化终态入库（FAILED / PARTIAL_FAILED + 错误码），不再拼文案；文案由展示层映射。
        bestEffort(LASTSYNC_BOOKKEEPING) {
            syncRelationRepository.updateLastSync(
                relationId,
                SyncOutcome(
                    if (partial) SyncOutcome.Status.PARTIAL_FAILED else SyncOutcome.Status.FAILED,
                    errorCode = code.name,
                ),
            )
        }
        progressPublisher.value = if (partial) {
            progressPublisher.value.copy(
                isRunning = false,
                phase = SyncPhase.PARTIAL_FAILED,
                completedFiles = input.priorDoneCount,
                totalFiles = input.overallTotalActions,
                relationId = relationId,
                relationName = name,
                localBasePath = basePath,
                completedPaths = progressPublisher.completedPathsSnapshot(),
            )
        } else {
            SyncProgress(
                isRunning = false, phase = SyncPhase.FAILED, relationId = relationId,
                relationName = name, localBasePath = basePath,
            )
        }
    }

    /**
     * 派生簿记（relation.lastSync 快照 / sync_log 历史行 / 旧日志清理）是 best-effort
     * （ADR-024 / ADR-025 / ADR-027）：它们都不参与文件与条目行的提交。写入抛 CE 时直接重抛，
     * Error 越过 catch。写入抛普通异常时尝试写一条安全日志（SyncSafeLog：仅异常类名/码），
     * 日志调用返回才回到调用点继续执行，日志调用逃出的异常交给所在边界处理。逃出的异常在各
     * 调用点的后果不同，这里不写统一结论，见 `docs/specs/sync.md`「收尾断开规则」第 4 条与
     * 「下载 lane 与入口终态」。
     * CE-first：簿记自身抛出的 CancellationException 原样传播（不吞、不记为失败）——
     * 调用点都不在取消收尾中，调用方若被取消必须照常得知。取消收尾点 finishCancellation
     * 语义不同（NonCancellable；快照正常、抛普通异常或抛 CE 时重抛收到的原 CE，快照的 Error
     * 直接离开，见 `docs/specs/sync.md`「下载 lane 与入口终态」），不共用本 helper。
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

    private inner class Run(
        private val input: RunInput,
        private val relation: SyncRelation,
        private val source: SyncSource,
        val name: String,
        val basePath: String,
        private val actionTargets: List<SyncVolumeTarget>,
    ) {
        val priorDone = input.priorDoneCount
        val totalActions = input.task.toDownload.size + input.task.toDelete.size
        val overallTotalActions = priorDone + totalActions
        private val completedCount = AtomicInteger(0)
        private val failedDownloadCount = AtomicInteger(0)
        private val uncertainDownloadCount = AtomicInteger(0)
        private val removals = MirrorRemovalResult()
        private val downloadReviewCode = AtomicReference<SyncErrorCode?>(null)
        var runFailure: SyncErrorCode? = null
        private val totalBytesTransferred = AtomicLong(0L)
        val totalDownloadBytes = input.task.toDownload.sumOf { it.fileSize }

        private val completedSoFar: Int get() = priorDone + removals.done + completedCount.get()

        /**
         * 整轮运行计数：回执（`publishRunCounts`）与失败分支的终态映射取同一组数——两个失败分支都用
         * `decidedOutcome(false, runCounts(), overallTotalActions)` 定终态（ADR-045 补记）：已有完成 /
         * 失败 / 不确定 / 被扣住的项时为 PARTIAL_FAILED，一个动作都没尝试才为 FAILED；进度相位、
         * `lastSync` 快照与回执不再各算一套。调用前先置好 `runFailure` / `removals`。
         */
        fun runCounts(): RunCounts {
            val done = completedSoFar
            val failed = failedDownloadCount.get()
            val uncertain = uncertainDownloadCount.get() + removals.uncertain
            return RunCounts(
                done = done,
                held = removals.held,
                failed = failed,
                uncertain = uncertain,
                notStarted = (overallTotalActions - done - failed - removals.held - uncertain).coerceAtLeast(0),
                code = removals.code ?: runFailure ?: downloadReviewCode.get(),
            )
        }

        fun publishInitialFrame() {
            val (_, _, _, toDownload, toDelete) = input.task
            val relationId = input.task.relationId
            val now = System.currentTimeMillis()
            val startsWithMirrorRemoval = toDelete.isNotEmpty()
            val initialPhase = if (startsWithMirrorRemoval) SyncPhase.DELETING else SyncPhase.DOWNLOADING
            val initialStageTotal = if (startsWithMirrorRemoval) toDelete.size else toDownload.size
            val initialDownloadStartMs = if (startsWithMirrorRemoval) 0L else now
            if (priorDone > 0) {
                progressPublisher.transitionToDownload(
                    SyncProgress(
                        isRunning = true,
                        completedFiles = priorDone,
                        totalFiles = overallTotalActions,
                        stageCompletedFiles = 0,
                        stageTotalFiles = initialStageTotal,
                        phase = initialPhase,
                        relationId = relationId,
                        relationName = name,
                        localBasePath = basePath,
                        totalBytes = totalDownloadBytes,
                        startTimeMs = now,
                        downloadStartTimeMs = initialDownloadStartMs,
                    ),
                )
            } else {
                // activeDownloadsMap / completedPathsSet / 保护它们的 mutex 已迁入 SyncProgressPublisher。
                // 它们原是本函数的局部变量（天然每轮新建），迁移为 publisher 实例状态后，必须每轮显式清空。
                // 运行帧与其持有者一次写入：只有真正发布过运行帧的 key，中断后才由它终结该帧
                // （`docs/specs/sync.md`「收尾断开规则」的「待执行行的终态」）。
                progressPublisher.startRun(
                    input.runOwner,
                    SyncProgress(
                        isRunning = true,
                        totalFiles = totalActions,
                        stageTotalFiles = initialStageTotal,
                        phase = initialPhase,
                        relationId = relationId,
                        relationName = name,
                        localBasePath = basePath,
                        totalBytes = totalDownloadBytes,
                        startTimeMs = now,
                        downloadStartTimeMs = initialDownloadStartMs,
                    ),
                )
            }
        }

        suspend fun runMirrorRemoval() {
            val toDelete = input.task.toDelete
            if (toDelete.isEmpty()) return
            val removeMirrorCopies = input.removeMirrorCopies
            if (removeMirrorCopies == null) {
                removals.held = toDelete.size
            } else {
                removeMirrorCopies(removals)
            }
        }

        fun enterDownloadPhase() {
            if (input.task.toDelete.isEmpty() || input.task.toDownload.isEmpty()) return
            val now = System.currentTimeMillis()
            progressPublisher.transitionToDownload(
                SyncProgress(
                    isRunning = true,
                    completedFiles = completedSoFar,
                    totalFiles = overallTotalActions,
                    stageCompletedFiles = 0,
                    stageTotalFiles = input.task.toDownload.size,
                    phase = SyncPhase.DOWNLOADING,
                    relationId = input.task.relationId,
                    relationName = name,
                    localBasePath = basePath,
                    totalBytes = totalDownloadBytes,
                    startTimeMs = now,
                    downloadStartTimeMs = now,
                ),
            )
        }

        suspend fun runVolumeLanes() {
            val toDownload = input.task.toDownload
            val toActuallyDownload = toDownload
            if (toDownload.isNotEmpty()) {

                if (toActuallyDownload.isNotEmpty()) {
                    // AND-010（通道级客户端复用）：lane 各持一个 client，从无界 Channel 消费
                    // action，lane 内 client 跨 action 复用；E5 重试内的 disconnect+connect
                    // 重连语义不变；某 action 失败后该 lane 丢弃 client（可能已损坏）。
                    // 外部 SD v2：整卷 offline 停派登记簿——某卷判 STORAGE_UNAVAILABLE 后，
                    // 该卷剩余 action 不再派发（不建连、不重试风暴），直接计失败。
                    val offlineVolumes: MutableSet<String> = ConcurrentHashMap.newKeySet()
                    // 外部 SD v2：按目标卷分组，组间顺序执行；外部卷写 lane=1（慢卡/加密流
                    // 串行受控），内部卷 lane=MAX_CONCURRENCY。
                    val byVolume: Map<String, List<Int>> =
                        toActuallyDownload.indices.groupBy { actionTargets[it].volumeId }
                    for ((volumeId, volumeIndices) in byVolume) {
                        runVolume(volumeId, volumeIndices, offlineVolumes)
                    }
                }
            }
        }

        private suspend fun runVolume(volumeId: String, indices: List<Int>, offlineVolumes: MutableSet<String>) {
            val maxConcurrency = MAX_CONCURRENCY
            val toActuallyDownload = input.task.toDownload
            val lanes = if (storagePort.isExternalVolume(volumeId)) 1 else maxConcurrency
            val actionChannel = Channel<Pair<SyncAction, SyncVolumeTarget>>(Channel.UNLIMITED)
            coroutineScope {
                val workerScope = this
                workerScope.launch {
                    for (i in indices) actionChannel.send(toActuallyDownload[i] to actionTargets[i])
                    actionChannel.close()
                }
                repeat(lanes) {
                    workerScope.launch(ioDispatcher) {
                        Lane(workerScope, offlineVolumes).consume(actionChannel)
                    }
                }
            }
        }

        suspend fun finishRun(): Boolean {
            val done = completedSoFar
            val totalFailures = failedDownloadCount.get() + uncertainDownloadCount.get() +
                removals.held + removals.uncertain
            val hadFailures = totalFailures > 0 || done != overallTotalActions
            DebugLogger.i(TAG, "同步完成: 成功 $done, 失败 $totalFailures, 总计 $overallTotalActions")
            progressPublisher.value = SyncProgress(
                isRunning = false,
                phase = if (hadFailures) SyncPhase.PARTIAL_FAILED else SyncPhase.COMPLETED,
                completedFiles = done,
                totalFiles = overallTotalActions,
                failedFiles = totalFailures,
                transferredBytes = totalBytesTransferred.get(),
                relationId = input.task.relationId,
                relationName = name,
                localBasePath = basePath,
                startTimeMs = progressPublisher.value.startTimeMs,
                completedPaths = progressPublisher.completedPathsSnapshot()
            )

            // F02: 结构化终态入库——部分失败必须与成功可区分（旧实现把 PARTIAL_FAILED
            // 写成 sync_result_success 文案）；失败数是展示所需的最小计数。
            val outcome = if (hadFailures) {
                SyncOutcome(SyncOutcome.Status.PARTIAL_FAILED, failedCount = totalFailures)
            } else {
                SyncOutcome(SyncOutcome.Status.SUCCESS)
            }
            bestEffort(LASTSYNC_BOOKKEEPING) {
                syncRelationRepository.updateLastSync(input.task.relationId, outcome)
            }
            bestEffort("old-log pruning") { syncLogRepository.clearOldLogs() }
            return !hadFailures
        }

        suspend fun finishCancellation(e: CancellationException): Nothing {
            // BUG-008: 终态必须 copy 当前进度（保留已 flush 的计数/字节/完成路径），
            // fresh SyncProgress 会把合并语义里的 0 当成「有意清零」→ "0 of 0"。
            progressPublisher.value = progressPublisher.value.copy(
                isRunning = false,
                phase = SyncPhase.CANCELLED,
                completedFiles = completedSoFar,
                relationId = input.task.relationId,
                relationName = name,
                localBasePath = basePath
            )
            // F02: 取消收尾是**有限操作数**的 best-effort（单条 UPDATE；NonCancellable
            // 只保证在已取消协程内仍能执行这一条写入）——它不承诺取消等待时间有上界。
            // 快照正常、抛普通异常或抛 CE 时，本处理器重抛的都是原始 CancellationException e；快照抛
            // Error 时该 Error 直接离开本 catch、不经过 finishFatal（红线：绝不吞取消、绝不把取消当成功；
            // 入口 finally 的计数回调另有出口，见 `docs/specs/sync.md`「下载 lane 与入口终态」）。
            try {
                withContext(NonCancellable) {
                    syncRelationRepository.updateLastSync(
                        input.task.relationId,
                        SyncOutcome(SyncOutcome.Status.CANCELLED)
                    )
                }
            } catch (_: CancellationException) {
                // 原始异常优先：收尾写入自身再抛的 CE不得替换/遮蔽原始取消 e。
                throw e
            } catch (_: Exception) {
                // best-effort：终态记录失败不改变取消语义
            }
            throw e
        }

        suspend fun finishException(e: Exception): Boolean {
            runFailure = (e as? SyncException)?.code ?: SyncErrorCode.UNKNOWN
            return recordSyncFailure(
                input.task.relationId,
                name,
                basePath,
                e,
                partial = decidedOutcome(false, runCounts(), overallTotalActions) == SyncRunOutcome.PARTIAL_FAILED,
            )
        }

        suspend fun finishFatal(e: Throwable): Boolean {
            runFailure = SyncErrorCode.UNKNOWN
            val outcome = decidedOutcome(false, runCounts(), overallTotalActions)
            // H1（闪退最小修复集）：非 Exception 的 Throwable（OutOfMemoryError/
            // LinkageError/VirtualMachineError 子类等）兜底。选择转失败而非重抛：
            // 重抛的 Error 在无 CoroutineExceptionHandler 的 launch 中会经默认 handler
            // 交线程 uncaughtExceptionHandler 杀进程（不是被 SupervisorJob 吞掉）——
            // 兜底转结构化失败（UNKNOWN）才能让 UI 收敛到终态且进程存活。
            // 一致性边界收窄（P2-7）：单文件一致性由两阶段提交（tmp→finalize）保证；
            // 但 Error 落在 finalize 后、DB 行 PENDING→READY 提交前的元数据窗口时会
            // 留下孤儿 tmp/final 文件——由下次 dryRun 的清点自愈（残余风险，
            // 见 docs/specs/conventions.md）。日志走 SyncSafeLog（只记异常类名，敏感红线）。
            DebugLogger.e(TAG, SyncSafeLog.failure("SYNC", e))
            progressPublisher.value = progressPublisher.value.copy(
                isRunning = false,
                phase = outcome.progressPhase(),
                completedFiles = completedSoFar,
                relationId = input.task.relationId,
                relationName = name,
                localBasePath = basePath
            )
            bestEffort(LASTSYNC_BOOKKEEPING) {
                syncRelationRepository.updateLastSync(
                    input.task.relationId,
                    SyncOutcome(
                        outcome.outcomeStatus(),
                        // P2-12：死代码移除——Throwable 分支上 e 不可能是 SyncException
                        //（其上层 catch(Exception) 已拦截），恒为 UNKNOWN。
                        errorCode = SyncErrorCode.UNKNOWN.name
                    )
                )
            }
            bestEffort("sync history bookkeeping") {
                syncLogRepository.log(
                    action = "SYNC",
                    relativePath = "",
                    status = "FAILED",
                    dryRun = false,
                    errorMessage = syncErrorMessage(e, context)
                )
            }
            return false
        }

        fun publishRunCounts() {
            input.publishCounts(runCounts())
        }

        private inner class Lane(
            private val workerScope: CoroutineScope,
            private val offlineVolumes: MutableSet<String>,
        ) {
            private var laneClient: RemoteFileClient? = null

            suspend fun consume(channel: Channel<Pair<SyncAction, SyncVolumeTarget>>) {
                try {
                    CleanupBoundary.withCleanup("lane close", close = {
                        // AND-010: lane 退出（Channel 耗尽或取消）时关闭 lane 仍持有的长驻 client。
                        // 取出与置空先于 close()：失败动作丢弃 / 重连前断开时已解除所有权的实例不会被
                        // 这里二次关闭；close() 自己的异常交给 CleanupBoundary 与正在逃出的失败合流。
                        val closing = laneClient
                        laneClient = null
                        if (closing != null && !abortedRetryDisconnects.remove(closing)) {
                            releaseClient { closing.close() }
                        }
                    }) {
                        for ((action, target) in channel) {
                            try {
                                Download(action, target).downloadOne()
                                // 判活：这一个文件正常收场——包括失败之后的丢弃断开在 NonCancellable 里做完——
                                // 之后、取下一项之前。屏蔽释放正常返回时 Job 可能已被取消，协程框架不会再主动
                                // 抛 CE：下一次业务（队列里缓存的下一项）开始前先判活，取消经下面的 catch 原样上抛。
                                currentCoroutineContext().ensureActive()
                            } catch (e: CancellationException) {
                                // 逐文件动作（含它的失败处理块）交上的 CE：在本 lane 的出口关闭开始之前就取消
                                // 整个 worker scope。出口关闭可在 NonCancellable 里等待，留到 lane 出口才取消的话，
                                // 等待期间其余 lane 还会继续提交文件。Error 在飞时不经过这里（不被这个 catch
                                // 捕获），不会被关闭的 CE 抢先。下面的 lane 出口对最终胜出 CE 的取消仍然保留
                                // （幂等），它负责没有 primary 的、lane close 自己抛出的 CE。
                                workerScope.cancel(e)
                                throw e
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    // lane 边界：downloadOne 的失败处理器（审计行、失败后的断连）内部抛出的 CE
                    // 不经过它自己的 CE 补偿分支，而结构化并发只把子协程的 CE 当作「这条 lane
                    // 取消」——其余 lane 与后续卷会照常跑完，整轮被报成 PARTIAL_FAILED。这里把
                    // 最终胜出的 CE（含 lane close 自己抛出的、没有 primary 的 CE）提升为取消整个
                    // worker scope，使它与主路径上的 CE 一样让整轮进入取消路径
                    //（run.finishCancellation）；scope 已在取消中时幂等。Error 胜出时不走这里：
                    // close 的 CE 只挂在它下面，Error 经结构化并发交给 run.finishFatal。
                    workerScope.cancel(e)
                    throw e
                }
            }

            private inner class Download(private val action: SyncAction, private val target: SyncVolumeTarget) {
                // BUG-007：声明提升至 per-action try 之外——attempt 级清理与
                // 外层 CE 补偿 catch（见下）均需读取 existing/assignedId；
                // uncleanFinalizedId 是「已提交未登记」登记簿，两处清零点：
                // ① 元数据列提交成功后（A1-01：与 UPDATE 同处 NonCancellable
                //    临界段内——suspend 提交的返回恢复点可抛 CE，清零必须在保护区内）
                // ② cleanUpAttempt 末尾（清理侧）。
                // A1-02: placeholderEntity 记录占位行实体（existing==null 时），
                // 在每次 upsert 分配后以真实主键刷新——供元数据提取阶段取 id/fileName，
                // 列提交后不再整行回读/回写。
                private var existing: VideoItemEntity? = null
                private var placeholderEntity: VideoItemEntity? = null
                private var assignedId = 0L
                private var uncleanFinalizedId = 0L
                private var committed = false
                private var uncertain = false
                // 外部 SD v2：本 action 的按卷空间预约量（finally 释放）。
                private var reservedBytes = 0L
                // 外部 SD v2：当前写 attempt（外部卷 tmp/final 路径含
                // generation，清理与 CAS 提交都需要它；null = 尚未创建）。
                private var currentAttempt: SyncWriteAttempt? = null
                private var downloadSuccess = false

                suspend fun downloadOne() {
                    var client = laneClient
                    try {
                        val localRelPath = storagePaths.toLocalRelativePath(relation.localBasePath, action.relativePath)
                        val fileName = action.relativePath.substringAfterLast("/")
                        // 复审红线：日志不拼 fileName/path——只留字节数。
                        DebugLogger.d(TAG, "下载开始: ${action.fileSize} bytes")

                        reserveSpace()

                        if (client == null) {
                            client = getClient(source.protocol)
                            // 所有权登记先于 connect：半建连抛 CE / Error 时 lane 退出仍有释放者（close 恰一次）。
                            laneClient = client
                            // BUG-010: 初始建连走白名单重试（原裸 connect 一抛即弃，
                            // 一次弱网抖动使整批文件逐个失败）。
                            connectWithRetry(client, source, relation.remotePath)
                        }
                        transferFile(client, localRelPath, fileName)
                        finishDownload(localRelPath, fileName)
                    } catch (e: CancellationException) {
                        // BUG-007 外层 CE 补偿：CE 落在元数据窗口（attempt 级清理未经过）时，
                        // 登记簿非 0 → 走同一个 cleanUpAttempt 入口回滚已提交产物；
                        // attempt 级已清理过则登记簿为 0 → 跳过（恰一次回滚）。
                        val id = uncleanFinalizedId
                        if (id != 0L) {
                            withContext(NonCancellable) { cleanUpAttempt(AttemptPhase.COMMITTED, id) }
                        }
                        if (uncertain && !committed) uncertainDownloadCount.incrementAndGet()
                        // 取消整个 worker scope 由 lane 的工作循环在出口关闭开始之前完成（Lane.consume），
                        // 那里拿到的就是这里交上的 CE。lane 出口对最终胜出 CE 的取消仍然保留（幂等），
                        // 它负责没有 primary 的、lane close 自己抛出的 CE。
                        throw e
                    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                        // 复审阻断（BUG-007 后续）：普通异常也可能落在元数据窗口
                        // （getById/upsert 抛普通异常）——登记簿非 0 ⇒ 文件已提交而行仍旧
                        // 缺失＝索引-文件不一致。与上方 CE 补偿同构：经同一
                        // NonCancellable 清理入口回滚（cleanUpAttempt 末尾清零 ⇒ 恰一次；
                        // attempt 级已清理则登记簿为 0 ⇒ 跳过）。guarded 捕获步骤抛出的 Exception（含 CE）。
                        // 需要回滚时，回滚正常返回才继续计费，逃出的故障交给 handling。
                        // downloadOne 的 try 中抛出的原始 CE 进入上方取消分支，按需补偿，执行到分支末尾才重抛。
                        val id = uncleanFinalizedId
                        // 失败处理分支（回滚补偿 + 计费 / 审计 / 诊断）整体在 handling 内：处理块自身
                        // 失败时原业务异常继续传播（普通异常挂在它下面、原码仍可读；CE / Error 接任并
                        // 把它挂在下面），不会被诊断异常顶替成 UNKNOWN。处理块正常返回后才丢弃 client。
                        CleanupBoundary.handling(e) {
                            if (id != 0L) {
                                withContext(NonCancellable) { cleanUpAttempt(AttemptPhase.COMMITTED, id) }
                            }
                            recordDownloadFailure(e)
                        }
                        // AND-010: 失败动作可能已损坏 lane 的底层传输，丢弃该 client，
                        // 下一个 action 在本 lane 重新 create+connect（保留旧「每 action 新连接」
                        // 的故障隔离性，同时全成功路径仍复用连接）。
                        // 丢弃已经选定：先解除 lane 的所有权（仅当 lane 仍持有同一实例），再断开。
                        // 断开没有 primary——普通失败尝试记一次安全 WARN，边界正常返回才继续本 lane；
                        // 断开或日志后端抛 CE / Error 时中止并穿过 lane 边界，而 lane 退出时不会再关这个
                        // 已丢弃的实例（`docs/specs/sync.md`「收尾断开规则」第 3 条与「下载 lane 与入口终态」）。
                        val discarded = client
                        if (laneClient === discarded) laneClient = null
                        CleanupBoundary.finish(null, "failed download disconnect") {
                            releaseClient { discarded?.disconnect() }
                        }
                    } finally {
                        // 外部 SD v2：无论成败/取消，释放本 action 的按卷空间预约。
                        if (reservedBytes > 0) {
                            volumeReservation.release(target.volumeId, reservedBytes)
                            reservedBytes = 0L
                        }
                    }
                }

                private suspend fun reserveSpace() {
                    // 外部 SD v2：整卷 offline 停派——该卷已判
                    // STORAGE_UNAVAILABLE 时不再建连/派发，直接计一次失败。
                    if (target.volumeId in offlineVolumes) {
                        throw SyncException(
                            SyncErrorCode.STORAGE_UNAVAILABLE,
                            SyncOperation.DOWNLOAD,
                            path = action.relativePath
                        )
                    }

                    // 外部 SD v2：按卷空间预约——3 lane 并发时防止各 lane
                    // 的 E9 复检都通过但合计超卖（检查-生效竞态）。
                    when (val res = volumeReservation.tryReserve(target.volumeId, action.fileSize, storagePort)) {
                        is VolumeSpaceReservation.Result.Reserved -> reservedBytes = action.fileSize
                        is VolumeSpaceReservation.Result.Denied -> throw res.toSyncException(
                            SyncOperation.DOWNLOAD, path = action.relativePath
                        )
                    }
                }

                private suspend fun transferFile(client: RemoteFileClient, localRelPath: String, fileName: String) {
                    progressPublisher.beginDownload(
                        relativePath = action.relativePath,
                        fileName = fileName,
                        totalBytes = action.fileSize,
                        transferredSoFar = totalBytesTransferred.get(),
                        totalDownloadBytes = totalDownloadBytes,
                        completedFiles = completedSoFar,
                        totalFiles = overallTotalActions
                    )

                    existing = videoRepository.getByRelativePathAndRelationId(localRelPath, input.task.relationId)
                    // 外部 SD v2：existing 行的存储引用——其 volumeId 决定目标卷
                    //（预检阶段已定，此处取 generation 供 CAS 提交）。
                    val existingRef = existing?.let { storagePort.resolveRef(it.id) }
                    var attempts = 0
                    assignedId = existing?.id ?: 0L
                    val confirmedPlan = input.confirmedPlan
                    val expected = confirmedPlan?.let {
                        RemoteDownloadVersion(action.fileSize, action.remoteModifiedTime)
                    }

                    val local = confirmedPlan?.preview?.rows?.getValue(action.selectionKey)?.local
                    val expectedDataset = when (local) {
                        LocalPlanVersion.Missing -> confirmedPlan.preview.scope.defaultDataset
                        is LocalPlanVersion.Ready -> local.snapshot.ref.datasetId
                        is LocalPlanVersion.Pending -> local.datasetId
                        null -> null
                    }
                    val write = WriteInput(localRelPath, fileName, existingRef, expected, expectedDataset)
                    while (attempts < 3 && !downloadSuccess) {
                        attempts++
                        // BUG-007：每次尝试重置提交阶段——磁盘提交面的确定性随阶段推进
                        val attempt = Attempt(write, client, attempts)
                        currentAttempt = null
                        if (attempts > 1) {
                            // E5: 重试前重连——上次失败的下载可能已损坏底层传输（SMB session/SFTP channel），
                            // 复用旧 client 会再次失败。先断开再建新连接。建连同样需走瞬态重试保护（F-002），
                            // 避免抖动直接逃出剩余重试。
                            // 已进入下一次下载尝试、旧尝试已被消费：断开没有 primary——普通失败尝试记一次
                            // 安全 WARN，边界正常返回才继续重连；断开或日志后端抛 CE / Error 时中止重连
                            // 并穿过 lane 边界（`docs/specs/sync.md`「收尾断开规则」第 3 条与
                            // 「下载 lane 与入口终态」）。所有权先解除、边界正常返回才恢复：断开异常退出时
                            // lane 退出不会再关它一次，恢复后重连的半建连仍有人释放。
                            if (laneClient === client) laneClient = null
                            CleanupBoundary.finish(null, "download retry reconnect") {
                                releaseClient { client.disconnect() }
                            }
                            laneClient = client
                            connectWithRetry(client, source, relation.remotePath)
                        }
                        checkAttemptSpace()
                        attempt.writeAndCommitAttempt()
                    }
                }

                private suspend fun checkAttemptSpace() {
                    // E9: 每个文件下载前按目标卷复检可用空间（3 并发下载途中磁盘
                    // 可能被耗尽）。卷不可用 → 结构化 STORAGE_UNAVAILABLE（不重试、
                    // 计入整卷 offline 停派）；不足时直接抛出，由外层 catch 计
                    // failedDownloadCount 并跳到下一个文件，不进入 3 次重试
                    //（空间不足不会在几秒内自愈，重试无意义）。
                    val requiredBytes = action.fileSize
                    when (val spaceOutcome = storagePort.usableSpace(target)) {
                        is SyncSpaceOutcome.Unavailable -> throw SyncException(
                            spaceOutcome.code,
                            SyncOperation.DOWNLOAD,
                            path = action.relativePath
                        )
                        is SyncSpaceOutcome.Available -> {
                            val spaceNow = spaceOutcome.usableBytes
                            if (spaceNow in 0 until requiredBytes) {
                                throw SyncException(
                                    SyncErrorCode.INSUFFICIENT_SPACE,
                                    SyncOperation.DOWNLOAD,
                                    path = action.relativePath,
                                    expectedBytes = requiredBytes,
                                    availableBytes = spaceNow
                                )
                            }
                        }
                    }
                }

                private suspend fun finishDownload(localRelPath: String, fileName: String) {
                    progressPublisher.removeActiveDownload(action.relativePath)

                    totalBytesTransferred.addAndGet(action.fileSize)
                    // P1-13（sol）：CAS 提交成功 ⇒ final 已落盘并计入
                    // usableSpace；按「仅扣剩余承诺」模型立即释放本 action
                    // 的按卷预约，避免对后续 action 双重扣减造成假
                    // INSUFFICIENT_SPACE（finally 仅兜底失败/取消路径）。
                    if (reservedBytes > 0) {
                        volumeReservation.release(target.volumeId, reservedBytes)
                        reservedBytes = 0L
                    }
                    // A1-02: 提取阶段只需 id/fileName——existing/占位快照均携带真实
                    // 分配主键（见上 placeholder.copy(id=assignedId)）；返回值仅作展示，
                    // 绝不再作为整行写回依据（提取器内部同为列提交）。
                    val entityForMeta = existing ?: placeholderEntity ?: VideoItemEntity(
                        id = assignedId,
                        syncRelationId = input.task.relationId,
                        relativePath = localRelPath,
                        parentPath = extractParentPath(localRelPath),
                        fileName = fileName,
                        mediaType = syncMediaKind(fileName).name,
                        fileSize = action.fileSize
                    )
                    try {
                        extractMetadata(entityForMeta)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                        Log.w(TAG, SyncSafeLog.metadataExtractionFailed(e))
                    } catch (_: OutOfMemoryError) {
                        // P2-8（opus 复审）：提取器抛 OOM（缩略图解码
                        // 全尺寸位图等）时保持 best-effort 语义——下载本身
                        // 已成功，不因元数据窗口失败而让整轮同步走 FAILED。
                        // 在调用点统一兜底，覆盖全部 pass 与未来新增提取器；
                        // 保留提取器内部的局部 OOM catch 亦无妨。OOM 路径不做
                        // 额外分配——直接用常量串（与 SyncSafeLog 格式一致）。
                        Log.w(TAG, "metadata extraction failed: OutOfMemoryError")
                    }
                    try {
                        syncLogRepository.log(
                            action = "DOWNLOAD",
                            relativePath = "",
                            status = "SUCCESS",
                            dryRun = false,
                            fileSize = action.fileSize
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                        Log.w(TAG, SyncSafeLog.failure("DOWNLOAD audit", e))
                    }
                    DebugLogger.d(TAG, "下载完成")
                    progressPublisher.completeDownload(
                        relativePath = action.relativePath,
                        transferredSoFar = totalBytesTransferred.get(),
                        totalDownloadBytes = totalDownloadBytes,
                        completedFiles = completedSoFar,
                        totalFiles = overallTotalActions
                    )
                }

                private suspend fun recordDownloadFailure(e: Exception) {
                    // 外部 SD v2：整卷 offline 停派——首个 STORAGE_UNAVAILABLE
                    // 把该卷登记为 offline，剩余 action 不再派发。
                    val code = (e as? SyncException)?.code
                    if (code == SyncErrorCode.STORAGE_UNAVAILABLE) {
                        offlineVolumes.add(target.volumeId)
                        downloadReviewCode.compareAndSet(null, code)
                    }
                    if (e is RemoteDownloadReviewRequired) {
                        downloadReviewCode.set(e.code)
                    }
                    progressPublisher.removeActiveDownload(action.relativePath)
                    if (uncertain) uncertainDownloadCount.incrementAndGet()
                    else failedDownloadCount.incrementAndGet()
                    // E3: 失败不再 incrementAndGet completedCount——completedFiles 只表示成功数。
                    // Download 与 Delete 的失败计数器已分离，避免 successDownloadCount 被删除失败侵蚀。
                    // 审计行是 best-effort（ADR-027）：这个文件的结果在上方已经计费，写失败时尝试
                    // 记安全日志，日志调用返回后才继续记失败日志。审计行写入或日志后端逃出的异常会
                    // 中止其后的失败日志与 client 丢弃，交给所在 handling 与原失败合流：普通异常挂在
                    // 原失败之下，取消 / Error 接任（`docs/specs/sync.md`「下载 lane 与入口终态」）。
                    bestEffort("download history bookkeeping") {
                        syncLogRepository.log(
                            action = "DOWNLOAD",
                            relativePath = "",
                            status = "FAILED",
                            dryRun = false,
                            fileSize = action.fileSize,
                            errorMessage = syncErrorMessage(e, context)
                        )
                    }
                    Log.e(TAG, SyncSafeLog.failure("DOWNLOAD", e))
                    DebugLogger.w(TAG, "下载失败: ${e.javaClass.simpleName}")
                }

                /** BUG-007 唯一清理入口（attempt 级 catch 与外层 CE 补偿共用）。 */
                private suspend fun cleanUpAttempt(phase: AttemptPhase, id: Long) {
                    when (phase) {
                        AttemptPhase.NOT_FINALIZED -> {
                            // 本尝试从未进入 finalize ⇒ tmp 可能从未创建或已自删，
                            // 旧 final 必然完好——绝不探测、绝不删 final。
                            // attempt 未创建（预留失败/建连失败）⇒ 磁盘不可能有 tmp。
                            currentAttempt?.let { attempt ->
                                guarded { storagePort.cancel(attempt) }
                            }
                            if (existing == null && id != 0L) {
                                guarded { videoRepository.deleteById(id) }
                                assignedId = 0L
                            }
                        }
                        AttemptPhase.FINALIZE_UNCERTAIN -> cleanUncertain(id)
                        AttemptPhase.COMMITTED -> cleanCommitted(id)
                    }
                    // 清理侧清零点：与外层补偿 catch 互斥（恰一次回滚）
                    uncleanFinalizedId = 0L
                }

                private suspend fun cleanUncertain(id: Long) {
                    val probe = probePendingTmp()
                    val generationIsolated = currentAttempt?.let {
                        storagePort.isExternalVolume(it.target.volumeId)
                    } == true
                    when (probe) {
                        TmpProbeState.PRESENT -> currentAttempt?.let { attempt ->
                            guarded { storagePort.cancel(attempt) }
                        }
                        TmpProbeState.ABSENT -> currentAttempt?.let { attempt ->
                            guarded { storagePort.deleteFinal(attempt) }
                        }
                        TmpProbeState.UNKNOWN -> uncertain = true
                    }
                    // External final paths are generation-specific. The existing
                    // READY row still points to a different file.
                    if (generationIsolated) {
                        if (existing == null) {
                            placeholderEntity?.let { placeholder ->
                                guarded {
                                    videoItemDao?.deletePendingSyncPlaceholder(id, placeholder.dateSynced)
                                }
                            }
                            assignedId = 0L
                        }
                    } else if (existing == null || probe != TmpProbeState.PRESENT) {
                        guarded { videoRepository.deleteById(id) }
                        assignedId = 0L
                        existing = null
                    }
                }

                private suspend fun probePendingTmp(): TmpProbeState {
                    // 探测单独保护（v3.1）：probePendingTmp 对普通调用方 rethrow CE，
                    // 但 NonCancellable 不约束自定义实现/mock 的行为——底层探测抛出的
                    // Exception（含 CE）在此回滚包装内映射为 UNKNOWN 后继续清理；Error 越过此 catch。
                    return try {
                        currentAttempt?.let { storagePort.probePendingTmp(it) }
                            ?: TmpProbeState.ABSENT
                    } catch (_: Exception) {
                        TmpProbeState.UNKNOWN
                    }
                }

                private suspend fun cleanCommitted(id: Long) {
                    val attempt = currentAttempt
                    if (attempt != null &&
                        storagePort.isExternalVolume(attempt.target.volumeId)
                    ) {
                        // 外部卷（P0-4/P2-18，sol）：世代隔离路径——只回收
                        // 本 attempt 的 final；existing 行的旧 generation READY
                        // 文件完好，保留行（重启后 probe/修复路径接管）。
                        // CAS 未提交 ⇒ 绝不删并发赢家/旧 READY 引用。
                        guarded { storagePort.deleteFinal(attempt) }
                        if (existing == null) {
                            guarded { videoRepository.deleteById(id) }
                            assignedId = 0L
                            existing = null
                        }
                    } else {
                        // 内部卷：final 同路径已被本 attempt 覆盖（无世代隔离），
                        // 旧行指向已换文件——幽灵文件防线维持删 final + 删行。
                        attempt?.let {
                            guarded { storagePort.deleteFinal(it) }
                        }
                        guarded { videoRepository.deleteById(id) }
                        assignedId = 0L
                        existing = null
                    }
                }

                private suspend fun guarded(op: suspend () -> Unit) {
                    // NonCancellable 语境下框架不交付 CE；此兜底只防自定义实现/mock
                    // 违约抛 CE。吞并理由「原异常优先」：清理中的普通异常与 CE 不替换
                    // 已在传播的原异常，也不短路后续清理步骤；Error 越过此 catch。
                    try { op() } catch (_: Exception) {}
                }

                private inner class Attempt(
                    private val write: WriteInput,
                    private val client: RemoteFileClient,
                    private val number: Int,
                ) {
                    private var phase = AttemptPhase.NOT_FINALIZED
                    private var sink: java.io.OutputStream? = null

                    suspend fun writeAndCommitAttempt() {
                        try {
                            val writeAttempt = openAttempt()
                            transferAndClose()
                            finalizeAndCommit(writeAttempt)
                        } catch (e: CancellationException) {
                            try { sink?.close() } catch (_: Exception) {}
                            if (phase != AttemptPhase.COMMITTED || uncleanFinalizedId != 0L) {
                                withContext(NonCancellable) { cleanUpAttempt(phase, assignedId) }
                            }
                            throw e
                        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                            try { sink?.close() } catch (_: Exception) {}
                            if (phase != AttemptPhase.COMMITTED || uncleanFinalizedId != 0L) {
                                withContext(NonCancellable) { cleanUpAttempt(phase, assignedId) }
                            }
                            // P1-2: 终态错误（AUTH/ACCESS/PATH_NOT_FOUND/SPACE/FINALIZE/...）
                            // 不会在几秒内自愈，重试纯属浪费延迟并放大认证/下载压力，立即抛出，
                            // 由外层 catch 计一次 failedDownloadCount。仅瞬态错误继续重试。
                            if (downloadSuccess || !isRetryableSyncException(e) || number >= 3) throw e
                            DebugLogger.w(TAG, "重试 ($number/3): ${e.javaClass.simpleName}")
                            delay(1000L * number)
                        }
                    }

                    private suspend fun openAttempt(): SyncWriteAttempt = SyncConfigurationWrites.mutex.withLock {
                        requireCurrentTarget()
                        allocatePlaceholder()
                        val attempt = storagePort.newAttempt(assignedId, target, action.fileSize)
                        currentAttempt = attempt
                        if (input.confirmedPlan != null &&
                            (attempt.target != target || attempt.ref.datasetId != write.expectedDataset)
                        ) throw RemoteDownloadReviewRequired()
                        sink = StorageExceptionTranslatingSink(storagePort.openWriteSink(attempt))
                        attempt
                    }

                    private suspend fun allocatePlaceholder() {
                        // 占位行仅在 existing==null 首次创建（最小元数据：fileSize=0、remoteModifiedTime=null），
                        // 进程崩溃后 dryRun 必然重下（size/mtime 不匹配远端）。
                        // existing 复用 id，下载前不改动 DB，失败时旧记录与旧文件保持一致（避免数据损坏）。
                        if (assignedId == 0L) {
                            val placeholder = VideoItemEntity(
                                syncRelationId = input.task.relationId,
                                relativePath = write.localRelPath,
                                parentPath = extractParentPath(write.localRelPath),
                                fileName = write.fileName,
                                mediaType = syncMediaKind(write.fileName).name,
                                fileSize = 0,
                                remoteModifiedTime = null,
                                dateSynced = System.currentTimeMillis(),
                                // 外部 SD v2：新行先 PENDING（Provider 不公开），
                                // 仅 CAS 列提交成功才转 READY；目标卷/格式随行落地，
                                // 崩溃恢复由 dryRun 的 size/mtime 不匹配整行重下。
                                volumeId = target.volumeId,
                                storageFormat =
                                    if (storagePort.isExternalVolume(target.volumeId)) "CTR_V2" else "PLAIN",
                                storageState = "PENDING",
                            )
                            assignedId = videoRepository.upsert(placeholder)
                            // A1-02：占位快照必须携带真实分配主键。cleanUpAttempt 在行删除后
                            // 会清零 assignedId ⇒ 重试重新 upsert 分配新 id ⇒ 每次分配后
                            // 都要刷新快照；否则提取阶段拿到 id=0 的快照，按列提交永远
                            // 0 行（元数据静默丢失）。
                            placeholderEntity = placeholder.copy(id = assignedId)
                        }
                    }

                    private suspend fun requireCurrentTarget() {
                        if (input.verifiedConfiguration?.isCurrent() == false) {
                            throw RemoteDownloadReviewRequired()
                        }
                        if (input.confirmedPlan != null && storagePort.isExternalVolume(target.volumeId)) {
                            val expectedDataset = write.expectedDataset
                            if (expectedDataset == null || storagePort.ownedDatasetId() != expectedDataset) {
                                throw RemoteDownloadReviewRequired()
                            }
                        }
                    }

                    private suspend fun transferAndClose() {
                        val output = checkNotNull(sink)
                        // A1-1: downloadTo 返回 true 只是传输层收尾——不得据此退出
                        // 重试循环。sink.close() 的长度校验（截断→IOException）、
                        // finalize、verifyReadable 全部成功后才置 downloadSuccess；
                        // 否则 close IOException 会因提前置位而「带毒退出」循环
                        //（tmp 已 cancel、磁盘仍旧 final，却按成功路径提交元数据）。
                        val onProgress: (Long, Long) -> Unit = { transferred, total ->
                            // onProgress 是普通（非 suspend）lambda，沿用 publisher 内的 tryLock/unlock 节流写入。
                            progressPublisher.reportDownloadProgress(
                                relativePath = action.relativePath,
                                fileName = write.fileName,
                                transferred = transferred,
                                total = total,
                                fileTotalBytes = action.fileSize,
                                transferredSoFar = totalBytesTransferred.get(),
                                totalDownloadBytes = totalDownloadBytes,
                                completedFiles = completedSoFar,
                                totalFiles = overallTotalActions
                            )
                        }
                        val expected = write.expected
                        val transferred = if (expected == null) {
                            client.downloadTo(action.relativePath, output, onProgress)
                        } else {
                            client.downloadConfirmedTo(action.relativePath, expected, output, onProgress)
                        }
                        output.close()
                        if (!transferred) throw SyncException(
                            SyncErrorCode.DOWNLOAD_FAILED,
                            SyncOperation.DOWNLOAD,
                            path = action.relativePath
                        )
                        if (expected != null) client.verifyDownloadVersion(action.relativePath, expected)
                    }

                    private suspend fun finalizeAndCommit(writeAttempt: SyncWriteAttempt) {
                        SyncConfigurationWrites.mutex.withLock {
                            requireCurrentTarget()
                            currentCoroutineContext().ensureActive()
                            finalizeAndProbe(writeAttempt)
                            val commitFailed = commitMetadata(writeAttempt)
                            // A3（rev-gpt）：NonCancellable 只改保护区内的 Job——
                            // 退出保护区后若外层 Job 已带取消标志，不会自动抛 CE。
                            // 在 commitFailed 分类与元数据提取之前显式检查：
                            //  - 提交成功后被取消 ⇒ 此处交付 CE，绝不进入提取器；
                            //  - 0 行清理（已在保护区内完整收束、登记已清零）期间被取消
                            //    ⇒ 此处交付 CE，清理恰一次，不重复补偿。
                            currentCoroutineContext().ensureActive()
                            if (commitFailed) throw SyncException(
                                SyncErrorCode.STORAGE_ERROR,
                                SyncOperation.DOWNLOAD
                            )
                        }
                    }

                    private suspend fun finalizeAndProbe(writeAttempt: SyncWriteAttempt) {
                        // BUG-007：进入 finalize——此后磁盘提交面不确定（rename 可能
                        // 已完成但未确认）。CE/异常保持 FINALIZE_UNCERTAIN（由探测收束）。
                        phase = AttemptPhase.FINALIZE_UNCERTAIN
                        val finalizedOk = withStorageError(SyncErrorCode.FINALIZE_FAILED) {
                            storagePort.finalize(writeAttempt)
                        }
                        if (!finalizedOk) throw SyncException(
                            SyncErrorCode.FINALIZE_FAILED,
                            SyncOperation.DOWNLOAD,
                            path = action.relativePath
                        )
                        // 仅 finalize 返回 true 才确认 COMMITTED；
                        // 登记与判定之间无挂起点——登记簿不可能领先于磁盘确认。
                        phase = AttemptPhase.COMMITTED
                        uncleanFinalizedId = assignedId
                        // 可读性探针：finalize 成功后立即做 O(1) 一致性检查——
                        // final 文件存在且实际大小 == action.fileSize（远端源文件大小
                        // 显式传入，不依赖 DB 最终 metadata）。截断/内容错配 → 抛
                        // STORAGE_ERROR，由 attempt 级 generic catch 经
                        // cleanUpAttempt(COMMITTED) 单点回滚（删 final + 删 DB 行，恰一次）。
                        withStorageError(SyncErrorCode.STORAGE_ERROR) {
                            storagePort.verifyReadable(writeAttempt)
                        }
                        // Only transfer and finalize failures can retry.
                        downloadSuccess = true
                    }

                    // Keep cancellation and port-classified storage errors intact at both boundaries.
                    private suspend fun <T> withStorageError(code: SyncErrorCode, operation: suspend () -> T): T = try {
                        operation()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                        throw (e as? SyncException ?: SyncException(
                            code, SyncOperation.DOWNLOAD, path = action.relativePath, cause = e,
                        ))
                    }

                    private suspend fun commitMetadata(writeAttempt: SyncWriteAttempt): Boolean {
                        var commitFailed = false
                        withContext(NonCancellable) {
                            // 外部 SD v2：CAS 列提交经存储端口——expectedOldGeneration
                            // 非 null 时按世代比较，0 行受影响即失败（不复活并发删除行）。
                            // legacy 端口委托 videoRepository.updateSyncMetadata（无世代列）。
                            val committedRows = storagePort.updateSyncStorageMetadata(
                                attempt = writeAttempt,
                                expectedOldGeneration = write.existingRef?.generation,
                                fileSize = action.fileSize,
                                remoteModifiedTime = action.remoteModifiedTime,
                                dateSynced = System.currentTimeMillis()
                            )
                            if (committedRows == 0) {
                                // P0-4（sol）：CAS=0 不只是「行已被并发
                                // 删除」——也可能是并发赢家已推进 generation
                                // （重下完成）并提交。此时 DB 行属于赢家：
                                // 绝不 deleteById（会删赢家行），也绝不走
                                // cleanUpAttempt(COMMITTED) 的无条件删行。
                                // 只回收**本失败 attempt** 的文件，且须区分：
                                //  - 外部卷：final 路径含本 attempt generation
                                //    （世代域隔离），删本 attempt 文件不影响
                                //    赢家/旧 READY 引用 → deleteFinal 安全；
                                //  - 内部卷：final 同路径，本 attempt finalize
                                //    可能已覆盖赢家刚写的文件 → 绝不删 final
                                //    （残留文件由扫描 probe SIZE_MISMATCH 修复）。
                                uncleanFinalizedId = 0L
                                if (storagePort.isExternalVolume(writeAttempt.target.volumeId)) {
                                    try {
                                        storagePort.deleteFinal(writeAttempt)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                                        Log.w(TAG, SyncSafeLog.failure("CAS conflict cleanup", e))
                                    }
                                }
                                commitFailed = true
                            } else {
                                // A1-3 成功侧清零点：与 DB 副作用同处一个保护区——
                                // 其后的取消是干净中断（CE 在保护区外下一挂起点交付），
                                // 不回滚已提交产物。
                                uncleanFinalizedId = 0L
                                committed = true
                                completedCount.incrementAndGet()
                            }
                        }
                        return commitFailed
                    }
                }
            }
        }
    }

    private suspend fun recordSyncFailure(
        relationId: Long,
        name: String,
        basePath: String,
        e: Exception,
        partial: Boolean = false,
    ): Boolean {
        // 复审红线：不传原始 Throwable（DebugLogger 会把 stack+message 写入调试环形缓冲）。
        DebugLogger.e(TAG, SyncSafeLog.failure("SYNC", e))
        progressPublisher.value = progressPublisher.value.copy(
            isRunning = false,
            phase = if (partial) SyncPhase.PARTIAL_FAILED else SyncPhase.FAILED,
            relationId = relationId,
            relationName = name,
            localBasePath = basePath
        )
        // F02: 结构化终态入库（FAILED / PARTIAL_FAILED + 错误码原样持久化），不再写 syncErrorMessage 文案。
        bestEffort(LASTSYNC_BOOKKEEPING) {
            syncRelationRepository.updateLastSync(
                relationId,
                SyncOutcome(
                    if (partial) SyncOutcome.Status.PARTIAL_FAILED else SyncOutcome.Status.FAILED,
                    errorCode = (e as? SyncException)?.code?.name ?: SyncErrorCode.UNKNOWN.name
                )
            )
        }
        bestEffort("sync history bookkeeping") {
            syncLogRepository.log(
                action = "SYNC",
                relativePath = "",
                status = "FAILED",
                dryRun = false,
                errorMessage = syncErrorMessage(e, context)
            )
        }
        return false
    }

    companion object {
        private const val TAG = "SyncEngine"
        // lastSync 快照簿记的安全日志标签（ADR-024）；预检 / 成功 / 致命 / 失败处理器共用。
        private const val LASTSYNC_BOOKKEEPING = "lastSync bookkeeping"
        // E11: 并发下载数。3 是个人 NAS 带宽与本地磁盘 IO 的折中——
        // 过高会抢占播放器预览/缩略图 IO 并可能压垮低端 NAS 的并发请求处理，
        // 过低则大库首次同步耗时过长。如需调整请同步评估 dryRun 的扫描上限与每文件可用空间复检。
        // AND-010: 该值同时是长驻下载 lane 数（每 lane 持一个跨 action 复用的 client），
        // 即一次同步轮次在全部成功路径下的 client 创建次数上限。
        private const val MAX_CONCURRENCY = 3
    }
}

// P1-2: 单文件下载重试白名单。只有真正「可能自愈」的瞬态错误才进入 3 次重试；
// 终态错误（认证失败、权限拒绝、远端文件不存在、空间不足、finalize 失败、扫描不完整等）
// 立即抛出，避免无意义延迟、重复认证压力与重复下载。
// 外部 SD v2：仅两瞬态存储码入白名单——STORAGE_IO_TRANSIENT（可恢复 EIO 抖动）与
// KEY_UNAVAILABLE（keystore 初始化竞态可自愈）；STORAGE_UNAVAILABLE 为终态
//（缺卡几秒内不会自愈，重试只放大压力），走整卷 offline 停派。
private val RETRYABLE_CODES: Set<SyncErrorCode> = setOf(
    SyncErrorCode.TIMEOUT,
    SyncErrorCode.CONNECTION_REFUSED,
    SyncErrorCode.UNKNOWN_HOST,
    SyncErrorCode.NETWORK_UNAVAILABLE,
    SyncErrorCode.DOWNLOAD_FAILED,
    SyncErrorCode.STORAGE_IO_TRANSIENT,
    SyncErrorCode.KEY_UNAVAILABLE,
    SyncErrorCode.UNKNOWN
)

/**
 * P1-2: 单文件下载重试策略。
 * - [SyncException] 且 [SyncException.code] 在 [RETRYABLE_CODES] 白名单内 → 可重试。
 * - [SyncException] 但 code 为终态（AUTH/ACCESS/PATH_NOT_FOUND/SPACE/FINALIZE/SCAN/...）→ 不重试。
 * - 非 [SyncException]（裸 IOException 等）→ 保守可重试（未知传输失败）。
 */
private fun isRetryableSyncException(e: Throwable): Boolean {
    val code = (e as? SyncException)?.code ?: return true
    return code in RETRYABLE_CODES
}

/**
 * lane 对客户端的收尾（出口关闭、失败动作的丢弃断开、两个重连点的断开）一经开始就在取消保护内尝试做完：
 * 收尾可能在**已经取消的 Job** 下运行——逐文件动作交上 CE 时工作循环先取消 worker scope、再走到 lane 出口；
 * 也可能是协程已被取消、底层调用才以普通异常收场。[RemoteFileClient] 允许挂起的 close / disconnect 没有约定
 * 实现必须自己屏蔽取消：在已取消的 Job 里第一个挂起点就抛 CE，挂在挂起之后的释放永远执行不到。
 * 这里在 NonCancellable 里执行这一项关闭调用（同一调度器、不派发）；它保护已开始的释放，仍可能抛错或
 * 永久挂起（若调用永久挂起，出口可能一直等待），主动抛出的异常在保护区外重抛**同一个对象**，交回调用方的
 * CleanupBoundary 合流（`docs/specs/sync.md`「下载 lane 与入口终态」）。
 */
private suspend fun releaseClient(release: suspend () -> Unit) {
    withContext(NonCancellable) { runCatching { release() } }.getOrThrow()
}
