package cn.vectory.syncplayer.sync.smb

import android.content.Context
import android.util.Log
import cn.vectory.syncplayer.debug.DebugLogger
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkStatic
import jcifs.CIFSContext
import jcifs.SmbTransportPool
import jcifs.config.DelegatingConfiguration
import jcifs.config.PropertyConfiguration
import jcifs.smb.SmbTransportInternal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class SmbNegotiateSocketCleanupTest {

    private val appContext = mockk<Context>(relaxed = true)
    private val outerLogWarnings = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        stubOnlineNetwork(appContext)
        outerLogWarnings.clear()
        DebugLogger.clear()
        mockkStatic(Log::class)
        every { Log.w(any<String>(), any<String>()) } answers {
            outerLogWarnings.add("${firstArg<String>()}:${secondArg<String>()}")
            0
        }
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
        DebugLogger.clear()
        Thread.interrupted()
    }

    @Test
    fun successClosesActualPoolOnceWithoutFallback() = runBlocking {
        val nativeSocket = TrackableSocket()
        val warnings = mutableListOf<String>()
        val fallbackCloses = AtomicInteger(0)
        val readCount = AtomicInteger(0)
        val waitCount = AtomicInteger(0)
        lateinit var bundle: TestContextBundle
        lateinit var credCtx: CIFSContext
        lateinit var liveTransport: PrivateSocketTransport

        val support = SmbNegotiateSocketSupport(
            resolveField = fixtureSocketResolver(readCount),
            closeSocket = { fallbackCloses.incrementAndGet(); it.close() },
            pauseNanos = { waitCount.incrementAndGet() },
            warn = { warnings.add(it) },
        )
        val client = SmbFileClient(
            context = appContext,
            smbFileFactory = SmbFileFactory { _, _ -> mockk(relaxed = true) { every { connect() } just runs } },
            smbContextFactory = SmbContextFactory { props, auth ->
                bundle = createTestBundle(props = props, support = support) {
                    nativeSocket.close()
                    liveTransport.publishSocket(null)
                    credCtx.transportPool.removeTransport(liveTransport)
                    false
                }
                credCtx = bundle.base.withCredentials(auth)
                liveTransport = PrivateSocketTransport(credCtx, nativeSocket, disconnected = false)
                credCtx
            },
            ioDispatcher = UnconfinedTestDispatcher(),
        )

        client.connect(testSmbSource(), "/")
        assertEquals(0, bundle.pool.closeCalls.get())
        assertEquals(0, nativeSocket.closeCalls.get())

        client.disconnect()
        client.disconnect()
        credCtx.close()

        assertEquals(1, bundle.pool.closeCalls.get())
        assertEquals(1, bundle.pool.contextRemovalCalls.get())
        assertEquals(1, nativeSocket.closeCalls.get())
        assertEquals(0, bundle.base.failures.snapshot().size)
        assertEquals(0, fallbackCloses.get() + readCount.get() + waitCount.get())
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun alreadyClosedSocketIsSkippedWithoutCloseOrWarn() {
        val warnings = mutableListOf<String>()
        val closeCalls = AtomicInteger(0)
        val waitCalls = AtomicInteger(0)
        val support = SmbNegotiateSocketSupport(
            resolveField = fixtureSocketResolver(),
            closeSocket = { closeCalls.incrementAndGet() },
            pauseNanos = { waitCalls.incrementAndGet() },
            warn = { warnings.add(it) },
        )
        val bundle = createTestBundle(support = support)
        val transport = PrivateSocketTransport(bundle.base, TrackableSocket(initiallyClosed = true))

        val stats = support.release(listOf(transport), bundle.base.transportPool, bundle.gate)

        assertEquals(0, stats.closedCount)
        assertEquals(1, stats.readCount)
        assertEquals(0, stats.waitCount + closeCalls.get() + waitCalls.get())
        assertTrue(stats.skips.isEmpty() && warnings.isEmpty())
    }

    @Test
    fun missingSocketFieldWarnsOnly() = runBlocking {
        assertDegradedReflectionWarnsOnly(
            expectedReason = SmbSocketSkip.FIELD_MISSING,
            transportFactory = { ctx -> MissingSocketTransport(ctx) },
            resolve = fixtureSocketResolver(),
        )
    }

    @Test
    fun wrongSocketTypeWarnsOnly() = runBlocking {
        assertDegradedReflectionWarnsOnly(
            expectedReason = SmbSocketSkip.FIELD_MISMATCH,
            transportFactory = { ctx -> WrongTypeSocketTransport(ctx) },
            resolve = fixtureSocketResolver(),
        )
    }

    @Test
    fun inaccessibleSocketWarnsOnly() = runBlocking {
        assertDegradedReflectionWarnsOnly(
            expectedReason = SmbSocketSkip.ACCESS_DENIED,
            transportFactory = { ctx -> PrivateSocketTransport(ctx, TrackableSocket()) },
            resolve = { cls ->
                SmbSocketField.resolve(
                    type = cls,
                    expectedClassName = cls.name,
                    openAccess = { throw SecurityException("denied") },
                )
            },
        )
    }

    private suspend fun assertDegradedReflectionWarnsOnly(
        expectedReason: SmbSocketSkip,
        transportFactory: (CIFSContext) -> SmbTransportInternal,
        resolve: (Class<*>) -> SmbSocketField,
    ) {
        val handshakeFailure = SyncException(SyncErrorCode.CONNECTION_REFUSED, SyncOperation.CONNECT)
        val warnings = mutableListOf<String>()
        val fallbackCloses = AtomicInteger(0)
        val waitCalls = AtomicInteger(0)
        val support = SmbNegotiateSocketSupport(
            resolveField = resolve,
            closeSocket = { fallbackCloses.incrementAndGet(); it.close() },
            pauseNanos = { waitCalls.incrementAndGet() },
            warn = { warnings.add(it) },
        )
        val client = SmbFileClient(
            context = appContext,
            smbFileFactory = SmbFileFactory { _, _ ->
                mockk(relaxed = true) { every { connect() } throws handshakeFailure }
            },
            smbContextFactory = SmbContextFactory { props, auth ->
                val bundle = createTestBundle(props = props, support = support)
                val cred = bundle.base.withCredentials(auth)
                bundle.base.failures.record(transportFactory(cred))
                cred
            },
            ioDispatcher = UnconfinedTestDispatcher(),
        )

        val caught = runCatching { client.connect(testSmbSource(), "/") }.exceptionOrNull()

        assertSame(handshakeFailure, caught)
        assertEquals(1, warnings.size)
        assertTrue(warnings[0].contains(expectedReason.name) && warnings[0].contains("count=1"))
        assertEquals(0, fallbackCloses.get() + waitCalls.get())
        assertTrue("outer partial cleanup WARN must not fire", outerLogWarnings.isEmpty())
    }

    @Test
    fun cancelRescansLateSocketUnderPublicationGate() = runBlocking {
        val telemetry = LatePublishTelemetry()
        val lateSocket = TrackableSocket()
        val readyToPublish = CountDownLatch(1)
        val published = CountDownLatch(1)
        lateinit var bundle: TestContextBundle
        lateinit var transport: PrivateSocketTransport

        val writer = Thread {
            assertTrue(readyToPublish.await(5, TimeUnit.SECONDS))
            transport.publishSocket(lateSocket)
            assertEquals(35_000, bundle.config.connTimeout)
            published.countDown()
        }.apply { start() }

        val handshakeCe = CancellationException("cancelled-during-negotiate")
        val support = buildLatePublishSupport(telemetry, { bundle.gate }, readyToPublish, published)
        val client = SmbFileClient(
            context = appContext,
            smbFileFactory = SmbFileFactory { _, _ ->
                mockk(relaxed = true) { every { connect() } throws handshakeCe }
            },
            smbContextFactory = SmbContextFactory { props, auth ->
                bundle = createTestBundle(
                    props = props,
                    support = support,
                    onConfigConnTimeout = { gate -> telemetry.writerHeldGate.add(Thread.holdsLock(gate)) },
                )
                val cred = bundle.base.withCredentials(auth)
                transport = PrivateSocketTransport(cred, socket = null, disconnected = true)
                bundle.base.failures.record(transport)
                cred
            },
            ioDispatcher = UnconfinedTestDispatcher(),
        )

        val caught = runCatching { client.connect(testSmbSource(), "/") }.exceptionOrNull()
        writer.join(5_000L)

        assertSame(handshakeCe, caught)
        assertEquals(listOf(true), telemetry.writerHeldGate)
        assertEquals(listOf(true, true, true), telemetry.readerHeldGate)
        assertEquals(listOf(false, false), telemetry.pauseHeldGate)
        assertEquals(listOf(false), telemetry.closeHeldGate)
        assertEquals(3, telemetry.observedSockets.size)
        assertNull(telemetry.observedSockets[0])
        assertNull(telemetry.observedSockets[1])
        assertSame(lateSocket, telemetry.observedSockets[2])
        assertEquals(listOf(null, null, false), telemetry.observedClosedFlags)
        assertEquals(listOf(20_000_000L, 80_000_000L), telemetry.waits)
        assertEquals(1, lateSocket.closeCalls.get())
        assertTrue(lateSocket.isClosed && telemetry.warnings.isEmpty())
        assertTrue(bundle.base.failures.snapshot().isEmpty())
        assertSessionUnpublished(client)
    }

    private fun buildLatePublishSupport(
        telemetry: LatePublishTelemetry,
        gateProvider: () -> Any,
        readyToPublish: CountDownLatch,
        published: CountDownLatch,
    ): SmbNegotiateSocketSupport {
        var nowNs = 0L
        return SmbNegotiateSocketSupport(
            resolveField = { cls ->
                when (val resolved = SmbSocketField.resolve(cls, expectedClassName = cls.name)) {
                    is SmbSocketField.Readable -> SmbSocketField.Readable { target ->
                        telemetry.readerHeldGate.add(Thread.holdsLock(gateProvider()))
                        val sock = resolved.read(target)
                        telemetry.observedSockets.add(sock)
                        telemetry.observedClosedFlags.add(sock?.isClosed)
                        sock
                    }
                    is SmbSocketField.Unavailable -> resolved
                }
            },
            closeSocket = { sock ->
                telemetry.closeHeldGate.add(Thread.holdsLock(gateProvider()))
                sock.close()
            },
            nanoTime = { nowNs },
            pauseNanos = { ns ->
                telemetry.pauseHeldGate.add(Thread.holdsLock(gateProvider()))
                telemetry.waits.add(ns)
                nowNs += ns
                if (telemetry.waits.size == 2) {
                    readyToPublish.countDown()
                    assertTrue(published.await(5, TimeUnit.SECONDS))
                }
            },
            warn = { telemetry.warnings.add(it) },
        )
    }

    @Test
    fun realStalledNegotiateExercisesPublicationGateGetter() {
        LoopbackTcpServer.silentAfterNegotiate().use { server ->
            val baseline = ProcNetSocketProbe.requireClientSocketsToLoopbackPort(server.port).sockets.size
            val telemetry = RealStallTelemetry()
            val client = buildGatedLoopbackClient(telemetry)
            val parentJob = Job()
            val scope = CoroutineScope(parentJob + Dispatchers.Default)
            val terminal = CompletableDeferred<Throwable?>()
            try {
                scope.launch {
                    val outcome = runCatching { client.connect(testSmbSource(server.port), "/") }.exceptionOrNull()
                    terminal.complete(outcome)
                }
                server.requireNegotiateRead()
                assertTrue(
                    "negotiatePeek should enter getConnTimeout before cancel",
                    telemetry.secondConnTimeoutReached.await(5, TimeUnit.SECONDS),
                )
                assertTrue("expected >= 2 getConnTimeout calls before cancel", telemetry.connTimeoutCalls.get() >= 2)

                // Server stays silent while cancellation and socket sampling complete.
                parentJob.cancel()
                val failure = runBlocking { withTimeout(20_000L) { terminal.await() } }
                assertTrue(failure is CancellationException)
                assertEquals(35_000, telemetry.observedTimeout.get())
                assertTrue("all getConnTimeout delegate calls must hold gate", telemetry.delegateHeldGate.all { it })
                assertEquals(listOf(false), telemetry.closeHeldGate)
                assertEquals(1, telemetry.fallbackCloses.get())
                val remaining = ProcNetSocketProbe.requireSocketsAtMost(
                    remotePort = server.port,
                    maxCount = baseline,
                    timeoutMs = 500L,
                )
                assertTrue(
                    "expected <= $baseline sockets, got ${remaining.sockets}",
                    remaining.sockets.size <= baseline,
                )
                assertTrue(requireNotNull(telemetry.failuresRef.get()).snapshot().isEmpty())
                runBlocking { assertSessionUnpublished(client) }
            } finally {
                parentJob.cancel()
            }
        }
    }

    private fun buildGatedLoopbackClient(telemetry: RealStallTelemetry): SmbFileClient = SmbFileClient(
        context = appContext,
        smbContextFactory = SmbContextFactory { props, auth ->
            val gate = Any()
            val failures = SmbNegotiateFailures()
            telemetry.failuresRef.set(failures)
            val delegateConfig = object : DelegatingConfiguration(PropertyConfiguration(props)) {
                override fun getConnTimeout(): Int {
                    telemetry.delegateHeldGate.add(Thread.holdsLock(gate))
                    val value = super.getConnTimeout()
                    telemetry.observedTimeout.set(value)
                    if (telemetry.connTimeoutCalls.incrementAndGet() >= 2) {
                        telemetry.secondConnTimeoutReached.countDown()
                    }
                    return value
                }
            }
            val support = SmbNegotiateSocketSupport(
                closeSocket = { sock ->
                    telemetry.closeHeldGate.add(Thread.holdsLock(gate))
                    telemetry.fallbackCloses.incrementAndGet()
                    sock.close()
                },
            )
            SmbConnectContext(
                configuration = SmbGatedConfiguration(delegateConfig, gate),
                gate = gate,
                failures = failures,
                actualPool = SmbNegotiateTrackingPool(failures),
                socketSupport = support,
            ).withCredentials(auth)
        },
    )

    @Test
    fun nullBudgetIsSharedAndBounded() = runBlocking {
        val waits = mutableListOf<Long>()
        val warnings = mutableListOf<String>()
        val readCount = AtomicInteger(0)
        val fallbackCloses = AtomicInteger(0)
        var nowNs = 0L
        val handshakeCe = CancellationException("cancel-null-budget")
        val support = SmbNegotiateSocketSupport(
            resolveField = fixtureSocketResolver(readCount),
            closeSocket = { fallbackCloses.incrementAndGet() },
            nanoTime = { nowNs },
            pauseNanos = { ns -> waits.add(ns); nowNs += ns },
            warn = { warnings.add(it) },
        )
        val client = SmbFileClient(
            context = appContext,
            smbFileFactory = SmbFileFactory { _, _ ->
                mockk(relaxed = true) { every { connect() } throws handshakeCe }
            },
            smbContextFactory = SmbContextFactory { props, auth ->
                val bundle = createTestBundle(props = props, support = support)
                val cred = bundle.base.withCredentials(auth)
                bundle.base.failures.record(PrivateSocketTransport(cred, socket = null))
                bundle.base.failures.record(PrivateSocketTransport(cred, socket = null))
                cred
            },
            ioDispatcher = UnconfinedTestDispatcher(),
        )

        val caught = runCatching { client.connect(testSmbSource(), "/") }.exceptionOrNull()

        assertSame(handshakeCe, caught)
        assertEquals(6, readCount.get())
        assertEquals(2, waits.size)
        assertTrue("total wait must stay <= 100ms, got ${waits.sum()}", waits.sum() <= 100_000_000L)
        assertEquals(1, warnings.size)
        assertTrue(warnings[0].contains("SMB negotiate socket unavailable") && warnings[0].contains("count=2"))
        assertEquals(0, fallbackCloses.get())
    }

    @Test
    fun rescanStopsAndPreservesInterruptFlagWhenInterrupted() {
        val warnings = mutableListOf<String>()
        val pauseCalls = AtomicInteger(0)
        val support = SmbNegotiateSocketSupport(
            resolveField = fixtureSocketResolver(),
            nanoTime = { 0L },
            pauseNanos = {
                pauseCalls.incrementAndGet()
                throw InterruptedException("stop-wait")
            },
            warn = { warnings.add(it) },
        )
        val bundle = createTestBundle(support = support)
        val transport = PrivateSocketTransport(bundle.base, socket = null, disconnected = true)

        val stats = support.release(listOf(transport), bundle.base.transportPool, bundle.gate)

        assertTrue("interrupt flag must be preserved", Thread.currentThread().isInterrupted)
        assertEquals(1, pauseCalls.get())
        assertEquals(1, stats.readCount)
        assertEquals(0, stats.waitCount)
        assertEquals(1, stats.skips[SmbSocketSkip.UNAVAILABLE])
        assertEquals(1, warnings.size)
    }

    @Test
    fun parallelFailedConnectsOwnOnlyTheirSocket() = runBlocking {
        val bothRegistered = CountDownLatch(2)
        val slotA = ParallelCallSlot(user = "userA", port = 4451)
        val slotB = ParallelCallSlot(user = "userB", port = 4452)
        val slotsByUser = mapOf(slotA.user to slotA, slotB.user to slotB)
        val slotsByPort = mapOf(":${slotA.port}/" to slotA, ":${slotB.port}/" to slotB)
        val sharedClient = buildDispatchingParallelClient(bothRegistered, slotsByUser, slotsByPort)

        val jobA = async(Dispatchers.IO) {
            runCatching { sharedClient.connect(testSmbSource(slotA.port, slotA.user), "/") }.exceptionOrNull()
        }
        val jobB = async(Dispatchers.IO) {
            runCatching { sharedClient.connect(testSmbSource(slotB.port, slotB.user), "/") }.exceptionOrNull()
        }

        try {
            assertTrue(bothRegistered.await(5, TimeUnit.SECONDS))
            assertNotSame(slotA.credCtx.get(), slotB.credCtx.get())
            assertNotSame(slotA.gate.get(), slotB.gate.get())
            assertNotSame(slotA.pool.get(), slotB.pool.get())
            assertNotSame(requireNotNull(slotA.transport.get()), requireNotNull(slotB.transport.get()))
            assertSlotSnapshotMatchesOwnTransport(slotA)
            assertSlotSnapshotMatchesOwnTransport(slotB)

            slotA.releaseLatch.countDown()
            assertTrue(jobA.await() is SyncException)
            assertEquals(1 to 0, slotA.socketCloses.get() to slotB.socketCloses.get())
            assertEquals(1 to 0, slotA.poolCloses.get() to slotB.poolCloses.get())
            assertEquals(1 to 0, slotA.contextCloses.get() to slotB.contextCloses.get())
            assertTrue(slotA.socket.isClosed && !slotB.socket.isClosed)
            assertNoOwnerMismatchWarnings(slotA)
            assertNoOwnerMismatchWarnings(slotB)

            slotB.releaseLatch.countDown()
            assertTrue(jobB.await() is SyncException)
            assertEquals(1 to 1, slotA.socketCloses.get() to slotB.socketCloses.get())
            assertEquals(1 to 1, slotA.poolCloses.get() to slotB.poolCloses.get())
            assertEquals(1 to 1, slotA.contextCloses.get() to slotB.contextCloses.get())
            assertTrue(slotB.socket.isClosed)
            assertTrue("unexpected cross-access: ${slotA.crossAccess}", slotA.crossAccess.isEmpty())
            assertTrue("unexpected cross-access: ${slotB.crossAccess}", slotB.crossAccess.isEmpty())
            assertNoOwnerMismatchWarnings(slotA)
            assertNoOwnerMismatchWarnings(slotB)
            assertTrue("outer partial cleanup WARN must stay empty: $outerLogWarnings", outerLogWarnings.isEmpty())
            assertTrue(requireNotNull(slotA.failures.get()).snapshot().isEmpty())
            assertTrue(requireNotNull(slotB.failures.get()).snapshot().isEmpty())
            assertSessionUnpublished(sharedClient)
        } finally {
            slotA.releaseLatch.countDown()
            slotB.releaseLatch.countDown()
        }
    }

    private fun buildDispatchingParallelClient(
        bothRegistered: CountDownLatch,
        slotsByUser: Map<String, ParallelCallSlot>,
        slotsByPort: Map<String, ParallelCallSlot>,
    ): SmbFileClient = SmbFileClient(
        context = appContext,
        smbFileFactory = SmbFileFactory { url, ctx ->
            val slot = slotsByPort.entries.firstOrNull { (marker, _) -> url.contains(marker) }?.value
                ?: error("unexpected url $url")
            if (ctx !== slot.credCtx.get()) {
                slot.crossAccess.add("fileFactory received foreign context for ${slot.user}")
            }
            mockk(relaxed = true) {
                every { connect() } answers {
                    bothRegistered.countDown()
                    assertTrue(bothRegistered.await(5, TimeUnit.SECONDS))
                    assertTrue(slot.releaseLatch.await(5, TimeUnit.SECONDS))
                    throw SyncException(SyncErrorCode.CONNECTION_REFUSED, SyncOperation.CONNECT)
                }
            }
        },
        smbContextFactory = SmbContextFactory { props, auth ->
            val slot = slotsByUser[auth.username] ?: error("unexpected user ${auth.username}")
            val gate = Any()
            val failures = SmbNegotiateFailures()
            val pool = CountingPool(failures) { slot.poolCloses.incrementAndGet(); false }
            val support = SmbNegotiateSocketSupport(
                resolveField = fixtureSocketResolver(),
                closeSocket = { sock ->
                    if (sock !== slot.socket) slot.crossAccess.add("closed foreign socket for ${slot.user}")
                    slot.socketCloses.incrementAndGet()
                    sock.close()
                },
                warn = { message -> slot.warnings.add(message) },
            )
            val base = InstrumentedConnectContext(props, gate, failures, pool, support)
            val cred = base.withCredentials(auth)
            val trackedCred = object : CIFSContext by cred {
                override fun close(): Boolean {
                    slot.contextCloses.incrementAndGet()
                    return cred.close()
                }
            }
            val transport = PrivateSocketTransport(trackedCred, slot.socket)
            slot.gate.set(gate)
            slot.failures.set(failures)
            slot.pool.set(pool)
            slot.credCtx.set(trackedCred)
            slot.transport.set(transport)
            failures.record(transport)
            trackedCred
        },
        ioDispatcher = Dispatchers.IO,
    )

    @Test
    fun failedAddressThenSuccessDoesNotTouchLiveTransport() = runBlocking {
        val sockFailed = TrackableSocket()
        val sockLive = TrackableSocket()
        val sockActive = TrackableSocket()
        val sockForeign = TrackableSocket()
        val warnings = mutableListOf<String>()
        val fallbackClosed = mutableListOf<Socket>()
        val foreignCtx = mockk<CIFSContext>(relaxed = true) {
            every { transportPool } returns mockk<SmbTransportPool>(relaxed = true)
        }
        lateinit var credCtx: CIFSContext
        lateinit var liveTransport: PrivateSocketTransport

        val support = SmbNegotiateSocketSupport(
            resolveField = fixtureSocketResolver(),
            closeSocket = { sock -> fallbackClosed.add(sock); sock.close() },
            warn = { warnings.add(it) },
        )
        val client = SmbFileClient(
            context = appContext,
            smbFileFactory = SmbFileFactory { _, _ -> mockk(relaxed = true) { every { connect() } just runs } },
            smbContextFactory = SmbContextFactory { props, auth ->
                val bundle = createTestBundle(props = props, support = support) {
                    sockLive.close()
                    liveTransport.publishSocket(null)
                    credCtx.transportPool.removeTransport(liveTransport)
                    false
                }
                credCtx = bundle.base.withCredentials(auth)
                val failed = PrivateSocketTransport(credCtx, sockFailed, disconnected = true)
                liveTransport = PrivateSocketTransport(credCtx, sockLive, disconnected = false)
                bundle.base.failures.record(failed)
                bundle.base.failures.record(failed)
                bundle.base.failures.record(PrivateSocketTransport(credCtx, sockActive, disconnected = false))
                bundle.base.failures.record(PrivateSocketTransport(foreignCtx, sockForeign, disconnected = true))
                credCtx
            },
            ioDispatcher = UnconfinedTestDispatcher(),
        )

        client.connect(testSmbSource(), "/")
        assertEquals(0, sockFailed.closeCalls.get() + sockLive.closeCalls.get())

        client.disconnect()

        assertEquals(1, sockFailed.closeCalls.get())
        assertEquals(1, sockLive.closeCalls.get())
        assertEquals(0, sockActive.closeCalls.get() + sockForeign.closeCalls.get())
        assertSame(sockFailed, fallbackClosed.single())
        assertEquals(2, warnings.size)
        assertTrue(warnings.any { it.contains(SmbSocketSkip.STILL_ACTIVE.name) })
        assertTrue(warnings.any { it.contains(SmbSocketSkip.OWNER_MISMATCH.name) })
    }

    private suspend fun assertSessionUnpublished(client: SmbFileClient) {
        val browseFailure = runCatching { client.listDirectories("/") }.exceptionOrNull()
        assertTrue("session must remain unpublished, got $browseFailure", browseFailure is SyncException)
        assertEquals(SyncErrorCode.NOT_CONNECTED, (browseFailure as SyncException).code)
    }
}

private class LatePublishTelemetry {
    val waits = mutableListOf<Long>()
    val warnings = mutableListOf<String>()
    val writerHeldGate = CopyOnWriteArrayList<Boolean>()
    val readerHeldGate = CopyOnWriteArrayList<Boolean>()
    val pauseHeldGate = CopyOnWriteArrayList<Boolean>()
    val closeHeldGate = CopyOnWriteArrayList<Boolean>()
    val observedSockets = mutableListOf<Socket?>()
    val observedClosedFlags = mutableListOf<Boolean?>()
}

private class RealStallTelemetry {
    val connTimeoutCalls = AtomicInteger(0)
    val observedTimeout = AtomicInteger(-1)
    val fallbackCloses = AtomicInteger(0)
    val secondConnTimeoutReached = CountDownLatch(1)
    val delegateHeldGate = CopyOnWriteArrayList<Boolean>()
    val closeHeldGate = CopyOnWriteArrayList<Boolean>()
    val failuresRef = AtomicReference<SmbNegotiateFailures?>(null)
}

private class ParallelCallSlot(
    val user: String,
    val port: Int,
) {
    val releaseLatch = CountDownLatch(1)
    val socket = TrackableSocket()
    val socketCloses = AtomicInteger(0)
    val poolCloses = AtomicInteger(0)
    val contextCloses = AtomicInteger(0)
    val crossAccess = CopyOnWriteArrayList<String>()
    val gate = AtomicReference<Any?>(null)
    val failures = AtomicReference<SmbNegotiateFailures?>(null)
    val pool = AtomicReference<CountingPool?>(null)
    val credCtx = AtomicReference<CIFSContext?>(null)
    val transport = AtomicReference<PrivateSocketTransport?>(null)
    val warnings = CopyOnWriteArrayList<String>()
}

private fun assertSlotSnapshotMatchesOwnTransport(slot: ParallelCallSlot) {
    val expectedTransport = requireNotNull(slot.transport.get()) { "missing transport for ${slot.user}" }
    val snapshot = requireNotNull(slot.failures.get()) { "missing failures set for ${slot.user}" }.snapshot()
    assertEquals("expected exactly 1 registered transport for ${slot.user}: $snapshot", 1, snapshot.size)
    assertSame("registered transport identity mismatch for ${slot.user}", expectedTransport, snapshot[0])
}

private fun assertNoOwnerMismatchWarnings(slot: ParallelCallSlot) {
    assertTrue(
        "fallback scan for ${slot.user} must not emit OWNER_MISMATCH: ${slot.warnings}",
        slot.warnings.none { it.contains(SmbSocketSkip.OWNER_MISMATCH.name) },
    )
    assertTrue(
        "fallback scan for ${slot.user} emitted unexpected warnings: ${slot.warnings}",
        slot.warnings.isEmpty(),
    )
}
