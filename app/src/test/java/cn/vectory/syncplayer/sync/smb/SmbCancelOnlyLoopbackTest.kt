package cn.vectory.syncplayer.sync.smb

import android.content.Context
import android.util.Log
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import jcifs.context.CIFSContextWrapper
import jcifs.smb.SmbFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * S19 E4 paired cancel-only loopback regression tests for [SmbFileClient].
 *
 * Uses the real production adapter, real [SmbConnectContext] (with S14 publication gate and pool
 * ownership check via [SmbNegotiateSocketSupport]), and the existing [LoopbackTcpServer] silent
 * NEGOTIATE fixture plus [ProcNetSocketProbe]. Asserts ordering and outcomes only — never wall-clock
 * durations and never fixed sleeps.
 */
class SmbCancelOnlyLoopbackTest {

    private companion object {
        private const val WAIT_CAP_MS = 25_000L
        private const val SOCKET_DROP_WAIT_MS = 500L
    }

    private class AttemptProbe {
        val events = CopyOnWriteArrayList<String>()
        val liveAtCleanupStart = AtomicInteger(-1)
        val s14ClosedCount = AtomicInteger(0)
        val s14WarnCount = AtomicInteger(0)
        val observeFirstAttempt = AtomicBoolean(true)
    }

    private data class PairedOutcome(
        val failure: Throwable?,
        val events: List<String>,
        val liveAtCleanupStart: Int,
        val s14ClosedCount: Int,
        val s14WarnCount: Int,
        val remainingAfterCleanup: Int,
        val postFailureListError: Throwable?,
    )

    private val context = mockk<Context>(relaxed = true)
    private val logWarnings = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        stubOnlineNetwork(context)
        logWarnings.clear()
        mockkStatic(Log::class)
        every { Log.w(any<String>(), any<String>()) } answers {
            logWarnings.add(secondArg())
            0
        }
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
    }

    private fun runPairedAttempt(cancelOnly: Boolean): PairedOutcome {
        val probe = AttemptProbe()

        return LoopbackTcpServer.silentAfterNegotiate().use { server ->
            val baseline = ProcNetSocketProbe.requireClientSocketsToLoopbackPort(server.port).sockets.size
            val client = createObservedClient(server.port, probe)
            val failure = executeAgainstSilentServer(server, client, baseline, cancelOnly, probe.events)
            val remaining = ProcNetSocketProbe.requireSocketsAtMost(
                remotePort = server.port,
                maxCount = baseline,
                timeoutMs = SOCKET_DROP_WAIT_MS,
            ).sockets.size
            val listError = runBlocking {
                runCatching { client.listDirectories("/x") }.exceptionOrNull()
            }
            probe.observeFirstAttempt.set(false)
            assertAdapterReusableAfterCleanup(client)
            PairedOutcome(
                failure = failure,
                events = probe.events.toList(),
                liveAtCleanupStart = probe.liveAtCleanupStart.get() - baseline,
                s14ClosedCount = probe.s14ClosedCount.get(),
                s14WarnCount = probe.s14WarnCount.get(),
                remainingAfterCleanup = (remaining - baseline).coerceAtLeast(0),
                postFailureListError = listError,
            )
        }
    }

    private fun createObservedClient(port: Int, probe: AttemptProbe): SmbFileClient {
        val support = SmbNegotiateSocketSupport(
            closeSocket = { socket ->
                if (probe.observeFirstAttempt.get()) probe.s14ClosedCount.incrementAndGet()
                socket.close()
            },
            warn = { _ -> probe.s14WarnCount.incrementAndGet() },
        )
        return SmbFileClient(
            context = context,
            smbFileFactory = { url, ctx ->
                if (probe.observeFirstAttempt.get()) {
                    object : SmbFile(url, ctx) {
                        override fun connect() {
                            try {
                                super.connect()
                            } finally {
                                probe.events.add("handshake-exited")
                            }
                        }
                    }
                } else {
                    SmbFile(url, ctx)
                }
            },
            smbContextFactory = SmbContextFactory { props, authenticator ->
                val base = SmbConnectContext.create(props, socketSupport = support)
                val creds = base.withCredentials(authenticator)
                if (probe.observeFirstAttempt.get()) {
                    object : CIFSContextWrapper(creds) {
                        override fun close(): Boolean {
                            val live = ProcNetSocketProbe.requireClientSocketsToLoopbackPort(port).sockets.size
                            probe.liveAtCleanupStart.compareAndSet(-1, live)
                            probe.events.add("cleanup-started")
                            var closed = false
                            try {
                                closed = super.close()
                            } finally {
                                probe.events.add("cleanup-finished")
                            }
                            return closed
                        }
                    }
                } else {
                    creds
                }
            },
            ioDispatcher = Dispatchers.IO,
        )
    }

    private fun executeAgainstSilentServer(
        server: LoopbackTcpServer,
        client: SmbFileClient,
        baseline: Int,
        cancelOnly: Boolean,
        events: CopyOnWriteArrayList<String>,
    ): Throwable? {
        val parentJob = Job()
        val scope = CoroutineScope(parentJob + Dispatchers.Default)
        val terminal = CompletableDeferred<Result<Unit>>()
        val job = scope.launch {
            val outcome = runCatching { client.connect(testSmbSource(port = server.port), "/") }
            terminal.complete(outcome)
            val err = outcome.exceptionOrNull()
            if (err is CancellationException) throw err
        }
        try {
            server.requireNegotiateRead()
            events.add("negotiate-read")
            val liveWhileStalled = ProcNetSocketProbe.requireClientSocketsToLoopbackPort(server.port).sockets.size
            assertEquals("expected 1 live client socket after NEGOTIATE", baseline + 1, liveWhileStalled)

            if (cancelOnly) {
                job.cancel()
                events.add("job-cancelled")
            }

            val joined = runBlocking {
                withTimeoutOrNull(WAIT_CAP_MS) {
                    job.join()
                    true
                } ?: false
            }
            assertTrue("SMB connect did not finish within ${WAIT_CAP_MS}ms", joined)
            events.add("job-joined")
            val outcome = runBlocking { terminal.await() }
            assertTrue("expected non-success outcome against silent server", outcome.isFailure)
            return outcome.exceptionOrNull()
        } finally {
            parentJob.cancel()
        }
    }

    private fun assertAdapterReusableAfterCleanup(client: SmbFileClient) {
        LoopbackTcpServer.immediateClose().use { freshServer ->
            val baseline = ProcNetSocketProbe.requireClientSocketsToLoopbackPort(freshServer.port).sockets.size
            val failure = runBlocking {
                runCatching { client.connect(testSmbSource(port = freshServer.port), "/") }.exceptionOrNull()
            }
            freshServer.requireNegotiateRead()
            assertTrue("expected SyncException on follow-up probe, got $failure", failure is SyncException)
            assertEquals(SyncOperation.CONNECT, (failure as SyncException).operation)
            val remaining = ProcNetSocketProbe.requireSocketsAtMost(
                remotePort = freshServer.port,
                maxCount = baseline,
                timeoutMs = SOCKET_DROP_WAIT_MS,
            ).sockets.size
            assertTrue("follow-up probe leaked socket(s): $remaining > $baseline", remaining <= baseline)
        }
    }

    @Test(timeout = 30_000)
    fun `cancel only during silent negotiate delivers CE and drops socket only after adapter cleanup`() {
        val result = runPairedAttempt(cancelOnly = true)

        assertTrue("expected CancellationException, got ${result.failure}", result.failure is CancellationException)
        assertEquals(
            listOf(
                "negotiate-read",
                "job-cancelled",
                "handshake-exited",
                "cleanup-started",
                "cleanup-finished",
                "job-joined",
            ),
            result.events,
        )
        assertEquals("socket must remain live until adapter cleanup starts", 1, result.liveAtCleanupStart)
        assertEquals("expected S14 fallback to close the negotiate socket once", 1, result.s14ClosedCount)
        assertEquals("expected zero S14 warnings", 0, result.s14WarnCount)
        assertEquals("expected zero leaked sockets after cleanup", 0, result.remainingAfterCleanup)
        assertTrue("expected NOT_CONNECTED after cancelled connect", result.postFailureListError is SyncException)
        assertEquals(SyncErrorCode.NOT_CONNECTED, (result.postFailureListError as SyncException).code)
        assertTrue("expected zero adapter cleanup warnings: $logWarnings", logWarnings.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `continue during silent negotiate fails with timeout and drops socket after adapter cleanup`() {
        val result = runPairedAttempt(cancelOnly = false)

        assertTrue("expected SyncException, got ${result.failure}", result.failure is SyncException)
        val syncFailure = result.failure as SyncException
        assertEquals(SyncErrorCode.TIMEOUT, syncFailure.code)
        assertEquals(SyncOperation.CONNECT, syncFailure.operation)
        assertEquals(
            listOf(
                "negotiate-read",
                "handshake-exited",
                "cleanup-started",
                "cleanup-finished",
                "job-joined",
            ),
            result.events,
        )
        assertEquals("socket must remain live until adapter cleanup starts", 1, result.liveAtCleanupStart)
        assertEquals("expected S14 fallback to close the negotiate socket once", 1, result.s14ClosedCount)
        assertEquals("expected zero S14 warnings", 0, result.s14WarnCount)
        assertEquals("expected zero leaked sockets after cleanup", 0, result.remainingAfterCleanup)
        assertTrue("expected NOT_CONNECTED after failed connect", result.postFailureListError is SyncException)
        assertEquals(SyncErrorCode.NOT_CONNECTED, (result.postFailureListError as SyncException).code)
        assertTrue("expected zero adapter cleanup warnings: $logWarnings", logWarnings.isEmpty())
    }
}
