package cn.vectory.syncplayer.sync.smb

import jcifs.Configuration
import jcifs.SmbTransport
import jcifs.SmbTransportPool
import jcifs.config.DelegatingConfiguration
import jcifs.smb.SmbTransportPoolImpl
import java.util.IdentityHashMap

/**
 * Per-context identity set of transports rejected during `SmbTransportPoolImpl.getSmbTransport`.
 * Once sealed on context close, no further transport references are retained.
 */
internal class SmbNegotiateFailures {
    private val lock = Any()
    private val seen = IdentityHashMap<SmbTransport, Unit>()
    private val ordered = ArrayList<SmbTransport>()
    private var sealed = false

    fun record(transport: SmbTransport): Boolean = synchronized(lock) {
        if (sealed || seen.containsKey(transport)) return false
        seen[transport] = Unit
        ordered.add(transport)
        true
    }

    fun seal(): List<SmbTransport> = synchronized(lock) {
        sealed = true
        if (ordered.isEmpty()) return emptyList()
        val snapshot = ArrayList(ordered)
        seen.clear()
        ordered.clear()
        snapshot
    }

    fun snapshot(): List<SmbTransport> = synchronized(lock) { ArrayList(ordered) }
}

/**
 * Pool subclass that intercepts jcifs-ng's internal `this.removeTransport(t)` virtual call in
 * `getSmbTransport` (negotiation failure path) while keeping normal context-driven removals on
 * [removeFromContext] via [SmbContextTransportPoolFacade].
 */
internal open class SmbNegotiateTrackingPool(
    private val failures: SmbNegotiateFailures,
    private val onNegotiateRemoval: ((SmbTransport) -> Unit)? = null,
) : SmbTransportPoolImpl() {
    override fun removeTransport(trans: SmbTransport) {
        super.removeTransport(trans)
        failures.record(trans)
        onNegotiateRemoval?.invoke(trans)
    }

    open fun removeFromContext(trans: SmbTransport) {
        super.removeTransport(trans)
    }
}

/**
 * Stable pool facade exposed from `SmbConnectContext.getTransportPool()`. Routes normal runtime
 * `doDisconnect` removals away from negotiate-failure recording while delegating everything else
 * to [actual].
 */
internal class SmbContextTransportPoolFacade(
    private val actual: SmbNegotiateTrackingPool,
) : SmbTransportPool by actual {
    override fun removeTransport(trans: SmbTransport) {
        actual.removeFromContext(trans)
    }
}

/**
 * Per-context `Configuration` wrapper establishing a happens-before publication edge between
 * `SmbTransportImpl.negotiate`/`negotiatePeek` (which write `socket` before reading
 * `connTimeout`) and the fallback scanner reading `socket` under the same [gate].
 */
internal open class SmbGatedConfiguration(
    delegate: Configuration,
    private val gate: Any,
) : DelegatingConfiguration(delegate) {
    override fun getConnTimeout(): Int = synchronized(gate) {
        super.getConnTimeout()
    }
}
