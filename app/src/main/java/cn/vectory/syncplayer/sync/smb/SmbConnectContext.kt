package cn.vectory.syncplayer.sync.smb

import jcifs.CIFSException
import jcifs.Configuration
import jcifs.SmbTransport
import jcifs.SmbTransportPool
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import kotlinx.coroutines.CancellationException
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Per-connect `BaseContext` subclass owning a dedicated [SmbNegotiateTrackingPool], stable facade,
 * publication gate, and failure set.
 *
 * `close()` runs at most once per context instance: unhook/base close first, then unconditionally
 * close [actualPool] on normal base return, then seal [failures] and run fallback socket cleanup
 * regardless of whether library close returned or threw.
 */
internal open class SmbConnectContext internal constructor(
    configuration: Configuration,
    private val gate: Any,
    internal val failures: SmbNegotiateFailures,
    internal val actualPool: SmbNegotiateTrackingPool,
    private val socketSupport: SmbNegotiateSocketSupport,
) : BaseContext(configuration) {
    private val poolFacade: SmbTransportPool = SmbContextTransportPoolFacade(actualPool)
    private val closedOnce = AtomicBoolean(false)

    override fun getTransportPool(): SmbTransportPool = poolFacade

    @Throws(CIFSException::class)
    override fun close(): Boolean {
        if (!closedOnce.compareAndSet(false, true)) return false
        val closeResult = runCatching { closeLibraryContexts() }
        val candidates = failures.seal()
        val scanResult = runCatching {
            socketSupport.release(candidates = candidates, owner = poolFacade, gate = gate)
        }
        val closeFailure = closeResult.exceptionOrNull()
        val scanFailure = scanResult.exceptionOrNull()
        val failure = when {
            closeFailure != null && scanFailure != null ->
                mergeCleanupFailure(first = closeFailure, next = scanFailure)
            closeFailure != null -> closeFailure
            scanFailure != null -> scanFailure
            else -> null
        }
        if (failure != null) throw failure
        return closeResult.getOrThrow()
    }

    @Throws(CIFSException::class)
    private fun closeLibraryContexts(): Boolean {
        val base = closeBaseContext()
        val used = actualPool.close()
        return base or used
    }

    @Throws(CIFSException::class)
    protected open fun closeBaseContext(): Boolean = super.close()

    companion object {
        fun create(
            properties: Properties,
            socketSupport: SmbNegotiateSocketSupport = SmbNegotiateSocketSupport(),
            onNegotiateRemoval: ((SmbTransport) -> Unit)? = null,
        ): SmbConnectContext {
            val gate = Any()
            val failures = SmbNegotiateFailures()
            val configuration = SmbGatedConfiguration(PropertyConfiguration(properties), gate)
            val actualPool = SmbNegotiateTrackingPool(failures, onNegotiateRemoval)
            return SmbConnectContext(
                configuration = configuration,
                gate = gate,
                failures = failures,
                actualPool = actualPool,
                socketSupport = socketSupport,
            )
        }
    }
}

/**
 * Local synchronous counterpart of `CleanupBoundary.winner(handling = true)` used when both
 * library `close()` and fallback socket scanning fail inside `SmbConnectContext.close()`.
 */
internal fun mergeCleanupFailure(first: Throwable, next: Throwable): Throwable {
    if (first === next) return first
    val promote = when {
        first is Error -> false
        next is Error -> true
        next is CancellationException && isOrdinaryException(first) -> true
        else -> false
    }
    return if (promote) {
        next.addSuppressed(first)
        next
    } else {
        first.addSuppressed(next)
        first
    }
}
