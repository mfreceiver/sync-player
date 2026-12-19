package cn.vectory.syncplayer.sync.sftp

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.sync.smb.ProcNetSocketProbe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import net.schmizz.sshj.DefaultSecurityProviderConfig
import net.schmizz.sshj.SSHClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * S19 E4 paired cancel-only loopback regression tests for [SftpFileClient].
 *
 * Covers both silent windows against the real production [SftpFileClient] and sshj 0.41.2:
 * - ident-read silent (server validates client ident line then stays silent)
 * - post-ident KEX silent (server sends [VALID_SERVER_IDENT], validates client ident and
 *   `SSH_MSG_KEXINIT`, then stays silent)
 *
 * Asserts event ordering, outcomes, peer EOF / kernel socket release after adapter cleanup,
 * and untouched TOFU trust store — never wall-clock durations and never fixed sleeps.
 */
class SftpCancelOnlyLoopbackTest {

    private companion object {
        private const val WAIT_CAP_MS = 45_000L
        private const val PEER_DROP_WAIT_MS = 2_000L
        private const val SOCKET_DROP_WAIT_MS = 500L
        private const val SERVER_JOIN_TIMEOUT_MS = 1_000L
        private const val READ_BUF_SIZE = 256
    }

    private enum class StallStage {
        IDENT_READ,
        POST_IDENT_KEX,
    }

    private class AttemptProbe {
        val events = CopyOnWriteArrayList<String>()
        val liveAtCleanupStart = AtomicInteger(-1)
        val cleanupStartNs = AtomicLong(0L)
        val observeFirstAttempt = AtomicBoolean(true)
    }

    private data class PairedOutcome(
        val failure: Throwable?,
        val events: List<String>,
        val liveAtCleanupStart: Int,
        val cleanupStartNs: Long,
        val peerDropNs: Long?,
        val peerDropKind: String,
        val remainingAfterCleanup: Int,
        val postFailureListError: Throwable?,
        val trustStoreUntouched: Boolean,
    )

    private class SilentSftpLoopbackServer(
        private val stage: StallStage,
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0, SERVER_BACKLOG, InetAddress.getByName(LOOPBACK_HOST))
        private val closed = AtomicBoolean(false)
        private val stallReady = CountDownLatch(1)
        private val stallFailure = AtomicReference<Throwable?>(null)
        private val peerDropLatch = CountDownLatch(1)
        private val peerDropNs = AtomicLong(0L)
        private val peerDropKind = AtomicReference("NONE")
        private val acceptedPeer = AtomicReference<Socket?>(null)
        private val workerThread: Thread

        val port: Int get() = serverSocket.localPort

        init {
            workerThread = Thread({ runServer() }, "sftp-e4-$stage-$port").apply {
                isDaemon = true
                start()
            }
        }

        private fun runServer() {
            val peer = runCatching { serverSocket.accept() }.getOrNull() ?: return
            acceptedPeer.set(peer)
            val barrierOk = runStallBarrier(peer)
            if (barrierOk) {
                awaitClientDrop(peer)
            }
        }

        private fun runStallBarrier(peer: Socket): Boolean {
            val result = runCatching {
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STEP_TIMEOUT_MS)
                if (stage == StallStage.POST_IDENT_KEX) {
                    writeAscii(peer, VALID_SERVER_IDENT)
                    readCompleteClientIdent(peer, deadline)
                    assertKexInitReceived(peer, deadline)
                } else {
                    readCompleteClientIdent(peer, deadline)
                }
            }
            result.exceptionOrNull()?.let { stallFailure.compareAndSet(null, it) }
            stallReady.countDown()
            return result.isSuccess
        }

        private fun awaitClientDrop(peer: Socket) {
            try {
                peer.soTimeout = 0
                val buf = ByteArray(READ_BUF_SIZE)
                val input = peer.getInputStream()
                while (input.read(buf) >= 0) {
                    // Drain any client bytes silently until FIN or RST.
                }
                if (!closed.get()) {
                    peerDropKind.compareAndSet("NONE", "EOF")
                    peerDropNs.compareAndSet(0L, System.nanoTime())
                    peerDropLatch.countDown()
                }
            } catch (e: IOException) {
                if (!closed.get()) {
                    peerDropKind.compareAndSet("NONE", "IOE:${e.javaClass.simpleName}")
                    peerDropNs.compareAndSet(0L, System.nanoTime())
                    peerDropLatch.countDown()
                }
            }
        }

        fun awaitStallReady() {
            assertTrue("SFTP $stage stall barrier timed out", stallReady.await(STEP_TIMEOUT_MS, TimeUnit.MILLISECONDS))
            val err = stallFailure.get()
            if (err != null) {
                throw AssertionError("SFTP $stage stall barrier failed: ${err.javaClass.simpleName}", err)
            }
        }

        fun awaitPeerDropNs(): Long? {
            if (peerDropNs.get() == 0L) {
                peerDropLatch.await(PEER_DROP_WAIT_MS, TimeUnit.MILLISECONDS)
            }
            return peerDropNs.get().takeIf { it != 0L }
        }

        fun peerDropKind(): String = peerDropKind.get()

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            runCatching { serverSocket.close() }
            runCatching { acceptedPeer.getAndSet(null)?.close() }
            workerThread.interrupt()
            runCatching { workerThread.join(SERVER_JOIN_TIMEOUT_MS) }
        }
    }

    private lateinit var context: Context
    private var tempDir: File? = null
    private val logWarnings = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        val createdDir = Files.createTempDirectory("sftp-cancel-only-test-").toFile()
        tempDir = createdDir
        context = mockk(relaxed = true)
        every { context.filesDir } returns createdDir
        stubNetworkOk()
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
        tempDir?.deleteRecursively()
        tempDir = null
    }

    private fun stubNetworkOk() {
        val cm = mockk<ConnectivityManager>()
        val network = mockk<Network>()
        val caps = mockk<NetworkCapabilities>()
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        every { cm.activeNetwork } returns network
        every { cm.getNetworkCapabilities(network) } returns caps
        every { caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
    }

    private fun loopbackSource(port: Int) = SyncSource(
        name = "loopback-sftp",
        protocol = SyncProtocol.SFTP,
        host = LOOPBACK_HOST,
        port = port,
        username = "u",
        password = "p",
    )

    private fun runPairedAttempt(stage: StallStage, cancelOnly: Boolean): PairedOutcome {
        val probe = AttemptProbe()

        return SilentSftpLoopbackServer(stage).use { server ->
            val baseline = ProcNetSocketProbe.requireClientSocketsToLoopbackPort(server.port).sockets.size
            val client = createObservedClient(server.port, probe)
            val failure = executeAgainstSilentServer(server, client, baseline, cancelOnly, probe.events)
            val peerDrop = server.awaitPeerDropNs()
            val remaining = ProcNetSocketProbe.requireSocketsAtMost(
                remotePort = server.port,
                maxCount = baseline,
                timeoutMs = SOCKET_DROP_WAIT_MS,
            ).sockets.size
            val listError = runBlocking {
                runCatching { client.listDirectories("/") }.exceptionOrNull()
            }
            val hostsFile = File(requireNotNull(tempDir), "known_hosts.properties")
            val trustUntouched = !hostsFile.exists() || hostsFile.length() == 0L
            probe.observeFirstAttempt.set(false)
            assertAdapterReusableAfterCleanup(client)
            PairedOutcome(
                failure = failure,
                events = probe.events.toList(),
                liveAtCleanupStart = probe.liveAtCleanupStart.get() - baseline,
                cleanupStartNs = probe.cleanupStartNs.get(),
                peerDropNs = peerDrop,
                peerDropKind = server.peerDropKind(),
                remainingAfterCleanup = (remaining - baseline).coerceAtLeast(0),
                postFailureListError = listError,
                trustStoreUntouched = trustUntouched,
            )
        }
    }

    private fun createObservedClient(port: Int, probe: AttemptProbe): SftpFileClient = SftpFileClient(
        context = context,
        sshClientFactory = {
            if (probe.observeFirstAttempt.get()) {
                object : SSHClient(DefaultSecurityProviderConfig()) {
                    init {
                        socketFactory = EofTrackingSocketFactory()
                    }

                    override fun connect(hostname: String, remotePort: Int) {
                        try {
                            super.connect(hostname, remotePort)
                        } finally {
                            probe.events.add("handshake-exited")
                        }
                    }

                    override fun disconnect() {
                        val live = ProcNetSocketProbe.requireClientSocketsToLoopbackPort(port).sockets.size
                        probe.liveAtCleanupStart.compareAndSet(-1, live)
                        probe.cleanupStartNs.compareAndSet(0L, System.nanoTime())
                        probe.events.add("cleanup-started")
                        try {
                            super.disconnect()
                        } finally {
                            probe.events.add("cleanup-finished")
                        }
                    }
                }
            } else {
                createDefaultSshClient()
            }
        },
        ioDispatcher = Dispatchers.IO,
    )

    private fun executeAgainstSilentServer(
        server: SilentSftpLoopbackServer,
        client: SftpFileClient,
        baseline: Int,
        cancelOnly: Boolean,
        events: CopyOnWriteArrayList<String>,
    ): Throwable? {
        val parentJob = Job()
        val scope = CoroutineScope(parentJob + Dispatchers.Default)
        val terminal = CompletableDeferred<Result<Unit>>()
        val job = scope.launch {
            val outcome = runCatching { client.connect(loopbackSource(server.port), "/") }
            terminal.complete(outcome)
            val err = outcome.exceptionOrNull()
            if (err is CancellationException) throw err
        }
        try {
            server.awaitStallReady()
            events.add("stall-ready")
            val liveWhileStalled = ProcNetSocketProbe.requireClientSocketsToLoopbackPort(server.port).sockets.size
            assertEquals("expected 1 live client socket at stall barrier", baseline + 1, liveWhileStalled)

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
            assertTrue("SFTP connect did not finish within ${WAIT_CAP_MS}ms", joined)
            events.add("job-joined")
            val outcome = runBlocking { terminal.await() }
            assertTrue("expected non-success outcome against silent server", outcome.isFailure)
            return outcome.exceptionOrNull()
        } finally {
            parentJob.cancel()
        }
    }

    private fun assertAdapterReusableAfterCleanup(client: SftpFileClient) {
        ServerSocket(0, SERVER_BACKLOG, InetAddress.getByName(LOOPBACK_HOST)).use { freshServer ->
            val port = freshServer.localPort
            val baseline = ProcNetSocketProbe.requireClientSocketsToLoopbackPort(port).sockets.size
            val acceptThread = Thread({
                runCatching { freshServer.accept() }.getOrNull()?.use { peer ->
                    peer.shutdownOutput()
                }
            }, "sftp-e4-followup-$port").apply {
                isDaemon = true
                start()
            }
            try {
                val failure = runBlocking {
                    runCatching { client.connect(loopbackSource(port), "/") }.exceptionOrNull()
                }
                assertTrue("expected SyncException on follow-up probe, got $failure", failure is SyncException)
                assertEquals(SyncErrorCode.CONNECTION_REFUSED, (failure as SyncException).code)
                val remaining = ProcNetSocketProbe.requireSocketsAtMost(
                    remotePort = port,
                    maxCount = baseline,
                    timeoutMs = SOCKET_DROP_WAIT_MS,
                ).sockets.size
                assertTrue("follow-up probe leaked socket(s): $remaining > $baseline", remaining <= baseline)
            } finally {
                runCatching { freshServer.close() }
                runCatching { acceptThread.join(SERVER_JOIN_TIMEOUT_MS) }
            }
        }
    }

    private fun assertCommonCleanupAndOrder(result: PairedOutcome, expectedEvents: List<String>) {
        assertEquals(expectedEvents, result.events)
        assertEquals("socket must remain live until adapter cleanup starts", 1, result.liveAtCleanupStart)
        val dropNs = result.peerDropNs
        assertNotNull("server peer must observe client socket drop", dropNs)
        assertEquals("expected clean client EOF on peer", "EOF", result.peerDropKind)
        assertTrue(
            "expected peer socket drop after adapter cleanup start ($dropNs >= ${result.cleanupStartNs})",
            requireNotNull(dropNs) >= result.cleanupStartNs,
        )
        assertEquals("expected zero leaked sockets after cleanup", 0, result.remainingAfterCleanup)
        assertTrue("expected NOT_CONNECTED after non-success connect", result.postFailureListError is SyncException)
        assertEquals(SyncErrorCode.NOT_CONNECTED, (result.postFailureListError as SyncException).code)
        assertTrue("TOFU trust store must remain untouched", result.trustStoreUntouched)
        assertTrue("expected zero adapter cleanup warnings: $logWarnings", logWarnings.isEmpty())
    }

    @Test(timeout = 30_000)
    fun `cancel only during silent ident delivers CE and drops socket after adapter cleanup`() {
        val result = runPairedAttempt(stage = StallStage.IDENT_READ, cancelOnly = true)

        assertTrue("expected CancellationException, got ${result.failure}", result.failure is CancellationException)
        assertCommonCleanupAndOrder(
            result = result,
            expectedEvents = listOf(
                "stall-ready",
                "job-cancelled",
                "handshake-exited",
                "cleanup-started",
                "cleanup-finished",
                "job-joined",
            ),
        )
    }

    @Test(timeout = 30_000)
    fun `continue during silent ident fails with timeout and drops socket after adapter cleanup`() {
        val result = runPairedAttempt(stage = StallStage.IDENT_READ, cancelOnly = false)

        assertTrue("expected SyncException, got ${result.failure}", result.failure is SyncException)
        val syncFailure = result.failure as SyncException
        assertEquals(SyncErrorCode.TIMEOUT, syncFailure.code)
        assertEquals(SyncOperation.CONNECT, syncFailure.operation)
        assertCommonCleanupAndOrder(
            result = result,
            expectedEvents = listOf(
                "stall-ready",
                "handshake-exited",
                "cleanup-started",
                "cleanup-finished",
                "job-joined",
            ),
        )
    }

    @Test(timeout = 60_000)
    fun `cancel only during post-ident KEX silent delivers CE and drops socket after adapter cleanup`() {
        val result = runPairedAttempt(stage = StallStage.POST_IDENT_KEX, cancelOnly = true)

        assertTrue("expected CancellationException, got ${result.failure}", result.failure is CancellationException)
        assertCommonCleanupAndOrder(
            result = result,
            expectedEvents = listOf(
                "stall-ready",
                "job-cancelled",
                "handshake-exited",
                "cleanup-started",
                "cleanup-finished",
                "job-joined",
            ),
        )
    }

    @Test(timeout = 60_000)
    fun `continue during post-ident KEX silent fails with unknown and drops socket after adapter cleanup`() {
        val result = runPairedAttempt(stage = StallStage.POST_IDENT_KEX, cancelOnly = false)

        assertTrue("expected SyncException, got ${result.failure}", result.failure is SyncException)
        val syncFailure = result.failure as SyncException
        assertEquals(SyncErrorCode.UNKNOWN, syncFailure.code)
        assertEquals(SyncOperation.CONNECT, syncFailure.operation)
        assertCommonCleanupAndOrder(
            result = result,
            expectedEvents = listOf(
                "stall-ready",
                "handshake-exited",
                "cleanup-started",
                "cleanup-finished",
                "job-joined",
            ),
        )
    }
}
