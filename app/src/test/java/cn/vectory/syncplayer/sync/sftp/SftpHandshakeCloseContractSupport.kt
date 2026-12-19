package cn.vectory.syncplayer.sync.sftp

import net.schmizz.sshj.SSHClient
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory

internal const val LOOPBACK_HOST = "127.0.0.1"
internal const val PARTIAL_IDENT = "SSH-2.0-Op"
internal const val VALID_SERVER_IDENT = "SSH-2.0-OpenSSH_9.0\r\n"
internal const val SERVER_BACKLOG = 64
internal const val SAMPLE_TIMEOUT_MS = 10_000L
internal const val STEP_TIMEOUT_MS = 5_000L
internal const val ISOLATION_STEP_TIMEOUT_MS = 2_500L
internal const val RECLAIM_DISCONNECT_TIMEOUT_MS = 3_000L
internal const val THREAD_JOIN_TIMEOUT_MS = 3_000L
internal const val RECLAIM_SCOPE_SHUTDOWN_MS = 1_000L
internal const val METHOD_ANNOTATION_SAFETY_RESERVE_SEC = 5L
// Fault reclaim may use up to 2s of the 5s safety reserve after work budget expiry
// (keeping >= 3s before JUnit @Test(timeout), with @After reclaim-scope shutdown capped at 1s).
internal const val FAULT_RECLAIM_EXTRA_MARGIN_MS = 2_000L
internal const val RECLAIM_SHUTDOWN_RESERVE_MS = 500L
internal const val LATE_HANDLE_SWEEP_SLICE_MS = 50L
internal const val MAX_IDENT_LINE_BYTES = 255
internal const val DRAIN_BUFFER_BYTES = 256
internal const val SSH_PACKET_LENGTH_BYTES = 4
internal const val MAX_KEXINIT_PACKET_BYTES = 65_536
internal const val SSH_MSG_KEXINIT = 20
internal const val LF_BYTE = 0x0A
internal const val BYTE_MASK = 0xFF
internal const val MAX_CAUSE_CHAIN_DEPTH = 16
internal const val CLEANUP_STAGE_HANDLE_SUPPLIER = "handle-supplier"
internal const val CLEANUP_STAGE_HANDLE_CLOSE = "handle-close"
internal const val CLEANUP_STAGE_CLIENT_DISCONNECT = "client-disconnect"
internal const val CLEANUP_STAGE_ADAPTER_CLEANUP = "adapter-cleanup"
internal const val DETAIL_EXECUTION_CYCLE = "execution-cycle"
internal const val DETAIL_EXECUTION_DEPTH = "execution-depth"
internal const val DETAIL_EXECUTION_CAUSE_UNREADABLE = "execution-cause-unreadable"
internal const val DETAIL_SANITIZATION_FAILED = "sanitization-failed"

/** Sentinel thrown when remaining test/sample budget is exhausted and no further waiting is allowed. */
internal class BudgetExhaustedException : TimeoutException()

/** Sentinel thrown by fixture helpers with a static sanitized detail tag (never raw messages or peer text). */
internal class FixtureStepException(val detail: String) : Exception()

/** Internal signal converted to a cause-free [AssertionError] at the loopback test report boundary. */
internal class SanitizedFailureSignal(val sanitizedMessage: String) : Error()

internal data class FrozenStage(
    val variant: String,
    val sampleIndex: Int,
    val stage: String,
)

internal class StageTracker(initialVariant: String, initialSampleIndex: Int = 0) {
    @Volatile
    var variant: String = initialVariant

    @Volatile
    var sampleIndex: Int = initialSampleIndex

    @Volatile
    var stage: String = "init"

    fun beginSample(index: Int, variantId: String) {
        variant = variantId
        sampleIndex = index
        stage = "sample-init"
    }

    fun freeze(): FrozenStage = FrozenStage(variant, sampleIndex, stage)
}

internal fun formatSanitizedMessage(
    variant: String,
    sampleIndex: Int,
    stage: String,
    exceptionClass: String,
    detail: String? = null,
): String {
    val base = "variant=$variant sample=#$sampleIndex stage=$stage exception=$exceptionClass"
    return if (detail != null) "$base detail=$detail" else base
}

internal fun failSanitized(
    tracker: StageTracker,
    exceptionClass: String,
    detail: String? = null,
): Nothing {
    throw SanitizedFailureSignal(
        formatSanitizedMessage(
            variant = tracker.variant,
            sampleIndex = tracker.sampleIndex,
            stage = tracker.stage,
            exceptionClass = exceptionClass,
            detail = detail,
        ),
    )
}

internal data class UnwrappedCause(
    val exceptionClass: String,
    val detail: String? = null,
    val signalMessage: String? = null,
)

private class CauseReadResult(
    val cause: Throwable?,
    val unreadable: Boolean,
)

internal fun unwrapExecutionCause(root: Throwable): UnwrappedCause {
    val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var cur: Throwable = root
    var depth = 0
    var result: UnwrappedCause? = null
    while (result == null) {
        if (!visited.add(cur)) {
            result = UnwrappedCause(cur.javaClass.name, detail = DETAIL_EXECUTION_CYCLE)
        } else if (cur !is ExecutionException) {
            result = buildLeafUnwrappedCause(cur)
        } else {
            depth++
            val read = readExecutionCauseOnce(cur)
            val next = read.cause
            val resolved = resolveExecutionStep(cur, read, depth, visited)
            if (resolved != null || next == null) {
                result = resolved ?: UnwrappedCause(cur.javaClass.name)
            } else {
                cur = next
            }
        }
    }
    return result
}

private fun buildLeafUnwrappedCause(t: Throwable): UnwrappedCause = when (t) {
    is SanitizedFailureSignal -> UnwrappedCause(
        exceptionClass = t.javaClass.name,
        signalMessage = t.sanitizedMessage,
    )
    is FixtureStepException -> UnwrappedCause(
        exceptionClass = t.javaClass.name,
        detail = t.detail,
    )
    else -> UnwrappedCause(exceptionClass = t.javaClass.name)
}

private fun readExecutionCauseOnce(t: ExecutionException): CauseReadResult =
    try {
        CauseReadResult(cause = t.cause, unreadable = false)
    } catch (@Suppress("SwallowedException") _: Throwable) {
        CauseReadResult(cause = null, unreadable = true)
    }

private fun resolveExecutionStep(
    cur: ExecutionException,
    read: CauseReadResult,
    depth: Int,
    visited: Set<Throwable>,
): UnwrappedCause? = when {
    read.unreadable -> UnwrappedCause(cur.javaClass.name, detail = DETAIL_EXECUTION_CAUSE_UNREADABLE)
    read.cause == null -> UnwrappedCause(cur.javaClass.name)
    depth >= MAX_CAUSE_CHAIN_DEPTH -> {
        val detail = if (visited.contains(read.cause)) DETAIL_EXECUTION_CYCLE else DETAIL_EXECUTION_DEPTH
        UnwrappedCause(cur.javaClass.name, detail = detail)
    }
    else -> null
}

internal fun toSanitizedMessage(frozen: FrozenStage, t: Throwable): String {
    val unwrapped = unwrapExecutionCause(t)
    return unwrapped.signalMessage ?: formatSanitizedMessage(
        variant = frozen.variant,
        sampleIndex = frozen.sampleIndex,
        stage = frozen.stage,
        exceptionClass = unwrapped.exceptionClass,
        detail = unwrapped.detail,
    )
}

internal fun formatSanitizedThrowableSafely(frozen: FrozenStage, t: Throwable): String =
    try {
        toSanitizedMessage(frozen, t)
    } catch (@Suppress("SwallowedException") _: Throwable) {
        "variant=${frozen.variant} sample=#${frozen.sampleIndex} stage=${frozen.stage} " +
            "exception=${t.javaClass.name} detail=$DETAIL_SANITIZATION_FAILED"
    }

internal fun <T> withSanitizedBoundary(
    variant: String,
    sampleIndex: Int,
    initialStage: String,
    block: (StageTracker) -> T,
): T {
    val tracker = StageTracker(variant, sampleIndex).apply { stage = initialStage }
    return try {
        block(tracker)
    } catch (@Suppress("SwallowedException") t: Throwable) {
        val frozen = tracker.freeze()
        // Intentional sanitization boundary: strip raw cause chain, underlying message, and peer text.
        throw AssertionError(formatSanitizedThrowableSafely(frozen, t))
    }
}

internal class FailureCollector(private val tracker: StageTracker) {
    private var primaryMessage: String? = null
    private val extras = mutableListOf<String>()

    fun recordThrowable(stage: String, t: Throwable, detailOverride: String? = null) {
        if (t is SanitizedFailureSignal) {
            recordRawMessage(stage, t.sanitizedMessage)
        } else {
            val unwrapped = try {
                unwrapExecutionCause(t)
            } catch (@Suppress("SwallowedException") _: Throwable) {
                UnwrappedCause(exceptionClass = t.javaClass.name, detail = DETAIL_SANITIZATION_FAILED)
            }
            val signalMsg = unwrapped.signalMessage
            if (signalMsg != null) {
                recordRawMessage(stage, signalMsg)
            } else {
                recordEntry(stage, unwrapped.exceptionClass, detailOverride ?: unwrapped.detail)
            }
        }
    }

    fun recordCleanupFailure(stage: String, t: Throwable, detail: String? = null) {
        if (t is SanitizedFailureSignal) {
            recordRawMessage(stage, t.sanitizedMessage)
        } else {
            recordEntry(stage, t.javaClass.name, detail)
        }
    }

    fun recordEntry(stage: String, exceptionClass: String, detail: String? = null) {
        if (primaryMessage == null) {
            primaryMessage = formatSanitizedMessage(
                variant = tracker.variant,
                sampleIndex = tracker.sampleIndex,
                stage = stage,
                exceptionClass = exceptionClass,
                detail = detail,
            )
        } else {
            val base = "stage=$stage exception=$exceptionClass"
            extras += if (detail != null) "$base detail=$detail" else base
        }
    }

    private fun recordRawMessage(stage: String, message: String) {
        if (primaryMessage == null) {
            primaryMessage = message
        } else {
            extras += "stage=$stage $message"
        }
    }

    fun formatCombinedOrNull(): String? {
        val primary = primaryMessage ?: return null
        return if (extras.isEmpty()) primary else "$primary; ${extras.joinToString("; ")}"
    }

    fun throwIfAny() {
        val combined = formatCombinedOrNull() ?: return
        throw SanitizedFailureSignal(combined)
    }
}

internal fun effectiveMethodBudgetNanos(annotationTimeoutSec: Int): Long {
    val internalSec = (annotationTimeoutSec.toLong() - METHOD_ANNOTATION_SAFETY_RESERVE_SEC)
        .coerceAtLeast(1L)
    return TimeUnit.SECONDS.toNanos(internalSec)
}

internal fun faultReclaimCapNanos(methodDeadlineNanos: Long): Long =
    methodDeadlineNanos + TimeUnit.MILLISECONDS.toNanos(FAULT_RECLAIM_EXTRA_MARGIN_MS)

internal fun sampleDeadlineNanos(methodDeadlineNanos: Long): Long = minOf(
    methodDeadlineNanos,
    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SAMPLE_TIMEOUT_MS),
)

internal fun stepDeadlineNanos(sampleDeadlineNanos: Long, capMs: Long = STEP_TIMEOUT_MS): Long = minOf(
    sampleDeadlineNanos,
    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(capMs),
)

internal fun remainingBudgetNanos(deadlineNanos: Long, capMs: Long): Long {
    val leftNanos = deadlineNanos - System.nanoTime()
    if (leftNanos <= 0L) throw BudgetExhaustedException()
    return minOf(TimeUnit.MILLISECONDS.toNanos(capMs), leftNanos)
}

internal fun remainingSocketTimeoutMs(deadlineNanos: Long, capMs: Long): Int {
    val leftNanos = deadlineNanos - System.nanoTime()
    if (leftNanos <= 0L) throw BudgetExhaustedException()
    val clampedMs = TimeUnit.NANOSECONDS.toMillis(minOf(TimeUnit.MILLISECONDS.toNanos(capMs), leftNanos))
    return clampedMs.coerceAtLeast(1L).toInt()
}

internal fun checkBudgetRemaining(deadlineNanos: Long, tracker: StageTracker, stage: String) {
    tracker.stage = stage
    if (deadlineNanos - System.nanoTime() <= 0L) {
        failSanitized(tracker, BudgetExhaustedException::class.java.name, detail = "budget-exhausted")
    }
}

internal data class NamedExecutor(
    val name: String,
    val executor: ExecutorService,
)

internal data class SampleExecutors(
    val server: ExecutorService,
    val client: ExecutorService,
) {
    fun registerWith(registry: ActiveReclaimRegistry) {
        registry.registerExecutor(NamedExecutor("server", server))
        registry.registerExecutor(NamedExecutor("client", client))
    }

    fun shutdownNormalAndVerify(
        deadlineNanos: Long,
        collector: FailureCollector,
    ) {
        val entries = listOf(NamedExecutor("server", server), NamedExecutor("client", client))
        try {
            entries.forEach { it.executor.shutdown() }
            val joinDeadline = minOf(
                deadlineNanos,
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(THREAD_JOIN_TIMEOUT_MS),
            )
            val unterminated = awaitAndForceStopExecutors(entries, joinDeadline)
            if (unterminated.isNotEmpty()) {
                collector.recordEntry(
                    stage = "executor-shutdown",
                    exceptionClass = AssertionError::class.java.name,
                    detail = "unterminated-${unterminated.joinToString("+")}",
                )
            }
        } catch (t: Throwable) {
            entries.forEach { runCatching { it.executor.shutdownNow() } }
            collector.recordCleanupFailure("executor-shutdown", t, detail = "executor-shutdown-failed")
        }
    }
}

private fun awaitAndForceStopExecutors(
    entries: List<NamedExecutor>,
    joinDeadlineNanos: Long,
): List<String> {
    var interrupted = false
    val stillRunning = entries.filter { entry ->
        !awaitSingleExecutorUntil(entry.executor, joinDeadlineNanos) { interrupted = true }
    }
    if (stillRunning.isNotEmpty()) {
        stillRunning.forEach { it.executor.shutdownNow() }
    }
    val unterminated = stillRunning.filter { entry ->
        !awaitSingleExecutorUntil(entry.executor, joinDeadlineNanos) { interrupted = true }
    }.map { it.name }
    if (interrupted) Thread.currentThread().interrupt()
    return unterminated
}

private fun awaitSingleExecutorUntil(
    executor: ExecutorService,
    deadlineNanos: Long,
    onInterrupted: () -> Unit,
): Boolean {
    if (executor.isTerminated) return true
    val leftNanos = deadlineNanos - System.nanoTime()
    if (leftNanos <= 0L) return executor.isTerminated
    return try {
        executor.awaitTermination(leftNanos, TimeUnit.NANOSECONDS)
    } catch (@Suppress("SwallowedException") _: InterruptedException) {
        onInterrupted()
        executor.isTerminated
    }
}

internal fun createSampleExecutorsSanitized(variant: String, tracker: StageTracker): SampleExecutors {
    tracker.stage = "executor-create"
    var serverExec: ExecutorService? = null
    return try {
        serverExec = newSingleDaemonExecutor("s17-srv-$variant")
        val clientExec = newSingleDaemonExecutor("s17-cli-$variant")
        SampleExecutors(server = serverExec, client = clientExec)
    } catch (t: Throwable) {
        serverExec?.let { runCatching { it.shutdownNow() } }
        failSanitized(tracker, unwrapExecutionCause(t).exceptionClass, detail = "executor-create-failed")
    }
}

internal fun newSingleDaemonExecutor(name: String): ExecutorService =
    Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, name).apply { isDaemon = true }
    }

internal class ReclaimExecutorScope {
    private val seq = AtomicInteger(0)
    val executor: ExecutorService = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "s17-reclaim-${seq.incrementAndGet()}").apply { isDaemon = true }
    }

    fun close(): Boolean {
        executor.shutdownNow()
        return try {
            executor.awaitTermination(RECLAIM_SCOPE_SHUTDOWN_MS, TimeUnit.MILLISECONDS)
        } catch (@Suppress("SwallowedException") _: InterruptedException) {
            Thread.currentThread().interrupt()
            executor.isTerminated
        }
    }
}

internal data class CleanupIssue(
    val stage: String,
    val exceptionClass: String,
)

internal data class ReclaimOutcome(
    val unterminatedItems: List<String>,
    val cleanupIssues: List<CleanupIssue>,
)

internal class ActiveReclaimRegistry {
    private val closed = AtomicBoolean(false)
    private val handles = CopyOnWriteArrayList<Closeable>()
    private val handleSet = ConcurrentHashMap.newKeySet<Closeable>()
    private val handleSuppliers = CopyOnWriteArrayList<() -> Closeable?>()
    private val clients = CopyOnWriteArrayList<SSHClient>()
    private val clientSet = ConcurrentHashMap.newKeySet<SSHClient>()
    private val cleanups = CopyOnWriteArrayList<() -> Unit>()
    private val serverFutures = CopyOnWriteArrayList<Future<*>>()
    private val clientFutures = CopyOnWriteArrayList<Future<*>>()
    private val cleanupFutures = CopyOnWriteArrayList<Future<*>>()
    private val executors = CopyOnWriteArrayList<NamedExecutor>()
    private val closingOrClosed = ConcurrentHashMap.newKeySet<Closeable>()
    private val cleanupIssues = CopyOnWriteArrayList<CleanupIssue>()

    fun registerHandle(handle: Closeable) {
        if (handleSet.add(handle)) {
            handles += handle
        }
        if (closed.get()) abortiveCloseHandle(handle)
    }

    fun registerHandleSupplier(supplier: () -> Closeable?) {
        handleSuppliers += supplier
        if (closed.get()) {
            readAndTrackSuppliedHandle(supplier)?.let(::abortiveCloseHandle)
        }
    }

    fun registerClient(client: SSHClient) {
        val supplier: () -> Closeable? = { client.socket }
        if (clientSet.add(client)) {
            clients += client
            registerHandleSupplier(supplier)
        } else if (closed.get()) {
            readAndTrackSuppliedHandle(supplier)?.let(::abortiveCloseHandle)
        }
    }

    fun registerCleanup(cleanup: () -> Unit) {
        cleanups += cleanup
    }

    fun registerServerFuture(future: Future<*>) {
        serverFutures += future
        if (closed.get()) future.cancel(true)
    }

    fun registerClientFuture(future: Future<*>) {
        clientFutures += future
        if (closed.get()) future.cancel(true)
    }

    fun registerExecutor(named: NamedExecutor) {
        executors += named
    }

    fun latestClient(): SSHClient? = clients.lastOrNull()

    fun activeReclaim(
        reclaimExecutor: ExecutorService,
        methodDeadlineNanos: Long,
    ): ReclaimOutcome {
        // Stage 1: mark closed, cancel worker futures, abortive-close all known & supplied handles,
        // and interrupt tracked executors so idle/unblocked workers unwind concurrently with Stage 2.
        closed.set(true)
        cancelAllWorkerFutures()
        sweepAllHandlesAbortively()
        executors.forEach { it.executor.shutdownNow() }

        // Stage 2: run protocol disconnects & cleanups on dedicated reclaim executor, bounded by
        // min(3s, reclaim deadline - shutdown reserve) so a hung disconnect never starves Stage 4.
        val reclaimDeadline = faultReclaimCapNanos(methodDeadlineNanos)
        val cleanupCap = reclaimDeadline - TimeUnit.MILLISECONDS.toNanos(RECLAIM_SHUTDOWN_RESERVE_MS)
        val cleanupIncomplete = runBoundedCleanups(reclaimExecutor, cleanupCap)

        // Stage 3: late-handle sweep after cleanup finishes/times out.
        cancelAllWorkerFutures()
        sweepAllHandlesAbortively()

        // Stage 4: await tracked executors bounded by reclaim deadline, with one
        // extra late-handle sweep if a worker is still exiting, then collect unified unfinished list.
        val unterminatedExecutors = shutdownTrackedExecutorsBounded(reclaimDeadline)
        val unterminated = collectUnterminatedItems(cleanupIncomplete, unterminatedExecutors)
        return ReclaimOutcome(unterminated, cleanupIssues.toList())
    }

    private fun cancelAllWorkerFutures() {
        serverFutures.forEach { it.cancel(true) }
        clientFutures.forEach { it.cancel(true) }
    }

    private fun readAndTrackSuppliedHandle(supplier: () -> Closeable?): Closeable? {
        val handle = try {
            supplier()
        } catch (@Suppress("SwallowedException") t: Throwable) {
            recordCleanupIssue(CLEANUP_STAGE_HANDLE_SUPPLIER, t)
            null
        }
        if (handle != null && handleSet.add(handle)) {
            handles += handle
        }
        return handle
    }

    private fun sweepAllHandlesAbortively() {
        val attemptedThisSweep = Collections.newSetFromMap(IdentityHashMap<Closeable, Boolean>())
        for (handle in handles) {
            if (attemptedThisSweep.add(handle)) {
                abortiveCloseHandle(handle)
            }
        }
        for (supplier in handleSuppliers) {
            val handle = readAndTrackSuppliedHandle(supplier) ?: continue
            if (attemptedThisSweep.add(handle)) {
                abortiveCloseHandle(handle)
            }
        }
    }

    private fun abortiveCloseHandle(handle: Closeable) {
        if (!closingOrClosed.add(handle)) return
        configureZeroLingerBestEffort(handle)
        var closeSucceeded = false
        try {
            handle.close()
            closeSucceeded = true
        } catch (@Suppress("SwallowedException") t: Throwable) {
            recordCleanupIssue(CLEANUP_STAGE_HANDLE_CLOSE, t)
        } finally {
            if (!closeSucceeded) {
                closingOrClosed.remove(handle)
            }
        }
    }

    private fun configureZeroLingerBestEffort(handle: Closeable) {
        if (handle !is Socket) return
        val alreadyClosed = try {
            handle.isClosed
        } catch (@Suppress("SwallowedException") _: Throwable) {
            return
        }
        if (!alreadyClosed) {
            try {
                handle.setSoLinger(true, 0)
            } catch (@Suppress("SwallowedException") _: Throwable) {
                // Best-effort abortive linger; handle.close() still runs next.
            }
        }
    }

    private fun recordCleanupIssue(stage: String, t: Throwable) {
        cleanupIssues += CleanupIssue(stage = stage, exceptionClass = t.javaClass.name)
    }

    private fun runBoundedCleanups(
        reclaimExecutor: ExecutorService,
        cleanupCapNanos: Long,
    ): Boolean {
        val tasks = buildCleanupTasks()
        if (tasks.isEmpty()) return false
        if (cleanupCapNanos - System.nanoTime() <= 0L) return true
        val cleanupDeadline = minOf(
            cleanupCapNanos,
            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(RECLAIM_DISCONNECT_TIMEOUT_MS),
        )
        val submitted = ArrayList<Future<*>>(tasks.size)
        var incomplete = false
        for (task in tasks) {
            val future = submitOrNull(reclaimExecutor, task)
            if (future != null) {
                submitted += future
                cleanupFutures += future
            } else {
                incomplete = true
            }
        }
        for (future in submitted) {
            val done = awaitFutureQuietlyUntil(future, cleanupDeadline)
            if (!done) {
                future.cancel(true)
                incomplete = true
            }
        }
        return incomplete
    }

    private fun buildCleanupTasks(): List<() -> Unit> {
        val tasks = ArrayList<() -> Unit>(clients.size + cleanups.size)
        for (client in clients) {
            tasks += {
                try {
                    client.disconnect()
                } catch (@Suppress("SwallowedException") t: Throwable) {
                    recordCleanupIssue(CLEANUP_STAGE_CLIENT_DISCONNECT, t)
                }
            }
        }
        for (cleanup in cleanups) {
            tasks += {
                try {
                    cleanup()
                } catch (@Suppress("SwallowedException") t: Throwable) {
                    recordCleanupIssue(CLEANUP_STAGE_ADAPTER_CLEANUP, t)
                }
            }
        }
        return tasks
    }

    private fun submitOrNull(executor: ExecutorService, task: () -> Unit): Future<*>? =
        try {
            executor.submit { task() }
        } catch (@Suppress("SwallowedException") _: RejectedExecutionException) {
            null
        }

    private fun shutdownTrackedExecutorsBounded(reclaimDeadlineNanos: Long): List<String> {
        executors.forEach { it.executor.shutdownNow() }
        val shutdownDeadline = minOf(
            reclaimDeadlineNanos,
            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(THREAD_JOIN_TIMEOUT_MS),
        )
        var interrupted = false
        val sliceDeadline = minOf(
            shutdownDeadline,
            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LATE_HANDLE_SWEEP_SLICE_MS),
        )
        val pendingAfterSlice = executors.filter { entry ->
            !awaitSingleExecutorUntil(entry.executor, sliceDeadline) { interrupted = true }
        }
        if (pendingAfterSlice.isNotEmpty()) {
            sweepAllHandlesAbortively()
        }
        val unterminated = pendingAfterSlice.filter { entry ->
            !awaitSingleExecutorUntil(entry.executor, shutdownDeadline) { interrupted = true }
        }.map { it.name }
        if (interrupted) Thread.currentThread().interrupt()
        return unterminated
    }

    private fun collectUnterminatedItems(
        cleanupIncomplete: Boolean,
        unterminatedExecutors: List<String>,
    ): List<String> {
        val items = mutableListOf<String>()
        if (clientFutures.any { !it.isDone }) items += "client-task"
        if (serverFutures.any { !it.isDone }) items += "server-task"
        if (cleanupIncomplete || cleanupFutures.any { !it.isDone }) items += "cleanup"
        items += unterminatedExecutors
        return items
    }
}

private fun awaitFutureQuietlyUntil(future: Future<*>, deadlineNanos: Long): Boolean {
    if (future.isDone) return true
    val leftNanos = deadlineNanos - System.nanoTime()
    if (leftNanos <= 0L) return future.isDone
    return try {
        future.get(leftNanos, TimeUnit.NANOSECONDS)
        true
    } catch (@Suppress("SwallowedException") _: TimeoutException) {
        false
    } catch (@Suppress("SwallowedException") _: CancellationException) {
        true
    } catch (@Suppress("SwallowedException") _: ExecutionException) {
        true
    } catch (@Suppress("SwallowedException") _: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }
}

internal data class FaultReclaimReport(
    val frozen: FrozenStage,
    val primaryFailure: Throwable,
    val reclaimOutcome: ReclaimOutcome?,
    val reclaimError: Throwable?,
    val extraFinallyMessage: String? = null,
)

internal fun buildFaultReclaimMessage(report: FaultReclaimReport): String {
    val primaryMsg = formatSanitizedThrowableSafely(report.frozen, report.primaryFailure)
    val suffixes = mutableListOf<String>()
    val reclaimErr = report.reclaimError
    if (reclaimErr != null) {
        suffixes += "stage=active-reclaim exception=${reclaimErr.javaClass.name}"
    }
    val outcome = report.reclaimOutcome
    if (outcome != null && outcome.unterminatedItems.isNotEmpty()) {
        val joined = outcome.unterminatedItems.joinToString("+")
        suffixes += "stage=active-reclaim detail=unterminated-$joined"
    }
    outcome?.cleanupIssues?.forEach { issue ->
        suffixes += "stage=${issue.stage} exception=${issue.exceptionClass}"
    }
    val extraMsg = report.extraFinallyMessage
    if (extraMsg != null) {
        suffixes += extraMsg
    }
    return if (suffixes.isEmpty()) primaryMsg else "$primaryMsg; ${suffixes.joinToString("; ")}"
}

internal data class BoundedTaskEnv(
    val executor: ExecutorService,
    val deadlineNanos: Long,
    val tracker: StageTracker,
    val registry: ActiveReclaimRegistry,
    val trackAsClient: Boolean = true,
)

internal fun <T> runBoundedTask(
    env: BoundedTaskEnv,
    stage: String,
    capMs: Long = SAMPLE_TIMEOUT_MS,
    block: () -> T,
): T {
    checkBudgetRemaining(env.deadlineNanos, env.tracker, stage)
    val future = try {
        env.executor.submit(Callable { block() })
    } catch (e: RejectedExecutionException) {
        failSanitized(env.tracker, e.javaClass.name, detail = "executor-rejected")
    }
    if (env.trackAsClient) {
        env.registry.registerClientFuture(future)
    } else {
        env.registry.registerServerFuture(future)
    }
    return awaitFutureBounded(future, stage, env.deadlineNanos, env.tracker, capMs)
}

internal fun <T> awaitFutureBounded(
    future: Future<T>,
    stage: String,
    deadlineNanos: Long,
    tracker: StageTracker,
    capMs: Long = SAMPLE_TIMEOUT_MS,
): T {
    tracker.stage = stage
    return try {
        val waitNanos = remainingBudgetNanos(deadlineNanos, capMs)
        future.get(waitNanos, TimeUnit.NANOSECONDS)
    } catch (t: Throwable) {
        future.cancel(true)
        if (t is InterruptedException) Thread.currentThread().interrupt()
        throw t
    }
}

internal fun createLoopbackServer(
    registry: ActiveReclaimRegistry,
    tracker: StageTracker,
): ServerSocket {
    tracker.stage = "server-bind"
    return try {
        ServerSocket(0, SERVER_BACKLOG, InetAddress.getLoopbackAddress()).also(registry::registerHandle)
    } catch (t: Throwable) {
        failSanitized(tracker, unwrapExecutionCause(t).exceptionClass, detail = "loopback-bind-failed")
    }
}

internal fun closeNormallyAndRecord(
    handle: Closeable?,
    stage: String,
    collector: FailureCollector,
) {
    if (handle == null) return
    try {
        handle.close()
    } catch (t: Throwable) {
        collector.recordCleanupFailure(stage, t, detail = "normal-close-failed")
    }
}

internal class SampleServerContext(
    val sampleDeadlineNanos: Long,
    private val writeLatch: CountDownLatch? = null,
) {
    fun awaitWriteLatch() {
        val latch = writeLatch ?: throw FixtureStepException("missing-client-write-latch")
        val waitNanos = remainingBudgetNanos(sampleDeadlineNanos, STEP_TIMEOUT_MS)
        if (!latch.await(waitNanos, TimeUnit.NANOSECONDS)) {
            throw FixtureStepException("v4a-write-latch-timeout")
        }
    }
}

internal data class LoopbackServerLaunch(
    val server: ServerSocket,
    val registry: ActiveReclaimRegistry,
    val serverExecutor: ExecutorService,
    val sampleDeadlineNanos: Long,
    val tracker: StageTracker,
    val writeLatch: CountDownLatch? = null,
)

internal data class StartedLoopbackServer(
    val port: Int,
    val serverFuture: Future<Unit>,
    val completed: AtomicBoolean,
)

internal fun startBoundServer(
    launch: LoopbackServerLaunch,
    serverHandler: (Socket, SampleServerContext) -> Unit,
): StartedLoopbackServer {
    launch.registry.registerHandle(launch.server)
    val serverReady = CountDownLatch(1)
    val completed = AtomicBoolean(false)
    val serverCtx = SampleServerContext(launch.sampleDeadlineNanos, launch.writeLatch)
    val serverFuture: Future<Unit> = submitServerCallable(launch) {
        runServerOnce(launch, serverReady, completed, serverCtx, serverHandler)
    }
    launch.registry.registerServerFuture(serverFuture)
    awaitLatchBounded(serverReady, launch.sampleDeadlineNanos, launch.tracker, "server-ready")
    return StartedLoopbackServer(launch.server.localPort, serverFuture, completed)
}

private fun submitServerCallable(
    launch: LoopbackServerLaunch,
    task: () -> Unit,
): Future<Unit> {
    checkBudgetRemaining(launch.sampleDeadlineNanos, launch.tracker, "server-submit")
    return try {
        launch.serverExecutor.submit(Callable { task() })
    } catch (e: RejectedExecutionException) {
        failSanitized(launch.tracker, e.javaClass.name, detail = "server-executor-rejected")
    }
}

private fun runServerOnce(
    launch: LoopbackServerLaunch,
    serverReady: CountDownLatch,
    completed: AtomicBoolean,
    serverCtx: SampleServerContext,
    serverHandler: (Socket, SampleServerContext) -> Unit,
) {
    try {
        launch.server.soTimeout = remainingSocketTimeoutMs(launch.sampleDeadlineNanos, STEP_TIMEOUT_MS)
    } finally {
        serverReady.countDown()
    }
    val accepted = launch.server.accept()
    launch.registry.registerHandle(accepted)
    val closeError = AtomicReference<Throwable?>(null)
    try {
        accepted.soTimeout = remainingSocketTimeoutMs(launch.sampleDeadlineNanos, STEP_TIMEOUT_MS)
        serverHandler(accepted, serverCtx)
    } finally {
        try {
            accepted.close()
        } catch (t: Throwable) {
            closeError.compareAndSet(null, t)
        }
    }
    closeError.get()?.let { throw it }
    completed.set(true)
}

internal fun awaitLatchBounded(
    latch: CountDownLatch,
    deadlineNanos: Long,
    tracker: StageTracker,
    stage: String,
    capMs: Long = STEP_TIMEOUT_MS,
) {
    tracker.stage = stage
    val waitNanos = try {
        remainingBudgetNanos(deadlineNanos, capMs)
    } catch (e: BudgetExhaustedException) {
        failSanitized(tracker, e.javaClass.name, detail = "$stage-budget-exhausted")
    }
    val ready = try {
        latch.await(waitNanos, TimeUnit.NANOSECONDS)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        failSanitized(tracker, e.javaClass.name, detail = "$stage-interrupted")
    }
    if (!ready) {
        failSanitized(tracker, TimeoutException::class.java.name, detail = "$stage-timeout")
    }
}

internal fun writeAscii(socket: Socket, text: String) {
    val out = socket.getOutputStream()
    out.write(text.toByteArray(StandardCharsets.US_ASCII))
    out.flush()
}

private fun failFixtureStep(detail: String): Nothing = throw FixtureStepException(detail)

internal fun readCompleteClientIdent(socket: Socket, sampleDeadlineNanos: Long) {
    val stepDeadline = stepDeadlineNanos(sampleDeadlineNanos)
    val input = socket.getInputStream()
    val buf = ByteArrayOutputStream()
    while (buf.size() < MAX_IDENT_LINE_BYTES) {
        socket.soTimeout = remainingSocketTimeoutMs(stepDeadline, STEP_TIMEOUT_MS)
        val b = input.read()
        if (b < 0) failFixtureStep("eof-before-complete-client-ident")
        buf.write(b)
        if (b == LF_BYTE) {
            val line = buf.toString(StandardCharsets.US_ASCII.name())
            if (!line.startsWith("SSH-2.0-")) {
                failFixtureStep("invalid-client-ident-prefix")
            }
            return
        }
    }
    failFixtureStep("client-ident-exceeded-max-bytes")
}

internal fun drainUntilEof(socket: Socket, sampleDeadlineNanos: Long) {
    val stepDeadline = stepDeadlineNanos(sampleDeadlineNanos)
    val input = socket.getInputStream()
    val scratch = ByteArray(DRAIN_BUFFER_BYTES)
    while (true) {
        socket.soTimeout = remainingSocketTimeoutMs(stepDeadline, STEP_TIMEOUT_MS)
        if (input.read(scratch) < 0) return
    }
}

internal fun assertKexInitReceived(socket: Socket, sampleDeadlineNanos: Long) {
    val stepDeadline = stepDeadlineNanos(sampleDeadlineNanos)
    val input = socket.getInputStream()
    val header = readExactBounded(socket, input, SSH_PACKET_LENGTH_BYTES, stepDeadline)
    val packetLength = ((header[0].toInt() and BYTE_MASK) shl 24) or
        ((header[1].toInt() and BYTE_MASK) shl 16) or
        ((header[2].toInt() and BYTE_MASK) shl 8) or
        (header[3].toInt() and BYTE_MASK)
    if (packetLength !in 2..MAX_KEXINIT_PACKET_BYTES) {
        throw FixtureStepException("invalid-ssh-packet-length")
    }
    val payload = readExactBounded(socket, input, packetLength, stepDeadline)
    val msgType = payload[1].toInt() and BYTE_MASK
    if (msgType != SSH_MSG_KEXINIT) {
        throw FixtureStepException("expected-ssh-msg-kexinit")
    }
}

private fun readExactBounded(
    socket: Socket,
    input: InputStream,
    length: Int,
    stepDeadline: Long,
): ByteArray {
    val buf = ByteArray(length)
    var offset = 0
    while (offset < length) {
        socket.soTimeout = remainingSocketTimeoutMs(stepDeadline, STEP_TIMEOUT_MS)
        val n = input.read(buf, offset, length - offset)
        if (n < 0) throw FixtureStepException("unexpected-eof-reading-packet")
        offset += n
    }
    return buf
}

/**
 * Test-only socket factory for V4a: preserves production [EofTrackingSocket] input observation,
 * registers created client sockets immediately for active timeout cleanup, and passes output writes
 * through as whole byte arrays while signaling [onClientIdentWritten] once the client ident LF is sent.
 */
internal class WriteSignalingEofSocketFactory(
    private val onClientIdentWritten: CountDownLatch,
    private val registry: ActiveReclaimRegistry,
) : SocketFactory() {
    override fun createSocket(): Socket =
        WriteSignalingEofSocket(onClientIdentWritten).also(registry::registerHandle)

    override fun createSocket(host: String, port: Int): Socket =
        WriteSignalingEofSocket(onClientIdentWritten).also {
            registry.registerHandle(it)
            it.connect(InetSocketAddress(host, port))
        }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        WriteSignalingEofSocket(onClientIdentWritten).also {
            registry.registerHandle(it)
            it.bind(InetSocketAddress(localHost, localPort))
            it.connect(InetSocketAddress(host, port))
        }

    override fun createSocket(host: InetAddress, port: Int): Socket =
        WriteSignalingEofSocket(onClientIdentWritten).also {
            registry.registerHandle(it)
            it.connect(InetSocketAddress(host, port))
        }

    override fun createSocket(
        address: InetAddress,
        port: Int,
        localAddress: InetAddress,
        localPort: Int,
    ): Socket = WriteSignalingEofSocket(onClientIdentWritten).also {
        registry.registerHandle(it)
        it.bind(InetSocketAddress(localAddress, localPort))
        it.connect(InetSocketAddress(address, port))
    }
}

private class WriteSignalingEofSocket(
    private val onClientIdentWritten: CountDownLatch,
) : EofTrackingSocket() {
    @Volatile
    private var cachedOut: OutputStream? = null
    private val outLock = Any()

    override fun getOutputStream(): OutputStream = cachedOut ?: synchronized(outLock) {
        cachedOut ?: WholeBufferNotifyingOutputStream(super.getOutputStream(), onClientIdentWritten)
            .also { cachedOut = it }
    }

    private class WholeBufferNotifyingOutputStream(
        delegate: OutputStream,
        private val latch: CountDownLatch,
    ) : FilterOutputStream(delegate) {
        override fun write(b: Int) {
            out.write(b)
            if (b == LF_BYTE) latch.countDown()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            if (len > 0) {
                for (i in off until off + len) {
                    if (b[i].toInt() == LF_BYTE) {
                        latch.countDown()
                        break
                    }
                }
            }
        }
    }
}
