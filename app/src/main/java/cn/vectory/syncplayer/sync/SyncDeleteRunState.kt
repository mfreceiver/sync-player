package cn.vectory.syncplayer.sync

import android.content.Context
import cn.vectory.syncplayer.data.local.entity.SyncLogEntity
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncRelation
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.data.repository.SyncLogRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.debug.DebugLogger
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.storage.StoragePaths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** 并发云端删除（DELETE_BOTH）SFTP 最大 lane 数（T4：与下载 3 路对齐，便于日后调优）。 */
internal const val DELETE_MAX_CONCURRENCY = 3

/** SMB 双端删除固定单 lane（ADR-042：逐文件空目录检查与共享隔离目录并发会互相误判）。 */
internal const val DELETE_SMB_CONCURRENCY = 1

/**
 * 按协议决定 DELETE_BOTH 最大并发 lane 数（ADR-042 / ADR-043）：
 * - SFTP：保持 [DELETE_MAX_CONCURRENCY]（3），各 lane 独享 `<runId>/lane-<n>/` 子目录并逐文件校验；
 * - SMB：固定 [DELETE_SMB_CONCURRENCY]（1），保持单 lane 串行与逐文件校验。
 */
internal fun deleteLaneCount(protocol: SyncProtocol): Int = when (protocol) {
    SyncProtocol.SFTP -> DELETE_MAX_CONCURRENCY
    SyncProtocol.SMB -> DELETE_SMB_CONCURRENCY
}

/** 逐项 DELETE_BOTH 审计日志批量落库阈值（满 64 条或阶段结束统一 logAll）。 */
internal const val DELETE_AUDIT_LOG_FLUSH_THRESHOLD = 64

internal const val DELETE_LOG_TAG = "SyncEngine"
private const val NANOS_PER_MS = 1_000_000L

/**
 * 复核错误码严重度优先级：
 * `REMOTE_DELETE_FAILED`（rename 不确定性，远端隔离区可能留有文件）> `SCAN_QUARANTINE_BLOCKED`
 * （隔离区本身受阻）> 其它停派码（如 `AUTHENTICATION_FAILED` / `HOST_KEY_MISMATCH`）；
 * 同优先级先到先得，避免早到的认证/隔离错误掩盖后发生的 rename 不确定性。
 */
private val REVIEW_CODE_PRIORITY: Map<SyncErrorCode, Int> = mapOf(
    SyncErrorCode.REMOTE_DELETE_FAILED to 3,
    SyncErrorCode.SCAN_QUARANTINE_BLOCKED to 2,
)

internal class DeleteRunState(
    val totalActions: Int,
    val overallTotalFiles: Int = totalActions,
) {
    val completed = AtomicInteger(0)
    val failed = AtomicInteger(0)
    val uncertain = AtomicInteger(0)
    val remainingActions = AtomicInteger(totalActions)
    val halted = AtomicBoolean(false)
    val reviewCode = AtomicReference<SyncErrorCode?>(null)

    fun recordReviewCode(code: SyncErrorCode) {
        val incomingPriority = REVIEW_CODE_PRIORITY[code] ?: 1
        while (true) {
            val current = reviewCode.get()
            val currentPriority = current?.let { REVIEW_CODE_PRIORITY[it] ?: 1 } ?: 0
            if (currentPriority >= incomingPriority) return
            if (reviewCode.compareAndSet(current, code)) return
        }
    }

    fun halt(code: SyncErrorCode) {
        recordReviewCode(code)
        halted.set(true)
    }

    fun mergedReviewCode(fallback: SyncErrorCode? = null): SyncErrorCode? {
        val recorded = reviewCode.get()
        if (fallback == null) return recorded
        if (recorded == null) return fallback
        val recordedPriority = REVIEW_CODE_PRIORITY[recorded] ?: 1
        val fallbackPriority = REVIEW_CODE_PRIORITY[fallback] ?: 1
        return if (fallbackPriority > recordedPriority) fallback else recorded
    }

    fun counts(overrideCode: SyncErrorCode? = reviewCode.get()): RunCounts {
        val done = completed.get()
        val fail = failed.get()
        val unc = uncertain.get()
        return RunCounts(
            done = done,
            failed = fail,
            uncertain = unc,
            notStarted = (totalActions - done - fail - unc).coerceAtLeast(0),
            code = overrideCode,
        )
    }
}

internal class DeleteRunMetrics {
    private val startNanos = System.nanoTime()
    val sessionInitNanos = AtomicLong(0L)
    val connectNanos = AtomicLong(0L)
    val preStatNanos = AtomicLong(0L)
    val renameNanos = AtomicLong(0L)
    val postStatNanos = AtomicLong(0L)
    val rmNanos = AtomicLong(0L)
    val localNanos = AtomicLong(0L)
    val logNanos = AtomicLong(0L)

    fun recordAttempt(attempt: RemoteDeleteAttempt) {
        preStatNanos.addAndGet(attempt.preStatNanos)
        renameNanos.addAndGet(attempt.renameNanos)
        postStatNanos.addAndGet(attempt.postStatNanos)
        rmNanos.addAndGet(attempt.rmNanos)
    }

    fun format(items: Int, lanes: Int): String {
        val totalMs = (System.nanoTime() - startNanos) / NANOS_PER_MS
        return "DELETE_BOTH metrics: items=$items lanes=$lanes totalMs=$totalMs " +
            "sessionInitMs=${sessionInitNanos.get() / NANOS_PER_MS} " +
            "connectMs=${connectNanos.get() / NANOS_PER_MS} " +
            "preStatMs=${preStatNanos.get() / NANOS_PER_MS} " +
            "renameMs=${renameNanos.get() / NANOS_PER_MS} " +
            "postStatMs=${postStatNanos.get() / NANOS_PER_MS} " +
            "rmMs=${rmNanos.get() / NANOS_PER_MS} " +
            "localMs=${localNanos.get() / NANOS_PER_MS} " +
            "logMs=${logNanos.get() / NANOS_PER_MS}"
    }
}

internal class DeleteAuditBuffer(
    private val syncLogRepository: SyncLogRepository,
    private val context: Context,
    private val metrics: DeleteRunMetrics,
) {
    private val lock = Any()
    private val pending = ArrayDeque<SyncLogEntity>()

    fun enqueueDeferred(action: SyncAction, status: String, error: Exception? = null) {
        val entry = SyncLogEntity(
            dryRun = false,
            action = "DELETE_BOTH",
            relativePath = "",
            fileSize = action.fileSize,
            status = status,
            errorMessage = error?.let { syncErrorMessage(it, context) },
        )
        synchronized(lock) { pending.addLast(entry) }
    }

    suspend fun enqueue(action: SyncAction, status: String, error: Exception? = null) {
        val entry = SyncLogEntity(
            dryRun = false,
            action = "DELETE_BOTH",
            relativePath = "",
            fileSize = action.fileSize,
            status = status,
            errorMessage = error?.let { syncErrorMessage(it, context) },
        )
        val toFlush = synchronized(lock) {
            pending.addLast(entry)
            if (pending.size >= DELETE_AUDIT_LOG_FLUSH_THRESHOLD) {
                val batch = pending.toList()
                pending.clear()
                batch
            } else {
                null
            }
        }
        if (toFlush != null) flushBatch(toFlush, checkActiveAfter = true)
    }

    suspend fun flushAll(checkActiveAfter: Boolean = true) {
        val toFlush = synchronized(lock) {
            if (pending.isEmpty()) return
            val batch = pending.toList()
            pending.clear()
            batch
        }
        flushBatch(toFlush, checkActiveAfter)
    }

    private suspend fun flushBatch(batch: List<SyncLogEntity>, checkActiveAfter: Boolean) {
        val start = System.nanoTime()
        try {
            withContext(NonCancellable) {
                syncLogRepository.logAll(batch)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            DebugLogger.w(DELETE_LOG_TAG, SyncSafeLog.failure("DELETE_BOTH audit", e))
        } finally {
            metrics.logNanos.addAndGet(System.nanoTime() - start)
        }
        // 已开始的批写受 NonCancellable 保护完成后，必须恢复检查外层取消状态（红线 2）。
        if (checkActiveAfter) currentCoroutineContext().ensureActive()
    }
}

internal data class DeleteRunTarget(
    val relation: SyncRelation,
    val source: SyncSource,
    val endpoint: DeleteEndpoint,
    val runId: String,
)

internal data class DeleteRunPorts(
    val videoRepository: VideoRepository,
    val playbackRepository: PlaybackRepository,
    val remoteFileClientFactory: RemoteFileClientFactory,
    val storagePaths: StoragePaths,
    val progressPublisher: SyncProgressPublisher,
    val storagePort: SyncStoragePort,
    val deleteAuthorizations: DeleteAuthorizations,
)

internal class DeleteRunSession(
    val target: DeleteRunTarget,
    val lane0Client: RemoteFileClient,
    val state: DeleteRunState,
    val metrics: DeleteRunMetrics,
    val auditBuffer: DeleteAuditBuffer,
    val ports: DeleteRunPorts,
) {
    val runId: String get() = target.runId
    val abortedRetryDisconnects: MutableSet<RemoteFileClient> =
        Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap<RemoteFileClient, Boolean>()))

    private val siblingCloseFailure = AtomicReference<Throwable?>(null)

    fun recordSiblingCloseFailure(error: Throwable) {
        runCatching {
            DebugLogger.w(DELETE_LOG_TAG, SyncSafeLog.failure("DELETE_BOTH lane close", error))
        }
        while (true) {
            val current = siblingCloseFailure.get()
            if (current is Error) return
            val next = if (current == null || error is Error) error else current
            if (siblingCloseFailure.compareAndSet(current, next)) return
        }
    }

    fun takeSiblingCloseFailure(): Throwable? = siblingCloseFailure.getAndSet(null)

    suspend fun verifyLocalAuthorization(
        action: SyncAction,
        authorization: DeleteAuthorization?,
    ): Boolean {
        if (authorization == null || authorization.endpoint != target.endpoint) return false
        val row = ports.videoRepository.getByRelativePathAndRelationId(
            action.relativePath, target.relation.id,
        ) ?: return false
        return authorization.matches(row) &&
            ports.playbackRepository.getByVideoId(row.id)?.isTrashed == true
    }
}
