package cn.vectory.syncplayer.sync.smb

import cn.vectory.syncplayer.debug.DebugLogger
import jcifs.SmbTransport
import jcifs.SmbTransportPool
import jcifs.smb.SmbTransportInternal
import java.net.Socket
import java.util.EnumMap
import java.util.IdentityHashMap
import java.util.concurrent.TimeUnit

private const val TAG = "SmbNegotiateSocket"
private const val SECOND_ROUND_OFFSET_NS = 20_000_000L
private const val THIRD_ROUND_OFFSET_NS = 100_000_000L
private val RESCAN_OFFSETS_NS = longArrayOf(0L, SECOND_ROUND_OFFSET_NS, THIRD_ROUND_OFFSET_NS)

internal data class SmbSocketCleanupStats(
    val closedCount: Int,
    val readCount: Int,
    val waitCount: Int,
    val skips: Map<SmbSocketSkip, Int>,
)

private sealed interface ProbeOutcome {
    data class SocketReady(val socket: Socket) : ProbeOutcome
    data object NullSocket : ProbeOutcome
    data class Skipped(val reason: SmbSocketSkip) : ProbeOutcome
}

private class CleanupAccumulator {
    val resolvedFields = HashMap<Class<*>, SmbSocketField>()
    val skips = EnumMap<SmbSocketSkip, Int>(SmbSocketSkip::class.java)
    var closedCount: Int = 0
    var readCount: Int = 0
    var waitCount: Int = 0

    fun recordSkip(reason: SmbSocketSkip) {
        skips[reason] = (skips[reason] ?: 0) + 1
    }
}

/**
 * Fallback closer for jcifs-ng `SmbTransportImpl` sockets left open after negotiation failure or
 * cancellation. Only inspects transports removed by the same context's negotiate-failure path,
 * verifies pool ownership and disconnected state under the context's publication gate, reads the
 * private `socket` field without mutating it, and closes open sockets outside the gate.
 */
internal class SmbNegotiateSocketSupport(
    private val resolveField: (Class<*>) -> SmbSocketField = { SmbSocketField.resolve(it) },
    private val closeSocket: (Socket) -> Unit = { it.close() },
    private val nanoTime: () -> Long = System::nanoTime,
    private val pauseNanos: (Long) -> Unit = { TimeUnit.NANOSECONDS.sleep(it) },
    private val warn: (String) -> Unit = { DebugLogger.w(TAG, it) },
) {
    fun release(
        candidates: List<SmbTransport>,
        owner: SmbTransportPool,
        gate: Any,
    ): SmbSocketCleanupStats {
        val seen = IdentityHashMap<SmbTransport, Unit>()
        var pending = candidates.filter { seen.put(it, Unit) == null }
        if (pending.isEmpty()) return SmbSocketCleanupStats(0, 0, 0, emptyMap())

        val acc = CleanupAccumulator()
        val batchStartNs = nanoTime()
        var waitedNs = 0L
        var round = 0
        var interrupted = false

        while (!interrupted && round < RESCAN_OFFSETS_NS.size && pending.isNotEmpty()) {
            val sleptNs = if (round == 0) 0L else waitForRound(round, batchStartNs, waitedNs)
            if (sleptNs < 0L) {
                interrupted = true
            } else {
                if (sleptNs > 0L) {
                    waitedNs += sleptNs
                    acc.waitCount++
                }
                pending = runRound(pending, owner, gate, acc)
                round++
            }
        }

        if (pending.isNotEmpty()) {
            acc.skips[SmbSocketSkip.UNAVAILABLE] = (acc.skips[SmbSocketSkip.UNAVAILABLE] ?: 0) + pending.size
        }
        emitWarnings(acc.skips)
        return SmbSocketCleanupStats(
            closedCount = acc.closedCount,
            readCount = acc.readCount,
            waitCount = acc.waitCount,
            skips = acc.skips.toMap(),
        )
    }

    private fun runRound(
        candidates: List<SmbTransport>,
        owner: SmbTransportPool,
        gate: Any,
        acc: CleanupAccumulator,
    ): List<SmbTransport> {
        val nextPending = ArrayList<SmbTransport>()
        for (candidate in candidates) {
            when (val outcome = probeCandidate(candidate, owner, gate, acc)) {
                is ProbeOutcome.SocketReady -> closeIfOpen(outcome.socket, acc)
                ProbeOutcome.NullSocket -> nextPending.add(candidate)
                is ProbeOutcome.Skipped -> acc.recordSkip(outcome.reason)
            }
        }
        return nextPending
    }

    private fun probeCandidate(
        candidate: SmbTransport,
        owner: SmbTransportPool,
        gate: Any,
        acc: CleanupAccumulator,
    ): ProbeOutcome = synchronized(gate) {
        val sameOwner = runOrdinary { candidate.context.transportPool === owner }.getOrDefault(false)
        val internal = if (sameOwner) {
            (candidate as? SmbTransportInternal)
                ?: runOrdinary { candidate.unwrap(SmbTransportInternal::class.java) }.getOrNull()
        } else {
            null
        }
        val disconnected = if (internal != null) {
            runOrdinary { internal.isDisconnected() }.getOrDefault(false)
        } else {
            false
        }
        when {
            !sameOwner -> ProbeOutcome.Skipped(SmbSocketSkip.OWNER_MISMATCH)
            internal == null -> ProbeOutcome.Skipped(SmbSocketSkip.UNSUPPORTED_TYPE)
            !disconnected -> ProbeOutcome.Skipped(SmbSocketSkip.STILL_ACTIVE)
            else -> readSocketField(internal, acc)
        }
    }

    private fun readSocketField(
        internal: SmbTransportInternal,
        acc: CleanupAccumulator,
    ): ProbeOutcome {
        val field = acc.resolvedFields.getOrPut(internal.javaClass) { resolveField(internal.javaClass) }
        if (field is SmbSocketField.Unavailable) return ProbeOutcome.Skipped(field.reason)
        acc.readCount++
        val readResult = runOrdinary { (field as SmbSocketField.Readable).read(internal) }
        return if (readResult.isFailure) {
            ProbeOutcome.Skipped(SmbSocketSkip.READ_FAILED)
        } else {
            val socket = readResult.getOrNull()
            if (socket == null) ProbeOutcome.NullSocket else ProbeOutcome.SocketReady(socket)
        }
    }

    private fun closeIfOpen(socket: Socket, acc: CleanupAccumulator) {
        val isClosedResult = runOrdinary { socket.isClosed }
        when {
            isClosedResult.isFailure -> acc.recordSkip(SmbSocketSkip.CLOSE_FAILED)
            isClosedResult.getOrThrow() -> Unit
            runOrdinary { closeSocket(socket) }.isSuccess -> acc.closedCount++
            else -> acc.recordSkip(SmbSocketSkip.CLOSE_FAILED)
        }
    }

    private fun waitForRound(roundIndex: Int, batchStartNs: Long, waitedNs: Long): Long {
        if (Thread.currentThread().isInterrupted) return -1L
        val targetNs = RESCAN_OFFSETS_NS[roundIndex]
        val elapsedNs = (nanoTime() - batchStartNs).coerceAtLeast(0L)
        val remainingNs = (targetNs - elapsedNs).coerceAtLeast(0L)
        val budgetLeftNs = (THIRD_ROUND_OFFSET_NS - waitedNs).coerceAtLeast(0L)
        val sleepNs = remainingNs.coerceAtMost(budgetLeftNs)
        return if (sleepNs <= 0L) 0L else sleepBudget(sleepNs)
    }

    private fun sleepBudget(sleepNs: Long): Long {
        val failure = runCatching { pauseNanos(sleepNs) }.exceptionOrNull()
        return when {
            failure == null -> sleepNs
            failure is InterruptedException -> {
                Thread.currentThread().interrupt()
                -1L
            }
            else -> throw failure
        }
    }

    private fun emitWarnings(skips: Map<SmbSocketSkip, Int>) {
        for ((reason, count) in skips) {
            val message = if (reason == SmbSocketSkip.UNAVAILABLE) {
                "SMB negotiate socket unavailable: count=$count"
            } else {
                "SMB negotiate socket cleanup skipped: reason=${reason.name}, count=$count"
            }
            val backendFailure = runCatching { warn(message) }.exceptionOrNull()
            if (backendFailure != null && !isOrdinaryException(backendFailure)) {
                throw backendFailure
            }
        }
    }
}
