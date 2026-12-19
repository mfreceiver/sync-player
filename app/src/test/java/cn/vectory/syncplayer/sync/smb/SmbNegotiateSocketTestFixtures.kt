package cn.vectory.syncplayer.sync.smb

import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncSource
import io.mockk.mockk
import jcifs.CIFSContext
import jcifs.Configuration
import jcifs.SmbTransport
import jcifs.config.DelegatingConfiguration
import jcifs.config.PropertyConfiguration
import jcifs.smb.SmbTransportInternal
import java.net.Socket
import java.util.Properties
import java.util.concurrent.atomic.AtomicInteger

internal open class FakeTransport(
    private val ownerContext: CIFSContext,
    var disconnected: Boolean = true,
    private val delegate: SmbTransportInternal = mockk(relaxed = true),
) : SmbTransportInternal by delegate {
    override fun getContext(): CIFSContext = ownerContext
    override fun isDisconnected(): Boolean = disconnected
}

internal open class ParentSocketTransport(
    ownerContext: CIFSContext,
    @Suppress("unused")
    private val socket: Socket? = null,
) : FakeTransport(ownerContext)

internal class MissingSocketTransport(ownerContext: CIFSContext) : ParentSocketTransport(ownerContext)

internal class WrongTypeSocketTransport(ownerContext: CIFSContext) : FakeTransport(ownerContext) {
    @Suppress("unused")
    private val socket: String = "wrong-type"
}

internal class PrivateSocketTransport(
    ownerContext: CIFSContext,
    private var socket: Socket?,
    disconnected: Boolean = true,
) : FakeTransport(ownerContext, disconnected) {
    fun publishSocket(value: Socket?) {
        socket = value
    }
}

internal class TrackableSocket(
    initiallyClosed: Boolean = false,
    private val onClose: (() -> Unit)? = null,
) : Socket() {
    @Volatile
    private var closedFlag = initiallyClosed
    val closeCalls = AtomicInteger(0)

    override fun isClosed(): Boolean = closedFlag

    override fun close() {
        closeCalls.incrementAndGet()
        onClose?.invoke()
        closedFlag = true
    }
}

internal class CountingPool(
    private val failuresRef: SmbNegotiateFailures,
    private val onClose: () -> Boolean = { false },
) : SmbNegotiateTrackingPool(failuresRef) {
    val closeCalls = AtomicInteger(0)
    val contextRemovalCalls = AtomicInteger(0)

    override fun close(): Boolean {
        closeCalls.incrementAndGet()
        return super.close() or onClose()
    }

    override fun removeTransport(trans: SmbTransport) {
        failuresRef.record(trans)
    }

    override fun removeFromContext(trans: SmbTransport) {
        contextRemovalCalls.incrementAndGet()
    }
}

internal class InstrumentedConnectContext(
    props: Properties,
    gate: Any,
    failures: SmbNegotiateFailures,
    pool: SmbNegotiateTrackingPool,
    support: SmbNegotiateSocketSupport,
    private val onBaseClose: (() -> Boolean)? = null,
) : SmbConnectContext(
    configuration = SmbGatedConfiguration(PropertyConfiguration(props), gate),
    gate = gate,
    failures = failures,
    actualPool = pool,
    socketSupport = support,
) {
    val closeCalls = AtomicInteger(0)

    override fun close(): Boolean {
        closeCalls.incrementAndGet()
        return super.close()
    }

    override fun closeBaseContext(): Boolean = onBaseClose?.invoke() ?: super.closeBaseContext()
}

internal data class TestContextBundle(
    val base: SmbConnectContext,
    val pool: CountingPool,
    val gate: Any,
    val config: SmbGatedConfiguration,
)

internal fun testSmbSource(port: Int = 445, username: String = "u") = SyncSource(
    name = "test-smb",
    protocol = SyncProtocol.SMB,
    host = "127.0.0.1",
    port = port,
    username = username,
    password = "p",
)

internal fun testSmbProps(): Properties = Properties().apply {
    setProperty("jcifs.smb.client.minVersion", "SMB202")
    setProperty("jcifs.smb.client.maxVersion", "SMB311")
    setProperty("jcifs.smb.client.responseTimeout", "5000")
    setProperty("jcifs.smb.client.soTimeout", "5000")
}

internal fun fixtureSocketResolver(readCounter: AtomicInteger? = null): (Class<*>) -> SmbSocketField = { cls ->
    when (val resolved = SmbSocketField.resolve(cls, expectedClassName = cls.name)) {
        is SmbSocketField.Readable -> SmbSocketField.Readable { target ->
            readCounter?.incrementAndGet()
            resolved.read(target)
        }
        is SmbSocketField.Unavailable -> resolved
    }
}

internal fun createTestBundle(
    props: Properties = testSmbProps(),
    support: SmbNegotiateSocketSupport = SmbNegotiateSocketSupport(resolveField = fixtureSocketResolver()),
    onConfigConnTimeout: ((gate: Any) -> Unit)? = null,
    onPoolClose: () -> Boolean = { false },
): TestContextBundle {
    val gate = Any()
    val failures = SmbNegotiateFailures()
    val baseConfig: Configuration = if (onConfigConnTimeout == null) {
        PropertyConfiguration(props)
    } else {
        object : DelegatingConfiguration(PropertyConfiguration(props)) {
            override fun getConnTimeout(): Int {
                onConfigConnTimeout(gate)
                return super.getConnTimeout()
            }
        }
    }
    val config = SmbGatedConfiguration(baseConfig, gate)
    val pool = CountingPool(failures, onClose = onPoolClose)
    val base = SmbConnectContext(config, gate, failures, pool, support)
    return TestContextBundle(base = base, pool = pool, gate = gate, config = config)
}
