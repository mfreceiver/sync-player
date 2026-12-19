package cn.vectory.syncplayer.sync.sftp

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import net.schmizz.sshj.SSHClient
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService

/**
 * S17 real-loopback contract tests for [SftpFileClient] and sshj 0.41.2 (Ruling Sections 4.2 & 4.3).
 *
 * Precondition / synchronization disclosures:
 * - `v2NoIdentResetRefused` and `v3bPartialIdentResetRefused` use a controlled read-phase barrier
 *   (server reads the client identification line before sending RST) so loopback scheduling never
 *   collides with TCP `Socket.connect()` bare `SocketException`.
 * - `v4aImmediateCloseUnknown` never pre-reads client bytes on the server; instead a test-only
 *   output pass-through wrapper signals a latch once the client writes its identification line,
 *   then the server sends a complete valid identification line and immediately closes.
 * - All other variants (`V1`, `V3a`, `V4b`, `V6`, `V7`, `V8a`, `V8b`, `overlongCompleteIdentUnknown`)
 *   run on the unmodified production [createDefaultSshClient] path.
 */
class SftpHandshakeCloseContractTest {

    private var tempDir: File? = null
    private var tempDirInitialized: Boolean = false
    private lateinit var context: Context
    private var testStartNanos: Long = 0L
    private var reclaimScope: ReclaimExecutorScope? = null

    @Before
    fun setUp() {
        withSanitizedBoundary(variant = "lifecycle", sampleIndex = 0, initialStage = "before-setup") { tracker ->
            testStartNanos = System.nanoTime()
            tempDir = null
            tempDirInitialized = false
            tracker.stage = "before-reclaim-executor"
            reclaimScope = ReclaimExecutorScope()
            tracker.stage = "before-tempdir"
            val createdDir = Files.createTempDirectory("sftp-handshake-contract-").toFile()
            tempDir = createdDir
            tempDirInitialized = true
            tracker.stage = "before-context"
            context = mockk(relaxed = true)
            every { context.filesDir } returns createdDir
            tracker.stage = "before-network-stub"
            stubNetworkOk()
        }
    }

    @After
    fun tearDown() {
        withSanitizedBoundary(variant = "lifecycle", sampleIndex = 0, initialStage = "after-teardown") { tracker ->
            val collector = FailureCollector(tracker)
            closeReclaimScopeInTearDown(collector)
            deleteTempDirInTearDown(collector)
            collector.throwIfAny()
        }
    }

    @Test(timeout = 30_000)
    fun v1NoIdentFinRefused() {
        runContract(
            ContractSpec("V1", iterations = 10, annotationTimeoutSec = 30, expected = SyncErrorCode.CONNECTION_REFUSED),
        ) { socket, ctx ->
            socket.shutdownOutput()
            drainUntilEof(socket, ctx.sampleDeadlineNanos)
            socket.close()
        }
    }

    @Test(timeout = 30_000)
    fun v2NoIdentResetRefused() {
        runContract(
            ContractSpec("V2", iterations = 10, annotationTimeoutSec = 30, expected = SyncErrorCode.CONNECTION_REFUSED),
        ) { socket, ctx ->
            readCompleteClientIdent(socket, ctx.sampleDeadlineNanos)
            socket.setSoLinger(true, 0)
            socket.close()
        }
    }

    @Test(timeout = 30_000)
    fun v3aPartialIdentFinRefused() {
        runContract(
            ContractSpec(
                id = "V3a",
                iterations = 10,
                annotationTimeoutSec = 30,
                expected = SyncErrorCode.CONNECTION_REFUSED,
            ),
        ) { socket, ctx ->
            writeAscii(socket, PARTIAL_IDENT)
            socket.shutdownOutput()
            drainUntilEof(socket, ctx.sampleDeadlineNanos)
            socket.close()
        }
    }

    @Test(timeout = 30_000)
    fun v3bPartialIdentResetRefused() {
        runContract(
            ContractSpec(
                id = "V3b",
                iterations = 10,
                annotationTimeoutSec = 30,
                expected = SyncErrorCode.CONNECTION_REFUSED,
            ),
        ) { socket, ctx ->
            writeAscii(socket, PARTIAL_IDENT)
            readCompleteClientIdent(socket, ctx.sampleDeadlineNanos)
            socket.setSoLinger(true, 0)
            socket.close()
        }
    }

    @Test(timeout = 60_000)
    fun v4aImmediateCloseUnknown() {
        runContract(
            ContractSpec(
                id = "V4a",
                iterations = 30,
                annotationTimeoutSec = 60,
                expected = SyncErrorCode.UNKNOWN,
                expectParsedServerVersion = true,
                useClientWriteLatch = true,
            ),
        ) { socket, ctx ->
            ctx.awaitWriteLatch()
            writeAscii(socket, VALID_SERVER_IDENT)
            socket.close()
        }
    }

    @Test(timeout = 60_000)
    fun v4bImmediateFinDrainedUnknown() {
        runContract(
            ContractSpec(
                id = "V4b",
                iterations = 30,
                annotationTimeoutSec = 60,
                expected = SyncErrorCode.UNKNOWN,
                expectParsedServerVersion = true,
            ),
        ) { socket, ctx ->
            writeAscii(socket, VALID_SERVER_IDENT)
            socket.shutdownOutput()
            drainUntilEof(socket, ctx.sampleDeadlineNanos)
            socket.close()
        }
    }

    @Test(timeout = 60_000)
    fun v7ExchangedIdentResetUnknown() {
        runContract(
            ContractSpec(
                id = "V7",
                iterations = 30,
                annotationTimeoutSec = 60,
                expected = SyncErrorCode.UNKNOWN,
                expectParsedServerVersion = true,
            ),
        ) { socket, ctx ->
            writeAscii(socket, VALID_SERVER_IDENT)
            readCompleteClientIdent(socket, ctx.sampleDeadlineNanos)
            socket.setSoLinger(true, 0)
            socket.close()
        }
    }

    @Test(timeout = 30_000)
    fun v6ExchangedIdentFinUnknown() {
        runContract(
            ContractSpec(
                id = "V6",
                iterations = 5,
                annotationTimeoutSec = 30,
                expected = SyncErrorCode.UNKNOWN,
                expectParsedServerVersion = true,
            ),
        ) { socket, ctx ->
            writeAscii(socket, VALID_SERVER_IDENT)
            readCompleteClientIdent(socket, ctx.sampleDeadlineNanos)
            socket.shutdownOutput()
            drainUntilEof(socket, ctx.sampleDeadlineNanos)
            socket.close()
        }
    }

    @Test(timeout = 30_000)
    fun v8aKexFinUnknown() {
        runContract(
            ContractSpec(
                id = "V8a",
                iterations = 5,
                annotationTimeoutSec = 30,
                expected = SyncErrorCode.UNKNOWN,
                expectParsedServerVersion = true,
            ),
        ) { socket, ctx ->
            writeAscii(socket, VALID_SERVER_IDENT)
            readCompleteClientIdent(socket, ctx.sampleDeadlineNanos)
            assertKexInitReceived(socket, ctx.sampleDeadlineNanos)
            socket.shutdownOutput()
            drainUntilEof(socket, ctx.sampleDeadlineNanos)
            socket.close()
        }
    }

    @Test(timeout = 30_000)
    fun v8bKexResetUnknown() {
        runContract(
            ContractSpec(
                id = "V8b",
                iterations = 5,
                annotationTimeoutSec = 30,
                expected = SyncErrorCode.UNKNOWN,
                expectParsedServerVersion = true,
            ),
        ) { socket, ctx ->
            writeAscii(socket, VALID_SERVER_IDENT)
            readCompleteClientIdent(socket, ctx.sampleDeadlineNanos)
            assertKexInitReceived(socket, ctx.sampleDeadlineNanos)
            socket.setSoLinger(true, 0)
            socket.close()
        }
    }

    @Test(timeout = 30_000)
    fun overlongCompleteIdentUnknown() {
        val overlong = "SSH-2.0-${"A".repeat(260)}\r\n"
        withSanitizedBoundary("OverlongIdent", 0, "fixture-setup") { tracker ->
            assertIntEquals(270, overlong.length, tracker, "fixture-setup", "overlong-ident-length")
        }
        runContract(
            ContractSpec(
                id = "OverlongIdent",
                iterations = 5,
                annotationTimeoutSec = 30,
                expected = SyncErrorCode.UNKNOWN,
                expectPreIdentSioobe = true,
            ),
        ) { socket, ctx ->
            writeAscii(socket, overlong)
            socket.shutdownOutput()
            drainUntilEof(socket, ctx.sampleDeadlineNanos)
            socket.close()
        }
    }

    @Test(timeout = 30_000)
    fun sshjServerVersionContract() {
        val overlong = "SSH-2.0-${"A".repeat(260)}\r\n"
        val cases = listOf(
            VersionProbeCase("zero-byte-fin", payload = null, expected = ProbeExpectation.SIOOBE),
            VersionProbeCase("partial-fin", payload = PARTIAL_IDENT, expected = ProbeExpectation.SIOOBE),
            VersionProbeCase("overlong-crlf", payload = overlong, expected = ProbeExpectation.SIOOBE),
            VersionProbeCase("regular-2.0", payload = VALID_SERVER_IDENT, expected = ProbeExpectation.NON_EMPTY),
            VersionProbeCase(
                name = "regular-1.99",
                payload = "SSH-1.99-OpenSSH_3.9\r\n",
                expected = ProbeExpectation.NON_EMPTY,
            ),
            VersionProbeCase("prefix-only-2.0", payload = "SSH-2.0-\r\n", expected = ProbeExpectation.EMPTY_STRING),
        )
        val methodDeadline = methodDeadlineNanos(annotationTimeoutSec = 30)
        val reclaimExecutor = requireReclaimExecutor()
        cases.forEachIndexed { index, case ->
            runSingleRawProbe(case, index, methodDeadline, reclaimExecutor)
        }
    }

    @Test(timeout = 10_000)
    fun eofObserverPassesThrough() {
        val methodDeadline = methodDeadlineNanos(annotationTimeoutSec = 10)
        val reclaimExecutor = requireReclaimExecutor()
        verifyInputStreamPassThrough()
        verifySocketIsolationAndFactory(methodDeadline, reclaimExecutor)
        verifyHostPortFactoryOverload(methodDeadline, reclaimExecutor)
        verifyDefaultConstructorConnectPath(context, methodDeadline, reclaimExecutor)
    }

    private fun closeReclaimScopeInTearDown(collector: FailureCollector) {
        val scope = reclaimScope
        reclaimScope = null
        if (scope == null) return
        val terminated = try {
            scope.close()
        } catch (t: Throwable) {
            collector.recordThrowable("after-reclaim-executor", t, detailOverride = "reclaim-executor-close-failed")
            true
        }
        if (!terminated) {
            collector.recordEntry(
                stage = "after-reclaim-executor",
                exceptionClass = AssertionError::class.java.name,
                detail = "unterminated-reclaim-executor",
            )
        }
    }

    private fun deleteTempDirInTearDown(collector: FailureCollector) {
        if (!tempDirInitialized) return
        val dir = tempDir
        tempDir = null
        tempDirInitialized = false
        if (dir == null) return
        val deleted = try {
            dir.deleteRecursively()
        } catch (t: Throwable) {
            collector.recordThrowable("after-tempdir-delete", t, detailOverride = "tempdir-delete-failed")
            true
        }
        if (!deleted) {
            collector.recordEntry(
                stage = "after-tempdir-delete",
                exceptionClass = AssertionError::class.java.name,
                detail = "tempdir-delete-returned-false(exists=${dir.exists()})",
            )
        }
    }

    private fun requireReclaimExecutor(): ExecutorService =
        reclaimScope?.executor ?: withSanitizedBoundary("lifecycle", 0, "reclaim-executor-check") { tracker ->
            failSanitized(tracker, IllegalStateException::class.java.name, detail = "reclaim-executor-uninitialized")
        }

    private fun methodDeadlineNanos(annotationTimeoutSec: Int): Long =
        testStartNanos + effectiveMethodBudgetNanos(annotationTimeoutSec)

    private fun runContract(
        spec: ContractSpec,
        serverHandler: (Socket, SampleServerContext) -> Unit,
    ) {
        val methodDeadline = methodDeadlineNanos(spec.annotationTimeoutSec)
        val reclaimExecutor = requireReclaimExecutor()
        for (index in 0 until spec.iterations) {
            runSingleContractSample(spec, index, methodDeadline, reclaimExecutor, serverHandler)
        }
    }

    private fun runSingleContractSample(
        spec: ContractSpec,
        index: Int,
        methodDeadlineNanos: Long,
        reclaimExecutor: ExecutorService,
        serverHandler: (Socket, SampleServerContext) -> Unit,
    ) {
        val tracker = StageTracker(spec.id, index).apply { beginSample(index, spec.id) }
        val sampleDeadline = sampleDeadlineNanos(methodDeadlineNanos)
        val registry = ActiveReclaimRegistry()
        var executors: SampleExecutors? = null
        var server: ServerSocket? = null
        var completedNormally = false
        var primaryFailure: Throwable? = null
        try {
            checkBudgetRemaining(methodDeadlineNanos, tracker, "sample-start")
            executors = createSampleExecutorsSanitized(spec.id, tracker)
            executors.registerWith(registry)
            val boundServer = createLoopbackServer(registry, tracker)
            server = boundServer
            executeContractSampleBody(
                ContractSampleRun(spec, boundServer, executors, registry, sampleDeadline, tracker),
                serverHandler,
            )
            completedNormally = true
        } catch (t: Throwable) {
            primaryFailure = t
        } finally {
            finishSampleLifecycle(
                SampleLifecycleEnd(
                    completedNormally = completedNormally,
                    primaryFailure = primaryFailure,
                    registry = registry,
                    reclaimExecutor = reclaimExecutor,
                    methodDeadlineNanos = methodDeadlineNanos,
                    tracker = tracker,
                ),
            ) { collector ->
                closeNormallyAndRecord(server, "server-close", collector)
                executors?.shutdownNormalAndVerify(methodDeadlineNanos, collector)
            }
        }
    }

    private fun executeContractSampleBody(
        run: ContractSampleRun,
        serverHandler: (Socket, SampleServerContext) -> Unit,
    ) {
        val writeLatch = if (run.spec.useClientWriteLatch) CountDownLatch(1) else null
        val started = startBoundServer(
            LoopbackServerLaunch(
                server = run.server,
                registry = run.registry,
                serverExecutor = run.executors.server,
                sampleDeadlineNanos = run.sampleDeadlineNanos,
                tracker = run.tracker,
                writeLatch = writeLatch,
            ),
            serverHandler,
        )
        val adapter = SftpFileClient(
            context = context,
            sshClientFactory = {
                createTrackedSshClient(writeLatch, run.registry)
            },
        )
        run.registry.registerCleanup { runBlocking { adapter.disconnect() } }

        val clientEnv = BoundedTaskEnv(run.executors.client, run.sampleDeadlineNanos, run.tracker, run.registry)
        val source = loopbackSyncSource(started.port)
        val thrown = runBoundedTask(clientEnv, "client-await") {
            runCatching { runBlocking { adapter.connect(source, "/") } }.exceptionOrNull()
        }
        awaitFutureBounded(started.serverFuture, "server-await", run.sampleDeadlineNanos, run.tracker)
        assertSampleOutcome(
            SampleOutcome(
                spec = run.spec,
                thrown = thrown,
                ssh = run.registry.latestClient(),
                serverCompleted = started.completed.get(),
            ),
            run.tracker,
        )
        runBoundedTask(clientEnv, "adapter-disconnect") {
            runBlocking { adapter.disconnect() }
        }
    }

    private fun createTrackedSshClient(
        writeLatch: CountDownLatch?,
        registry: ActiveReclaimRegistry,
    ): SSHClient = createDefaultSshClient().also { ssh ->
        if (writeLatch != null) {
            ssh.socketFactory = WriteSignalingEofSocketFactory(writeLatch, registry)
        }
        registry.registerClient(ssh)
    }

    private fun assertSampleOutcome(outcome: SampleOutcome, tracker: StageTracker) {
        assertFixturePreconditions(outcome, tracker)
        assertClassificationOutcome(outcome.spec.expected, outcome.thrown, tracker)
    }

    private fun assertFixturePreconditions(outcome: SampleOutcome, tracker: StageTracker) {
        tracker.stage = "fixture-precondition"
        if (!outcome.serverCompleted) {
            failSanitized(tracker, AssertionError::class.java.name, detail = "server-script-incomplete")
        }
        val realSsh = outcome.ssh
            ?: failSanitized(tracker, AssertionError::class.java.name, detail = "ssh-client-not-created")
        if (outcome.spec.expectParsedServerVersion) {
            val versionResult = runCatching { realSsh.transport.serverVersion }
            val versionErr = versionResult.exceptionOrNull()
            if (versionErr != null) {
                failSanitized(tracker, versionErr.javaClass.name, detail = "server-version-not-parsed")
            }
            if (versionResult.getOrNull().isNullOrEmpty()) {
                failSanitized(tracker, AssertionError::class.java.name, detail = "server-version-not-parsed")
            }
        }
        if (outcome.spec.expectPreIdentSioobe) {
            val probeErr = runCatching { realSsh.transport.serverVersion }.exceptionOrNull()
            if (probeErr !is StringIndexOutOfBoundsException) {
                val errClass = probeErr?.javaClass?.name ?: AssertionError::class.java.name
                failSanitized(tracker, errClass, detail = "expected-pre-ident-sioobe")
            }
        }
    }

    private fun stubNetworkOk() {
        val cm = mockk<ConnectivityManager>(relaxed = true)
        val network = mockk<Network>(relaxed = true)
        val caps = mockk<NetworkCapabilities>(relaxed = true)
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        every { cm.activeNetwork } returns network
        every { cm.getNetworkCapabilities(network) } returns caps
        every { caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
    }

    private data class ContractSpec(
        val id: String,
        val iterations: Int,
        val annotationTimeoutSec: Int,
        val expected: SyncErrorCode,
        val expectParsedServerVersion: Boolean = false,
        val expectPreIdentSioobe: Boolean = false,
        val useClientWriteLatch: Boolean = false,
    )

    private data class ContractSampleRun(
        val spec: ContractSpec,
        val server: ServerSocket,
        val executors: SampleExecutors,
        val registry: ActiveReclaimRegistry,
        val sampleDeadlineNanos: Long,
        val tracker: StageTracker,
    )

    private data class SampleOutcome(
        val spec: ContractSpec,
        val thrown: Throwable?,
        val ssh: SSHClient?,
        val serverCompleted: Boolean,
    )
}
