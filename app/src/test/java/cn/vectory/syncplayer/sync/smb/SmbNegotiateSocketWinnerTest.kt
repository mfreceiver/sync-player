package cn.vectory.syncplayer.sync.smb

import android.content.Context
import android.util.Log
import cn.vectory.syncplayer.debug.DebugLogger
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import jcifs.CIFSException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class SmbNegotiateSocketWinnerTest {

    private class BareThrowable(message: String) : Throwable(message)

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
    }

    @Test
    fun poolCloseAndSingleSocketCloseFailureStillClosesRemaining() {
        val poolFailure = CIFSException("pool-close-failed")
        val sockBad = TrackableSocket(onClose = { throw IOException("close-io") })
        val sockGood = TrackableSocket()
        val warnings = mutableListOf<String>()
        val bundle = createTestBundle(
            support = SmbNegotiateSocketSupport(resolveField = fixtureSocketResolver(), warn = { warnings.add(it) }),
            onPoolClose = { throw poolFailure },
        )
        bundle.base.failures.record(PrivateSocketTransport(bundle.base, sockBad))
        bundle.base.failures.record(PrivateSocketTransport(bundle.base, sockGood))

        val caught = runCatching { bundle.base.close() }.exceptionOrNull()

        assertSame(poolFailure, caught)
        assertEquals(1, sockGood.closeCalls.get())
        assertEquals(1, warnings.size)
        assertTrue(warnings[0].contains(SmbSocketSkip.CLOSE_FAILED.name))
        assertTrue(outerLogWarnings.isEmpty())
    }

    @Test
    fun singleEscapingThrowableFromScanOrWarnIsReturnedAsIs() {
        val scanBare = BareThrowable("single-scan-bare")
        assertSingleEscaping(
            expected = scanBare,
            support = SmbNegotiateSocketSupport(
                resolveField = fixtureSocketResolver(),
                closeSocket = { raise(scanBare) },
            ),
        )

        val warnCe = CancellationException("single-warn-ce")
        assertSingleEscaping(
            expected = warnCe,
            support = SmbNegotiateSocketSupport(
                resolveField = fixtureSocketResolver(),
                closeSocket = { raise(IOException("bad-sock")) },
                warn = { raise(warnCe) },
            ),
        )

        val warnBare = BareThrowable("single-warn-bare")
        assertSingleEscaping(
            expected = warnBare,
            support = SmbNegotiateSocketSupport(
                resolveField = fixtureSocketResolver(),
                closeSocket = { raise(IOException("bad-sock")) },
                warn = { raise(warnBare) },
            ),
        )

        val warnError = AssertionError("single-warn-err")
        assertSingleEscaping(
            expected = warnError,
            support = SmbNegotiateSocketSupport(
                resolveField = fixtureSocketResolver(),
                closeSocket = { raise(IOException("bad-sock")) },
                warn = { raise(warnError) },
            ),
        )

        val poolBare = BareThrowable("single-pool-bare")
        val bundle = createTestBundle(onPoolClose = { raise(poolBare) })
        bundle.base.failures.record(PrivateSocketTransport(bundle.base, TrackableSocket()))
        val caught = runCatching { bundle.base.close() }.exceptionOrNull()
        assertSame(poolBare, caught)
        assertEquals(0, caught?.suppressed?.size)
    }

    private fun assertSingleEscaping(
        expected: Throwable,
        support: SmbNegotiateSocketSupport,
    ) {
        val bundle = createTestBundle(support = support)
        bundle.base.failures.record(PrivateSocketTransport(bundle.base, TrackableSocket()))
        val caught = runCatching { bundle.base.close() }.exceptionOrNull()
        assertSame(expected, caught)
        assertEquals(0, caught?.suppressed?.size)
    }

    @Test
    fun contextCloseWinnerTablePreservesPriorityAndSuppression() {
        val poolErr = CIFSException("pool")
        val scanCe = CancellationException("scan-ce")
        assertCloseScanWinner(poolErr, scanCe, expectedWinner = scanCe, expectedSuppressed = poolErr)

        val poolFatal = AssertionError("pool-fatal")
        val scanCe2 = CancellationException("scan-ce-2")
        assertCloseScanWinner(poolFatal, scanCe2, expectedWinner = poolFatal, expectedSuppressed = scanCe2)

        val firstFatal = AssertionError("first")
        val secondFatal = AssertionError("second")
        assertCloseScanWinner(firstFatal, secondFatal, expectedWinner = firstFatal, expectedSuppressed = secondFatal)

        val sameFatal = AssertionError("same")
        assertCloseScanWinner(sameFatal, sameFatal, expectedWinner = sameFatal, expectedSuppressed = null)
    }

    @Test
    fun bareThrowableAndWarnCeFollowWinnerRules() {
        // Ordinary library close failure + WARN CE => CE takes over and suppresses library failure.
        val poolOrdForWarnCe = CIFSException("pool-warn-ce")
        val warnCe = CancellationException("warn-ce")
        assertCloseWarnWinner(poolOrdForWarnCe, warnCe, expectedWinner = warnCe, expectedSuppressed = poolOrdForWarnCe)

        // Existing library close CE + WARN CE => internal merge keeps first CE and suppresses WARN CE.
        val poolCe = CancellationException("pool-ce")
        val warnCeOnPoolCe = CancellationException("warn-ce-on-pool-ce")
        assertCloseWarnWinner(poolCe, warnCeOnPoolCe, expectedWinner = poolCe, expectedSuppressed = warnCeOnPoolCe)

        // Ordinary library close failure + bare Throwable (scan / WARN) => original order preserved.
        val poolOrdScan = CIFSException("pool-ord-scan-bare")
        val scanBare = BareThrowable("scan-bare")
        assertCloseScanWinner(poolOrdScan, scanBare, expectedWinner = poolOrdScan, expectedSuppressed = scanBare)

        val poolOrdWarn = CIFSException("pool-ord-warn-bare")
        val warnBare = BareThrowable("warn-bare")
        assertCloseWarnWinner(poolOrdWarn, warnBare, expectedWinner = poolOrdWarn, expectedSuppressed = warnBare)

        // Bare library close failure + CE / bare (scan / WARN) => bare is not ordinary Exception, original order wins.
        val poolBareVsScanCe = BareThrowable("pool-bare-scan-ce")
        val scanCe = CancellationException("scan-ce")
        assertCloseScanWinner(poolBareVsScanCe, scanCe, expectedWinner = poolBareVsScanCe, expectedSuppressed = scanCe)

        val poolBareVsWarnCe = BareThrowable("pool-bare-warn-ce")
        val warnCe2 = CancellationException("warn-ce-2")
        assertCloseWarnWinner(
            poolBareVsWarnCe,
            warnCe2,
            expectedWinner = poolBareVsWarnCe,
            expectedSuppressed = warnCe2,
        )

        val poolBareFirst = BareThrowable("pool-bare-first")
        val scanBareSecond = BareThrowable("scan-bare-second")
        assertCloseScanWinner(
            poolBareFirst,
            scanBareSecond,
            expectedWinner = poolBareFirst,
            expectedSuppressed = scanBareSecond,
        )

        // Bare Throwable vs Error => first Error wins regardless of order.
        val poolBareVsScanErr = BareThrowable("pool-bare-scan-err")
        val scanErr = AssertionError("scan-err")
        assertCloseScanWinner(
            poolBareVsScanErr,
            scanErr,
            expectedWinner = scanErr,
            expectedSuppressed = poolBareVsScanErr,
        )

        val poolBareVsWarnErr = BareThrowable("pool-bare-warn-err")
        val warnErr = AssertionError("warn-err")
        assertCloseWarnWinner(
            poolBareVsWarnErr,
            warnErr,
            expectedWinner = warnErr,
            expectedSuppressed = poolBareVsWarnErr,
        )

        val poolErrVsScanBare = AssertionError("pool-err-scan-bare")
        val scanBare2 = BareThrowable("scan-bare-2")
        assertCloseScanWinner(
            poolErrVsScanBare,
            scanBare2,
            expectedWinner = poolErrVsScanBare,
            expectedSuppressed = scanBare2,
        )
    }

    @Test
    fun ordinaryWarnBackendFailureInvokesOncePerReason() {
        // Two transports sharing one skip reason => warn backend invoked once, not retried or duplicated.
        val poolErrSingle = CIFSException("pool-warn-single-reason")
        val singleReasonCalls = AtomicInteger(0)
        val bundleSingle = createTestBundle(
            support = SmbNegotiateSocketSupport(
                resolveField = fixtureSocketResolver(),
                closeSocket = { raise(IOException("bad-sock")) },
                warn = {
                    singleReasonCalls.incrementAndGet()
                    raise(IllegalStateException("warn-down"))
                },
            ),
            onPoolClose = { raise(poolErrSingle) },
        )
        bundleSingle.base.failures.record(PrivateSocketTransport(bundleSingle.base, TrackableSocket()))
        bundleSingle.base.failures.record(PrivateSocketTransport(bundleSingle.base, TrackableSocket()))
        val caughtSingle = runCatching { bundleSingle.base.close() }.exceptionOrNull()
        assertSame(poolErrSingle, caughtSingle)
        assertEquals(0, caughtSingle?.suppressed?.size)
        assertEquals(1, singleReasonCalls.get())

        // Two distinct skip reasons (CLOSE_FAILED x2 + STILL_ACTIVE x1) => once per reason (2 total).
        val poolErrMulti = CIFSException("pool-warn-two-reasons")
        val multiReasonCalls = AtomicInteger(0)
        val multiReasonCounts = mutableMapOf<SmbSocketSkip, Int>()
        val bundleMulti = createTestBundle(
            support = SmbNegotiateSocketSupport(
                resolveField = fixtureSocketResolver(),
                closeSocket = { raise(IOException("bad-sock")) },
                warn = { message ->
                    multiReasonCalls.incrementAndGet()
                    val reason = requireNotNull(extractSkipReason(message)) {
                        "missing diagnostic skip reason in warn message: $message"
                    }
                    multiReasonCounts[reason] = (multiReasonCounts[reason] ?: 0) + 1
                    raise(IllegalStateException("warn-down"))
                },
            ),
            onPoolClose = { raise(poolErrMulti) },
        )
        val baseMulti = bundleMulti.base
        baseMulti.failures.record(PrivateSocketTransport(baseMulti, TrackableSocket(), disconnected = true))
        baseMulti.failures.record(PrivateSocketTransport(baseMulti, TrackableSocket(), disconnected = true))
        baseMulti.failures.record(PrivateSocketTransport(baseMulti, TrackableSocket(), disconnected = false))
        val caughtMulti = runCatching { baseMulti.close() }.exceptionOrNull()
        assertSame(poolErrMulti, caughtMulti)
        assertEquals(0, caughtMulti?.suppressed?.size)
        assertEquals(2, multiReasonCalls.get())
        assertEquals(
            mapOf(
                SmbSocketSkip.CLOSE_FAILED to 1,
                SmbSocketSkip.STILL_ACTIVE to 1,
            ),
            multiReasonCounts,
        )
    }

    @Test
    fun warnBackendFailureRespectsOrdinaryVsFatalBoundary() {
        // Normal library close + ordinary WARN backend failure => returns cleanly, warn called once.
        val normalWarnCalls = AtomicInteger(0)
        val bundleNormal = createTestBundle(
            support = SmbNegotiateSocketSupport(
                resolveField = fixtureSocketResolver(),
                closeSocket = { raise(IOException("bad-sock")) },
                warn = {
                    normalWarnCalls.incrementAndGet()
                    raise(IllegalStateException("warn-down"))
                },
            ),
        )
        bundleNormal.base.failures.record(PrivateSocketTransport(bundleNormal.base, TrackableSocket()))
        assertNull(runCatching { bundleNormal.base.close() }.exceptionOrNull())
        assertEquals(1, normalWarnCalls.get())

        // Fatal WARN backend failure takes over ordinary pool close failure.
        val poolErrFatalWarn = CIFSException("pool-warn-err")
        val warnFatal = AssertionError("warn-fatal")
        val fatalWarnCalls = AtomicInteger(0)
        val bundleFatalWarn = createTestBundle(
            support = SmbNegotiateSocketSupport(
                resolveField = fixtureSocketResolver(),
                closeSocket = { raise(IOException("bad-sock")) },
                warn = {
                    fatalWarnCalls.incrementAndGet()
                    raise(warnFatal)
                },
            ),
            onPoolClose = { raise(poolErrFatalWarn) },
        )
        bundleFatalWarn.base.failures.record(PrivateSocketTransport(bundleFatalWarn.base, TrackableSocket()))
        val caughtWarn = runCatching { bundleFatalWarn.base.close() }.exceptionOrNull()
        assertSame(warnFatal, caughtWarn)
        assertSame(poolErrFatalWarn, caughtWarn?.suppressed?.single())
        assertEquals(1, fatalWarnCalls.get())
    }

    private fun assertCloseScanWinner(
        closeThrows: Throwable,
        scanThrows: Throwable,
        expectedWinner: Throwable,
        expectedSuppressed: Throwable?,
    ) {
        val bundle = createTestBundle(
            support = SmbNegotiateSocketSupport(
                resolveField = fixtureSocketResolver(),
                closeSocket = { throw scanThrows },
            ),
            onPoolClose = { throw closeThrows },
        )
        bundle.base.failures.record(PrivateSocketTransport(bundle.base, TrackableSocket()))
        val caught = runCatching { bundle.base.close() }.exceptionOrNull()
        assertSame(expectedWinner, caught)
        if (expectedSuppressed == null) {
            assertEquals(0, caught?.suppressed?.size)
        } else {
            assertSame(expectedSuppressed, caught?.suppressed?.single())
        }
    }

    private fun assertCloseWarnWinner(
        closeThrows: Throwable,
        warnThrows: Throwable,
        expectedWinner: Throwable,
        expectedSuppressed: Throwable?,
    ) {
        val warnCalls = AtomicInteger(0)
        val bundle = createTestBundle(
            support = SmbNegotiateSocketSupport(
                resolveField = fixtureSocketResolver(),
                closeSocket = { raise(IOException("trigger-warn")) },
                warn = {
                    warnCalls.incrementAndGet()
                    throw warnThrows
                },
            ),
            onPoolClose = { throw closeThrows },
        )
        bundle.base.failures.record(PrivateSocketTransport(bundle.base, TrackableSocket()))
        val caught = runCatching { bundle.base.close() }.exceptionOrNull()
        assertSame(expectedWinner, caught)
        assertEquals(1, warnCalls.get())
        if (expectedSuppressed == null) {
            assertEquals(0, caught?.suppressed?.size)
        } else {
            assertSame(expectedSuppressed, caught?.suppressed?.single())
        }
    }

    @Test
    fun unhookFailureSkipsPoolCloseButStillRunsFallbackScan() {
        val unhookFailure = IllegalStateException("jvm-shutting-down")
        val socket = TrackableSocket()
        val gate = Any()
        val failures = SmbNegotiateFailures()
        val pool = CountingPool(failures)
        val ctx = InstrumentedConnectContext(
            props = testSmbProps(),
            gate = gate,
            failures = failures,
            pool = pool,
            support = SmbNegotiateSocketSupport(resolveField = fixtureSocketResolver()),
            onBaseClose = { throw unhookFailure },
        )
        failures.record(PrivateSocketTransport(ctx, socket))

        val caught = runCatching { ctx.close() }.exceptionOrNull()

        assertSame(unhookFailure, caught)
        assertEquals("actualPool.close must not start if super.close unhook throws", 0, pool.closeCalls.get())
        assertEquals("fallback scan must still close leaked socket", 1, socket.closeCalls.get())
        assertTrue(failures.snapshot().isEmpty())
    }

    @Test
    fun normalLibraryClosePreservesOuterResultWithoutPartialCleanupWarn() = runBlocking {
        val handshakeSync = SyncException(SyncErrorCode.CONNECTION_REFUSED, SyncOperation.CONNECT)
        val innerWarnCalls = AtomicInteger(0)
        val caughtSync = runConnectWithSupport(
            handshakeFailure = handshakeSync,
            support = SmbNegotiateSocketSupport(
                resolveField = fixtureSocketResolver(),
                closeSocket = { raise(IOException("close-io")) },
                warn = { innerWarnCalls.incrementAndGet() },
            ),
        )
        assertSame(handshakeSync, caughtSync)
        assertEquals(0, caughtSync?.suppressed?.size)
        assertEquals(1, innerWarnCalls.get())
        assertTrue("partial cleanup WARN must stay 0 when library close succeeds", outerLogWarnings.isEmpty())

        val handshakeCe = CancellationException("handshake-ce-normal-close")
        val swallowedWarnCalls = AtomicInteger(0)
        val caughtCe = runConnectWithSupport(
            handshakeFailure = handshakeCe,
            support = SmbNegotiateSocketSupport(
                resolveField = fixtureSocketResolver(),
                closeSocket = { raise(IOException("close-io")) },
                warn = {
                    swallowedWarnCalls.incrementAndGet()
                    raise(IllegalStateException("warn-backend-down"))
                },
            ),
        )
        assertSame(handshakeCe, caughtCe)
        assertEquals(0, caughtCe?.suppressed?.size)
        assertEquals(1, swallowedWarnCalls.get())
        assertTrue("partial cleanup WARN must stay 0 when library close succeeds", outerLogWarnings.isEmpty())

        val handshakeOrdinary = ConnectException("refused-normal-close")
        val ordinaryWarnCalls = AtomicInteger(0)
        val caughtOrdinary = runConnectWithSupport(
            handshakeFailure = handshakeOrdinary,
            support = SmbNegotiateSocketSupport(
                resolveField = fixtureSocketResolver(),
                closeSocket = { raise(IOException("close-io")) },
                warn = { ordinaryWarnCalls.incrementAndGet() },
            ),
        )
        assertTrue("ordinary failure must classify into SyncException", caughtOrdinary is SyncException)
        val classified = caughtOrdinary as SyncException
        assertEquals(SyncErrorCode.CONNECTION_REFUSED, classified.code)
        assertEquals(SyncOperation.CONNECT, classified.operation)
        assertSame(handshakeOrdinary, classified.cause)
        assertEquals(0, classified.suppressed.size)
        assertEquals(1, ordinaryWarnCalls.get())
        assertTrue("partial cleanup WARN must stay 0 when library close succeeds", outerLogWarnings.isEmpty())
    }

    @Test
    fun outerConnectPreservesWinnerTableWhenContextCloseThrows() = runBlocking {
        val handshakeSync = SyncException(SyncErrorCode.CONNECTION_REFUSED, SyncOperation.CONNECT)
        val releaseCe1 = CancellationException("release-ce-1")
        assertSame(releaseCe1, runConnectWithCloseFailure(handshakeSync, releaseCe1))

        val handshakeCe = CancellationException("handshake-ce")
        val releaseCe2 = CancellationException("release-ce-2")
        assertSame(handshakeCe, runConnectWithCloseFailure(handshakeCe, releaseCe2))

        val handshakeError = AssertionError("handshake-error")
        val releaseError = AssertionError("release-error")
        val caught = runConnectWithCloseFailure(handshakeError, releaseError)
        assertSame(handshakeError, caught)
        assertSame(releaseError, caught?.suppressed?.single())
    }

    private suspend fun runConnectWithCloseFailure(
        handshakeFailure: Throwable,
        closeScanFailure: Throwable,
    ): Throwable? = runConnectWithSupport(
        handshakeFailure = handshakeFailure,
        support = SmbNegotiateSocketSupport(
            resolveField = fixtureSocketResolver(),
            closeSocket = { throw closeScanFailure },
        ),
    )

    private suspend fun runConnectWithSupport(
        handshakeFailure: Throwable,
        support: SmbNegotiateSocketSupport,
    ): Throwable? {
        val client = SmbFileClient(
            context = appContext,
            smbFileFactory = SmbFileFactory { _, _ ->
                mockk(relaxed = true) { every { connect() } throws handshakeFailure }
            },
            smbContextFactory = SmbContextFactory { props, auth ->
                val bundle = createTestBundle(props = props, support = support)
                val cred = bundle.base.withCredentials(auth)
                bundle.base.failures.record(PrivateSocketTransport(cred, TrackableSocket()))
                cred
            },
            ioDispatcher = UnconfinedTestDispatcher(),
        )
        return runCatching { client.connect(testSmbSource(), "/") }.exceptionOrNull()
    }
}

private val SKIP_REASON_REGEX = Regex("""reason=([A-Z_]+)""")

private fun extractSkipReason(warnMessage: String): SmbSocketSkip? {
    if (warnMessage.startsWith("SMB negotiate socket unavailable:")) {
        return SmbSocketSkip.UNAVAILABLE
    }
    val reasonName = SKIP_REASON_REGEX.find(warnMessage)?.groupValues?.get(1) ?: return null
    return SmbSocketSkip.entries.firstOrNull { it.name == reasonName }
}

/** Moves the `throw` out of test lambdas so ThrowsCount sees one site. */
private fun raise(failure: Throwable): Nothing = throw failure
