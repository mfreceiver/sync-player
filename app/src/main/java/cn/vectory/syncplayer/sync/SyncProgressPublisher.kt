package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.model.ActiveDownload
import cn.vectory.syncplayer.data.model.SyncFailureItem
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.data.model.SyncProgress
import java.util.concurrent.locks.ReentrantLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.concurrent.withLock

/**
 * 同步进度的状态拥有者（从 [SyncEngine] 上帝类渐进拆分第一轮提取）。
 *
 * 职责：
 *  - 持有唯一的 [SyncProgress] StateFlow（通过 [progress] 对外只读暴露）；
 *  - 持有当前同步轮次的活跃下载集合（[activeDownloadsMap]）与已完成路径集合
 *    （[completedPathsSet]），以及保护它们并发访问的 [stateLock]；
 *  - 实现进度写入的节流（[PROGRESS_THROTTLE_MS]），避免高频回调触发 UI 全量重组。
 *
 * AND-013 节流模型（完成事件与字节进度共用一个 500ms 节流阀）：
 *  - [completeDownload] / [markDeleted] / [beginDownload] / [reportDownloadProgress]
 *    仅在节流窗口到期时真正写 StateFlow，否则记录脏标记（[hasPendingDownloadState] /
 *    [hasPendingCompletedPaths]）与待发布快照字段，等待下一次发布机会；
 *  - **强制立即发布点**：phase 变化（如 DOWNLOADING→DELETING）与终态
 *    （COMPLETED/PARTIAL_FAILED/FAILED/CANCELLED）经 [value] setter 写入时，
 *    先无条件 flush 脏状态再应用写入值——保证最终 completedFiles 计数精确，
 *    终值永远不被节流吞掉；
 *  - [completedPathsSet] 的 `toSet()` 拷贝仅在真实发布时执行（完成事件本身不再
 *    每次触发 O(n) 拷贝）。
 *
 * 并发模型：[SyncEngine] 通过 `storageOperationMutex` + per-relation Mutex
 * 保证同一时刻只有一个同步轮次在写进度；所有临界区内**无挂起点**（纯内存操作），
 * 因此用 [ReentrantLock] 而非协程 Mutex——这让非 suspend 的 [value] setter 也能
 * 同步执行强制 flush（AND-013 的 phase/终态强制发布点）。[reportDownloadProgress]
 * 沿用 `tryLock` 跳过模式（抢锁失败即跳过本次更新，与原实现一致）。每轮同步开始
 * 时调用 [beginSyncRun] 清空调污状态。
 */
internal class SyncProgressPublisher(
    /** 可注入时钟（节流窗口判定）；prod 用系统时钟。 */
    private val currentTimeMs: () -> Long = System::currentTimeMillis,
) {

    private val _progress = MutableStateFlow(SyncProgress())

    /** 对外只读的进度流（替代原 [SyncEngine.progress]）。 */
    val progress: StateFlow<SyncProgress> = _progress.asStateFlow()

    /**
     * 直接读写当前进度快照（替代原 [SyncEngine] 内的 `_progress.value`）。
     *
     * AND-013：写入若伴随 phase 变化或进入终态（COMPLETED/PARTIAL_FAILED/FAILED/
     * CANCELLED），先强制 flush 待发布脏状态，再应用写入值。调用方基于旧快照的
     * `copy` 未修改的字段保留 flush 结果，显式改动的字段优先。
     */
    var value: SyncProgress
        get() = _progress.value
        set(value) = writeFrame(value)

    /**
     * 写入一帧。若传入 [claimed]（[startRun] 预分配的归属记录），则在帧写入生效后立即登记：
     * 哪怕 setter 在写入新值后唤醒观察者时抛出异常，只要锁内可见的新值确系本次写入的帧，
     * 归属仍会登记并原样重抛异常；写入未生效则不认领。
     */
    private fun writeFrame(frame: SyncProgress, claimed: RunOwner? = null) {
        stateLock.withLock {
            frameWriteProbe?.invoke(FrameWritePoint.BEFORE_WRITE, frame)
            val snapshotBeforeFlush = _progress.value
            val continuingRun = frame.isRunning || frame.phase in TERMINAL_PHASES
            val monotonic = snapshotBeforeFlush.isRunning && !resetCountersOnNextFrame && continuingRun
            resetCountersOnNextFrame = false
            val forceFlush = frame.phase != snapshotBeforeFlush.phase || frame.phase in TERMINAL_PHASES
            if (forceFlush) publishPendingLocked(ignoreWindow = true)
            val nextFrame = if (forceFlush) {
                _progress.value.applyRequestedChanges(snapshotBeforeFlush, frame, monotonic = monotonic)
            } else {
                frame
            }
            commitFrameLocked(nextFrame, claimed)
        }
    }

    private fun commitFrameLocked(nextFrame: SyncProgress, claimed: RunOwner?) {
        try {
            _progress.value = nextFrame
        } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
            if (_progress.value === nextFrame) {
                updateRunOwnerLocked(nextFrame, claimed)
            }
            throw e
        }
        updateRunOwnerLocked(nextFrame, claimed)
        frameWriteProbe?.invoke(FrameWritePoint.AFTER_WRITE, _progress.value)
    }

    private fun updateRunOwnerLocked(frame: SyncProgress, claimed: RunOwner?) {
        when {
            claimed != null && frame.isRunning -> runOwner = claimed
            !frame.isRunning -> runOwner = null
        }
    }

    /** 帧写入接缝的调用点：写入生效之前／之后。 */
    internal enum class FrameWritePoint { BEFORE_WRITE, AFTER_WRITE }

    /**
     * 内部接缝：每次经 [value] 写入帧的前后各调用一次，供测试在同一写入点模拟「写帧失败」
     * （[FrameWritePoint.BEFORE_WRITE]，写入未生效）与「赋值已生效而通知观察者时才抛错」
     * （[FrameWritePoint.AFTER_WRITE]）。生产代码不设置；为 null 时没有任何行为。
     */
    @Volatile
    internal var frameWriteProbe: ((point: FrameWritePoint, frame: SyncProgress) -> Unit)? = null

    /** 进度节流时间戳，配合 [PROGRESS_THROTTLE_MS] 使用（[stateLock] 保护）。 */
    private var lastProgressUpdateMs = 0L

    /** 当前同步轮次的活跃下载（key = `action.relativePath`）。 */
    private var nextTransferId = 0L
    private val activeDownloadsMap = mutableMapOf<String, ActiveDownload>()

    /** 当前同步轮次的活跃删除（key = `action.relativePath`, value = `fileName` 仅文件名）。 */
    private val activeDeletesMap = LinkedHashMap<String, String>()

    /** 当前同步轮次的失败明细（仅文件名+错误码+动作类型，上限 [MAX_UI_FAILURE_DETAILS]）。 */
    private val failuresList = mutableListOf<SyncFailureItem>()

    /** 当前同步轮次已完成的路径集合（下载成功 / 删除成功）。 */
    private val completedPathsSet = mutableSetOf<String>()
    private var completedPathsCache: Set<String>? = null

    private fun completedPathsSnapshotLocked(): Set<String> =
        completedPathsCache ?: completedPathsSet.toSet().also { completedPathsCache = it }

    /** 保护 [activeDownloadsMap]、[activeDeletesMap]、[failuresList]、[completedPathsSet] 与待发布状态的并发访问。 */
    private val stateLock = ReentrantLock()

    /** 待发布快照：完成/开始/字节进度事件的最新计数（[stateLock] 保护）。 */
    private var pendingTransferredSoFar = 0L
    private var pendingTotalDownloadBytes = 0L
    private var pendingCompletedFiles = 0
    private var pendingTotalFiles = 0
    private var pendingSpeedBytesPerSec: Long? = null
    private var pendingStageCompletedFiles = 0
    private var pendingStageTotalFiles = 0
    private var pendingFailedFiles = 0
    private var pendingUncertainFiles = 0

    /** 脏标记：存在被节流抑制的下载/删除相位状态 / 完成路径集合未发布。 */
    private var hasPendingDownloadState = false
    private var hasPendingDeleteState = false
    private var hasPendingCompletedPaths = false
    private var resetCountersOnNextFrame = false

    /** 当前运行帧的持有者登记：只有登记过的对象才能在运行中断后终结这一帧。 */
    private class RunOwner(val owner: Any, val relationId: Long)

    /** 最近一次成功发布运行帧的持有者（[stateLock] 保护）。 */
    private var runOwner: RunOwner? = null

    companion object {
        const val PROGRESS_THROTTLE_MS = 500L
        const val MAX_UI_FAILURE_DETAILS = 200

        /** 终态：写入这些 phase 时无条件 flush（计数精确性优先于节流）。 */
        private val TERMINAL_PHASES = setOf(
            SyncPhase.COMPLETED,
            SyncPhase.PARTIAL_FAILED,
            SyncPhase.FAILED,
            SyncPhase.CANCELLED
        )
    }

    /**
     * 清空当前轮次的活跃下载、活跃删除、失败明细、完成路径集合与待发布脏状态。每轮 `executeSync`
     * 开始时调用（替代原先 local 变量天然每轮新建的语义）。
     */
    fun beginSyncRun() {
        stateLock.withLock {
            activeDownloadsMap.clear()
            activeDeletesMap.clear()
            failuresList.clear()
            completedPathsSet.clear()
            completedPathsCache = null
            pendingTransferredSoFar = 0L
            pendingTotalDownloadBytes = 0L
            pendingCompletedFiles = 0
            pendingTotalFiles = 0
            pendingSpeedBytesPerSec = null
            pendingStageCompletedFiles = 0
            pendingStageTotalFiles = 0
            pendingFailedFiles = 0
            pendingUncertainFiles = 0
            hasPendingDownloadState = false
            hasPendingDeleteState = false
            hasPendingCompletedPaths = false
            resetCountersOnNextFrame = true
            runOwner = null
        }
    }

    /**
     * 发布本轮运行帧并登记它的持有者 [owner]（替代成对调用的 [beginSyncRun] 与 `value` 写入）。
     * 归属记录在写帧之前预分配，帧一旦生效立即登记：即便 setter 在通知观察者时抛错，只要新帧
     * 已可见，认领仍然保留，留给 [terminateDeadRun] 终结；帧未生效则不认领。
     */
    fun startRun(owner: Any?, frame: SyncProgress) {
        val claimed = owner?.let { RunOwner(it, frame.relationId) }
        stateLock.withLock {
            beginSyncRun()
            pendingTotalFiles = frame.totalFiles
            pendingStageTotalFiles = frame.stageTotalFiles
            writeFrame(frame, claimed)
        }
    }

    /**
     * 统一运行中从 DELETE_BOTH 阶段过渡到 DELETE_LOCAL / DOWNLOAD 阶段（或从 DELETE_LOCAL 过渡到
     * DOWNLOAD）：清空活跃删除与删除脏标记、保留运行帧归属 [runOwner]、已完成路径、失败明细、总起始时间
     * 与已完成总数，并开启下载阶段计时。
     */
    fun transitionToDownload(frame: SyncProgress) {
        stateLock.withLock {
            activeDeletesMap.clear()
            hasPendingDeleteState = false
            hasPendingCompletedPaths = false
            pendingStageCompletedFiles = 0
            pendingStageTotalFiles = frame.stageTotalFiles
            pendingTotalFiles = frame.totalFiles
            val base = _progress.value
            val nextFrame = frame.copy(
                completedFiles = maxOf(base.completedFiles, frame.completedFiles),
                startTimeMs = base.startTimeMs.takeIf { it > 0L } ?: frame.startTimeMs,
                completedPaths = completedPathsSet.toSet(),
                failures = failuresList.toList(),
                activeDeletes = emptyList(),
            )
            pendingCompletedFiles = maxOf(pendingCompletedFiles, nextFrame.completedFiles)
            frameWriteProbe?.invoke(FrameWritePoint.BEFORE_WRITE, nextFrame)
            lastProgressUpdateMs = currentTimeMs()
            commitFrameLocked(nextFrame, claimed = runOwner)
        }
    }

    /**
     * 由当前运行帧的登记持有者 [owner] 按指定终态 [phase] 收尾仍在运行的进度帧（例如跨阶段交接或
     * 预检抛 CE / 普通异常导致下一阶段尚未写出终态）：在 [stateLock] 内重读归属、relationId 与
     * isRunning，全部相符才将当前帧改写为 `phase` / `isRunning = false`（经终态写入强制 flush，保留
     * 已完成计数与路径）；已有终态、其他关系、旧轮或尚未发布运行帧时返回 false 且保持原值。
     * 不提前清空 [runOwner]：写帧成功时由 [updateRunOwnerLocked] 清除；写前探针抛错则保留归属供
     * [terminateDeadRun] 兜底。
     */
    fun finishClaimedRun(owner: Any?, relationId: Long, phase: SyncPhase): Boolean = stateLock.withLock {
        val claimed = runOwner ?: return@withLock false
        if (claimed.owner !== owner || claimed.relationId != relationId) return@withLock false
        val current = _progress.value
        if (!current.isRunning || current.relationId != relationId) return@withLock false
        value = current.copy(phase = phase, isRunning = false)
        true
    }

    /**
     * 运行体已因 Error 退栈时，由登记的持有者 [owner] 终结自己那一帧：在 [stateLock] 内重读归属、
     * relationId 与 isRunning，全部相符才把当前帧改写为 FAILED／isRunning=false（经终态写入强制 flush，
     * 保留已完成计数与路径）。已有终态、其他关系、同关系的旧轮或尚未发布运行帧时保持原值。
     */
    fun terminateDeadRun(owner: Any?, relationId: Long): Boolean = stateLock.withLock {
        val claimed = runOwner ?: return@withLock false
        if (claimed.owner !== owner || claimed.relationId != relationId) return@withLock false
        runOwner = null
        val current = _progress.value
        if (!current.isRunning || current.relationId != relationId) return@withLock false
        value = current.copy(phase = SyncPhase.FAILED, isRunning = false)
        true
    }

    /** 重置进度为初始空状态（原 [SyncEngine.resetProgress]）。若同步正在运行则拒绝重置。 */
    fun reset() {
        if (!stateLock.tryLock()) return
        try {
            if (_progress.value.isRunning) return
            runOwner = null
            _progress.value = SyncProgress()
        } finally {
            stateLock.unlock()
        }
    }

    /**
     * 标记某个下载开始：加入活跃集合并（在节流窗口允许时）刷新进度。
     */
    suspend fun beginDownload(
        relativePath: String,
        fileName: String,
        totalBytes: Long,
        transferredSoFar: Long,
        totalDownloadBytes: Long,
        completedFiles: Int,
        totalFiles: Int
    ) {
        stateLock.withLock {
            activeDownloadsMap[relativePath] = ActiveDownload(
                transferId = ++nextTransferId,
                fileName = fileName,
                totalBytes = totalBytes
            )
            stashDownloadStateLocked(transferredSoFar, totalDownloadBytes, completedFiles, totalFiles)
            maybeFlushLocked()
        }
    }

    /**
     * 下载进度回调（原 site B）。**非 suspend**——[RemoteFileClient.downloadTo] 的
     * `onProgress` 是普通 lambda，沿用 `tryLock`/`unlock` 模式；抢锁失败则跳过本次
     * 更新（与原实现一致）。
     *
     * 节流：距上次发布 ≥ [PROGRESS_THROTTLE_MS] 才真正写 StateFlow；窗口内的事件
     * 记入待发布快照，由下一次 flush 一并带出。
     */
    fun reportDownloadProgress(
        relativePath: String,
        fileName: String,
        transferred: Long,
        total: Long,
        fileTotalBytes: Long,
        transferredSoFar: Long,
        totalDownloadBytes: Long,
        completedFiles: Int,
        totalFiles: Int
    ) {
        val locked = stateLock.tryLock()
        if (locked) {
            try {
                activeDownloadsMap[relativePath] = ActiveDownload(
                    transferId = activeDownloadsMap[relativePath]?.transferId ?: ++nextTransferId,
                    fileName = fileName,
                    progress = if (total > 0) transferred.toFloat() / total else 0f,
                    transferredBytes = transferred,
                    totalBytes = fileTotalBytes
                )
                val currentTransferred =
                    transferredSoFar + activeDownloadsMap.values.sumOf { it.transferredBytes }
                val effectiveStartMs = _progress.value.downloadStartTimeMs.takeIf { it > 0L }
                    ?: _progress.value.startTimeMs
                val elapsed = currentTimeMs() - effectiveStartMs
                pendingSpeedBytesPerSec = if (elapsed > 1_000L) {
                    currentTransferred * 1_000L / elapsed
                } else {
                    0L
                }
                stashDownloadStateLocked(transferredSoFar, totalDownloadBytes, completedFiles, totalFiles)
                maybeFlushLocked()
            } finally {
                stateLock.unlock()
            }
        }
    }

    /**
     * 下载成功完成：记录 completedPath、移出活跃集合；发布走 500ms 节流
     * （被抑制的终计数由 phase 变化/终态写入强制 flush 补齐，语义不丢）。
     */
    suspend fun completeDownload(
        relativePath: String,
        transferredSoFar: Long,
        totalDownloadBytes: Long,
        completedFiles: Int,
        totalFiles: Int
    ) {
        stateLock.withLock {
            if (completedPathsSet.add(relativePath)) completedPathsCache = null
            activeDownloadsMap.remove(relativePath)
            stashDownloadStateLocked(transferredSoFar, totalDownloadBytes, completedFiles, totalFiles)
            hasPendingCompletedPaths = true
            maybeFlushLocked()
        }
    }

    /**
     * 下载失败：仅移出活跃集合，不计入 completedPaths（对应原 site C / site E）。
     */
    suspend fun removeActiveDownload(relativePath: String) {
        stateLock.withLock {
            activeDownloadsMap.remove(relativePath)
        }
    }

    /**
     * 删除动作成功（删除循环中）：记录 completedPath；路径集发布走节流，
     * `toSet()` 拷贝仅发生在真实发布时。
     */
    suspend fun markDeleted(relativePath: String) {
        stateLock.withLock {
            if (completedPathsSet.add(relativePath)) completedPathsCache = null
            hasPendingCompletedPaths = true
            maybeFlushLocked()
        }
    }

    /** 标记某个并发删除动作开始：仅登记文件名，进度发布走 500ms 节流阀。 */
    fun beginDelete(
        relativePath: String,
        fileName: String,
        completedFiles: Int,
        totalFiles: Int,
        stageTotalFiles: Int = totalFiles,
    ) {
        stateLock.withLock {
            activeDeletesMap[relativePath] = fileName
            pendingCompletedFiles = maxOf(pendingCompletedFiles, completedFiles)
            pendingTotalFiles = totalFiles
            pendingStageCompletedFiles = maxOf(pendingStageCompletedFiles, completedFiles)
            pendingStageTotalFiles = stageTotalFiles
            hasPendingDeleteState = true
            resetCountersOnNextFrame = false
            maybeFlushLocked()
        }
    }

    /** 标记某个并发删除动作结束（成功/失败/不确定）：移出活跃集合并按单调上界刷新待发布计数。 */
    fun endDelete(
        relativePath: String,
        completedFiles: Int,
        failedFiles: Int,
        uncertainFiles: Int,
        totalFiles: Int,
    ) {
        stateLock.withLock {
            activeDeletesMap.remove(relativePath)
            pendingCompletedFiles = maxOf(pendingCompletedFiles, completedFiles)
            pendingTotalFiles = totalFiles
            pendingStageCompletedFiles = maxOf(pendingStageCompletedFiles, completedFiles)
            if (pendingStageTotalFiles <= 0) pendingStageTotalFiles = totalFiles
            pendingFailedFiles = maxOf(pendingFailedFiles, failedFiles)
            pendingUncertainFiles = maxOf(pendingUncertainFiles, uncertainFiles)
            hasPendingDeleteState = true
            resetCountersOnNextFrame = false
            maybeFlushLocked()
        }
    }

    /**
     * 权威结束删除阶段：锁内直接清空活跃集合与删除脏标记并写入单调终态计数，
     * 不经由 [applyRequestedChanges] 基线相等合并，避免迟到 [endDelete] 回退计数或残留活跃项。
     * 若 [finalizeFrame] 保持 `isRunning = true`（例如统一运行中 DELETE_BOTH 完成后继续下载），
     * 保留原 [runOwner] 归属以便后续阶段发生 Error 时仍可终结运行帧。
     */
    fun finishDelete(
        completedFiles: Int,
        failedFiles: Int,
        uncertainFiles: Int,
        totalFiles: Int,
        finalizeFrame: (SyncProgress) -> SyncProgress = { it },
    ) {
        stateLock.withLock {
            activeDeletesMap.clear()
            pendingCompletedFiles = maxOf(pendingCompletedFiles, completedFiles)
            pendingStageCompletedFiles = maxOf(pendingStageCompletedFiles, completedFiles)
            pendingFailedFiles = maxOf(pendingFailedFiles, failedFiles)
            pendingUncertainFiles = maxOf(pendingUncertainFiles, uncertainFiles)
            val resolvedStageTotal = pendingStageTotalFiles.takeIf { it > 0 } ?: totalFiles
            pendingTotalFiles = totalFiles
            pendingStageTotalFiles = resolvedStageTotal
            hasPendingDeleteState = false
            var base = _progress.value
            val monotonicWithBase = base.isRunning && !resetCountersOnNextFrame
            resetCountersOnNextFrame = false
            if (hasPendingDownloadState) {
                base = flushDownloadStateLocked(base)
            } else if (hasPendingCompletedPaths) {
                base = base.copy(completedPaths = completedPathsSet.toSet())
                hasPendingCompletedPaths = false
            }
            val nextFrame = finalizeFrame(
                base.copy(
                    isRunning = false,
                    completedFiles = monotonicCount(monotonicWithBase, base.completedFiles, pendingCompletedFiles),
                    totalFiles = totalFiles,
                    failedFiles = monotonicCount(monotonicWithBase, base.failedFiles, pendingFailedFiles),
                    uncertainFiles = monotonicCount(monotonicWithBase, base.uncertainFiles, pendingUncertainFiles),
                    stageCompletedFiles = monotonicCount(
                        monotonicWithBase, base.stageCompletedFiles, pendingStageCompletedFiles,
                    ),
                    stageTotalFiles = resolvedStageTotal,
                    activeDeletes = emptyList(),
                    failures = failuresList.toList(),
                )
            )
            frameWriteProbe?.invoke(FrameWritePoint.BEFORE_WRITE, nextFrame)
            lastProgressUpdateMs = currentTimeMs()
            commitFrameLocked(nextFrame, claimed = if (nextFrame.isRunning) runOwner else null)
        }
    }

    /** 记录一条 UI 失败明细（上限 [MAX_UI_FAILURE_DETAILS]；不含路径与原始异常文案）。 */
    fun recordFailure(item: SyncFailureItem) {
        stateLock.withLock {
            if (failuresList.size < MAX_UI_FAILURE_DETAILS) {
                failuresList.add(item)
                hasPendingDeleteState = true
            }
        }
    }

    /** 当前失败明细快照（用于终态 `SyncProgress` 构造）。 */
    fun failuresSnapshot(): List<SyncFailureItem> = stateLock.withLock { failuresList.toList() }

    /** 当前已完成路径集合的快照（用于最终 `SyncProgress` 构造）。 */
    fun completedPathsSnapshot(): Set<String> = stateLock.withLock { completedPathsSet.toSet() }

    /**
     * 记录事件的最新计数快照并置下载相位脏标记（必须持有 [stateLock]）。
     */
    private fun stashDownloadStateLocked(
        transferredSoFar: Long,
        totalDownloadBytes: Long,
        completedFiles: Int,
        totalFiles: Int
    ) {
        pendingTransferredSoFar = transferredSoFar
        pendingTotalDownloadBytes = totalDownloadBytes
        pendingCompletedFiles = maxOf(pendingCompletedFiles, completedFiles)
        pendingTotalFiles = totalFiles
        hasPendingDownloadState = true
        resetCountersOnNextFrame = false
    }

    private fun hasPendingStateLocked(): Boolean =
        hasPendingDownloadState || hasPendingDeleteState || hasPendingCompletedPaths

    /**
     * 节流窗口允许时发布脏状态（必须持有 [stateLock]）。
     */
    private fun maybeFlushLocked() {
        if (!hasPendingStateLocked()) return
        if (currentTimeMs() - lastProgressUpdateMs < PROGRESS_THROTTLE_MS) return
        publishPendingLocked(ignoreWindow = false)
    }

    /**
     * 发布待发布状态（必须持有 [stateLock]）。[ignoreWindow]=true 用于强制发布点
     * （phase 变化/终态）。发布完成后各类脏标记清零、节流时钟前移。
     */
    private fun publishPendingLocked(ignoreWindow: Boolean) {
        val throttled = !hasPendingStateLocked() ||
            currentTimeMs() - lastProgressUpdateMs < PROGRESS_THROTTLE_MS
        if (!ignoreWindow && throttled) {
            return
        }
        var next = _progress.value
        var changed = false
        if (hasPendingDeleteState) {
            next = flushDeleteStateLocked(next)
            changed = true
        }
        if (hasPendingDownloadState) {
            next = flushDownloadStateLocked(next)
            changed = true
        } else if (hasPendingCompletedPaths) {
            // 仅路径集合脏：补齐 completedPaths。调用方没有 beginDelete/endDelete 计数来源时
            // （下载页运行的 DELETE_LOCAL 循环只调 markDeleted），这里把计数抬到本轮已完成路径数，
            // 否则删除阶段的 completedFiles 会一直停在进入阶段时的值。一轮内路径集只增不减，
            // 取 max 只升不降，与下载/删除状态刷出的计数互不回退。
            next = next.copy(
                completedPaths = completedPathsSet.toSet(),
                completedFiles = maxOf(next.completedFiles, completedPathsSet.size)
            )
            hasPendingCompletedPaths = false
            changed = true
        }
        if (changed) _progress.value = next
        lastProgressUpdateMs = currentTimeMs()
    }

    private fun flushDownloadStateLocked(base: SyncProgress): SyncProgress {
        val activeTransferred = activeDownloadsMap.values.sumOf { it.transferredBytes }
        val totalTransferred = pendingTransferredSoFar + activeTransferred
        val updated = base.copy(
            activeDownloads = activeDownloadsMap.values.toList(),
            transferredBytes = totalTransferred,
            totalBytes = pendingTotalDownloadBytes,
            completedFiles = maxOf(base.completedFiles, pendingCompletedFiles),
            totalFiles = pendingTotalFiles,
            currentFileName = activeDownloadsMap.values.firstOrNull()?.fileName ?: base.currentFileName,
            currentFileProgress = activeDownloadsMap.values.firstOrNull()?.progress ?: base.currentFileProgress,
            speedBytesPerSec = pendingSpeedBytesPerSec ?: base.speedBytesPerSec,
            completedPaths = completedPathsSnapshotLocked(),
            failures = failuresList.toList(),
        )
        hasPendingDownloadState = false
        hasPendingCompletedPaths = false
        pendingSpeedBytesPerSec = null
        return updated
    }

    private fun flushDeleteStateLocked(base: SyncProgress): SyncProgress {
        val active = activeDeletesMap.values.toList()
        val updated = base.copy(
            completedFiles = maxOf(base.completedFiles, pendingCompletedFiles),
            totalFiles = pendingTotalFiles,
            failedFiles = maxOf(base.failedFiles, pendingFailedFiles),
            uncertainFiles = maxOf(base.uncertainFiles, pendingUncertainFiles),
            stageCompletedFiles = maxOf(base.stageCompletedFiles, pendingStageCompletedFiles),
            stageTotalFiles = pendingStageTotalFiles,
            activeDeletes = active,
            currentFileName = active.firstOrNull() ?: base.currentFileName,
            failures = failuresList.toList(),
            completedPaths = if (hasPendingCompletedPaths) completedPathsSet.toSet() else base.completedPaths,
        )
        hasPendingDeleteState = false
        hasPendingCompletedPaths = false
        return updated
    }

    /**
     * 将基于 [baseline] 生成的请求合并进当前（已 flush）状态。phase 变化通常来自
     * `value = value.copy(phase = ...)`：其余字段仍是旧快照，不能覆盖刚发布的终计数；
     * 同轮运行内 [completedFiles] / [stageCompletedFiles] 单调递增不回退。
     */
    private fun SyncProgress.applyRequestedChanges(
        baseline: SyncProgress,
        requested: SyncProgress,
        monotonic: Boolean,
    ): SyncProgress {
        val mergedCompleted = if (monotonic) {
            maxOf(completedFiles, requested.completedFiles)
        } else {
            pick(requested.completedFiles, baseline.completedFiles, completedFiles)
        }
        val sameStage = monotonic && (requested.phase == baseline.phase || requested.phase in TERMINAL_PHASES)
        val mergedStageCompleted = if (sameStage) {
            maxOf(stageCompletedFiles, requested.stageCompletedFiles)
        } else {
            pick(requested.stageCompletedFiles, baseline.stageCompletedFiles, stageCompletedFiles)
        }
        return copy(
            isRunning = pick(requested.isRunning, baseline.isRunning, isRunning),
            totalFiles = pick(requested.totalFiles, baseline.totalFiles, totalFiles),
            completedFiles = mergedCompleted,
            failedFiles = pick(requested.failedFiles, baseline.failedFiles, failedFiles),
            totalBytes = pick(requested.totalBytes, baseline.totalBytes, totalBytes),
            transferredBytes = pick(requested.transferredBytes, baseline.transferredBytes, transferredBytes),
            currentFileName = pick(requested.currentFileName, baseline.currentFileName, currentFileName),
            currentFileProgress = pick(
                requested.currentFileProgress, baseline.currentFileProgress, currentFileProgress,
            ),
            activeDownloads = pick(requested.activeDownloads, baseline.activeDownloads, activeDownloads),
            speedBytesPerSec = pick(requested.speedBytesPerSec, baseline.speedBytesPerSec, speedBytesPerSec),
            phase = pick(requested.phase, baseline.phase, phase),
            relationId = pick(requested.relationId, baseline.relationId, relationId),
            relationName = pick(requested.relationName, baseline.relationName, relationName),
            localBasePath = pick(requested.localBasePath, baseline.localBasePath, localBasePath),
            startTimeMs = pick(requested.startTimeMs, baseline.startTimeMs, startTimeMs),
            completedPaths = pick(requested.completedPaths, baseline.completedPaths, completedPaths),
            uncertainFiles = pick(requested.uncertainFiles, baseline.uncertainFiles, uncertainFiles),
            remoteDeleteReviewCode = pick(
                requested.remoteDeleteReviewCode, baseline.remoteDeleteReviewCode, remoteDeleteReviewCode,
            ),
            deleteRunId = pick(requested.deleteRunId, baseline.deleteRunId, deleteRunId),
            stageCompletedFiles = mergedStageCompleted,
            stageTotalFiles = pick(requested.stageTotalFiles, baseline.stageTotalFiles, stageTotalFiles),
            downloadStartTimeMs = pick(
                requested.downloadStartTimeMs, baseline.downloadStartTimeMs, downloadStartTimeMs,
            ),
            activeDeletes = pick(requested.activeDeletes, baseline.activeDeletes, activeDeletes),
            failures = pick(requested.failures, baseline.failures, failures),
        )
    }
}

private fun <T> pick(requested: T, baseline: T, current: T): T =
    if (requested != baseline) requested else current

private fun monotonicCount(monotonic: Boolean, base: Int, pending: Int): Int =
    if (monotonic) maxOf(base, pending) else pending
