package cn.vectory.syncplayer.sync.sftp

import android.content.Context
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
import net.schmizz.sshj.DefaultSecurityProviderConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.SSHException
import java.io.EOFException
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal enum class ProbeExpectation { SIOOBE, EMPTY_STRING, NON_EMPTY }

internal data class VersionProbeCase(
    val name: String,
    val payload: String?,
    val expected: ProbeExpectation,
)

internal fun isExpectedConnectIoFamily(t: Throwable): Boolean =
    t is SSHException || t is SocketException || t is SocketTimeoutException || t is EOFException

internal fun findForbiddenCause(root: Throwable): Throwable? {
    val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var cur: Throwable? = root
    var depth = 0
    while (cur != null && depth < MAX_CAUSE_CHAIN_DEPTH && visited.add(cur)) {
        if (cur is Error || cur is CancellationException) {
            return cur
        }
        cur = cur.cause
        depth++
    }
    return null
}

internal fun checkExpectedConnectIoException(
    thrown: Throwable?,
    tracker: StageTracker,
    stage: String,
) {
    tracker.stage = stage
    val forbidden = thrown?.let(::findForbiddenCause)
    val detail = when {
        thrown == null -> "raw-sshj-connect-must-fail"
        !isExpectedConnectIoFamily(thrown) -> "unexpected-connect-exception-family"
        forbidden != null -> "forbidden-cause-${forbidden.javaClass.name}"
        else -> null
    }
    if (detail != null) {
        val errClass = thrown?.javaClass?.name ?: AssertionError::class.java.name
        failSanitized(tracker, errClass, detail = detail)
    }
}

internal fun assertCondition(
    condition: Boolean,
    tracker: StageTracker,
    stage: String,
    detail: String,
) {
    tracker.stage = stage
    if (!condition) {
        failSanitized(tracker, AssertionError::class.java.name, detail = detail)
    }
}

internal fun assertIntEquals(
    expected: Int,
    actual: Int,
    tracker: StageTracker,
    stage: String,
    detail: String,
) {
    tracker.stage = stage
    if (expected != actual) {
        failSanitized(tracker, AssertionError::class.java.name, detail = "$detail(expected=$expected,actual=$actual)")
    }
}

internal fun assertBytesEqual(
    expected: ByteArray,
    actual: ByteArray,
    tracker: StageTracker,
    stage: String,
    detail: String,
) {
    tracker.stage = stage
    if (!expected.contentEquals(actual)) {
        val msg = "$detail(expectedLen=${expected.size},actualLen=${actual.size})"
        failSanitized(tracker, AssertionError::class.java.name, detail = msg)
    }
}

internal fun assertClassificationOutcome(
    expected: SyncErrorCode,
    thrown: Throwable?,
    tracker: StageTracker,
) {
    tracker.stage = "classification"
    val forbidden = thrown?.let(::findForbiddenCause)
    val detail = when {
        thrown == null -> "expected-failure-got-success"
        thrown !is SyncException -> "expected-SyncException"
        forbidden != null -> "forbidden-cause-${forbidden.javaClass.name}"
        thrown.code != expected -> "expected-$expected-actual-${thrown.code}"
        thrown.operation != SyncOperation.CONNECT -> "expected-CONNECT-actual-${thrown.operation}"
        thrown.message != null -> "non-null-message"
        thrown.cause == null -> "missing-cause"
        else -> null
    }
    if (detail != null) {
        val errClass = thrown?.javaClass?.name ?: AssertionError::class.java.name
        failSanitized(tracker, errClass, detail = detail)
    }
}

internal fun runSingleRawProbe(
    case: VersionProbeCase,
    index: Int,
    methodDeadlineNanos: Long,
    reclaimExecutor: ExecutorService,
) {
    val tracker = StageTracker("sshj-version-probe/${case.name}", index)
    val sampleDeadline = sampleDeadlineNanos(methodDeadlineNanos)
    val registry = ActiveReclaimRegistry()
    var executors: SampleExecutors? = null
    var server: ServerSocket? = null
    var completedNormally = false
    var primaryFailure: Throwable? = null
    try {
        checkBudgetRemaining(methodDeadlineNanos, tracker, "probe-start")
        val ssh = SSHClient(DefaultSecurityProviderConfig())
        registry.registerClient(ssh)
        assertPreConnectNullVersion(ssh, tracker)

        executors = createSampleExecutorsSanitized("probe-${case.name}", tracker)
        executors.registerWith(registry)
        val boundServer = createLoopbackServer(registry, tracker)
        server = boundServer
        executeRawProbeBody(RawProbeContext(case, ssh, boundServer, executors, registry, sampleDeadline, tracker))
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

internal data class SampleLifecycleEnd(
    val completedNormally: Boolean,
    val primaryFailure: Throwable?,
    val registry: ActiveReclaimRegistry,
    val reclaimExecutor: ExecutorService,
    val methodDeadlineNanos: Long,
    val tracker: StageTracker,
    val extraFinallyCleanup: ((FailureCollector) -> Unit)? = null,
)

internal fun finishSampleLifecycle(
    end: SampleLifecycleEnd,
    normalCleanup: (FailureCollector) -> Unit,
) {
    if (end.completedNormally) {
        val collector = FailureCollector(end.tracker)
        try {
            runRecordedFinallyStep(collector, "normal-cleanup") { normalCleanup(collector) }
        } finally {
            end.extraFinallyCleanup?.let { extra ->
                runRecordedFinallyStep(collector, "extra-finally") { extra(collector) }
            }
        }
        val failureMsg = collector.formatCombinedOrNull()
        if (failureMsg != null) {
            throw AssertionError(failureMsg)
        }
    } else {
        val frozen = end.tracker.freeze()
        val primary = end.primaryFailure ?: AssertionError("missing-primary-failure")
        val extraCollector = FailureCollector(end.tracker)
        var reclaimOutcome: ReclaimOutcome? = null
        var reclaimError: Throwable? = null
        try {
            reclaimOutcome = end.registry.activeReclaim(end.reclaimExecutor, end.methodDeadlineNanos)
        } catch (@Suppress("SwallowedException") t: Throwable) {
            reclaimError = t
        } finally {
            // Disarm scoped probes (e.g. unmockkStatic) after the bounded reclaim attempt;
            // any unterminated items are reported alongside the primary failure.
            end.extraFinallyCleanup?.let { extra ->
                runRecordedFinallyStep(extraCollector, "extra-finally") { extra(extraCollector) }
            }
        }
        val finalMsg = buildFaultReclaimMessage(
            FaultReclaimReport(
                frozen = frozen,
                primaryFailure = primary,
                reclaimOutcome = reclaimOutcome,
                reclaimError = reclaimError,
                extraFinallyMessage = extraCollector.formatCombinedOrNull(),
            ),
        )
        throw AssertionError(finalMsg)
    }
}

private fun runRecordedFinallyStep(
    collector: FailureCollector,
    stage: String,
    step: () -> Unit,
) {
    try {
        step()
    } catch (t: Throwable) {
        collector.recordCleanupFailure(stage, t)
    }
}

private data class RawProbeContext(
    val case: VersionProbeCase,
    val ssh: SSHClient,
    val server: ServerSocket,
    val executors: SampleExecutors,
    val registry: ActiveReclaimRegistry,
    val sampleDeadlineNanos: Long,
    val tracker: StageTracker,
)

private fun executeRawProbeBody(ctx: RawProbeContext) {
    val started = startBoundServer(
        LoopbackServerLaunch(
            server = ctx.server,
            registry = ctx.registry,
            serverExecutor = ctx.executors.server,
            sampleDeadlineNanos = ctx.sampleDeadlineNanos,
            tracker = ctx.tracker,
        ),
    ) { sock, sCtx ->
        ctx.case.payload?.let { writeAscii(sock, it) }
        sock.shutdownOutput()
        drainUntilEof(sock, sCtx.sampleDeadlineNanos)
        sock.close()
    }
    val clientEnv = BoundedTaskEnv(ctx.executors.client, ctx.sampleDeadlineNanos, ctx.tracker, ctx.registry)
    val connectThrown = runBoundedTask(clientEnv, "raw-connect") {
        val stepMs = remainingSocketTimeoutMs(ctx.sampleDeadlineNanos, STEP_TIMEOUT_MS)
        ctx.ssh.setConnectTimeout(stepMs)
        ctx.ssh.setTimeout(stepMs)
        runCatching { ctx.ssh.connect(LOOPBACK_HOST, started.port) }.exceptionOrNull()
    }
    checkExpectedConnectIoException(connectThrown, ctx.tracker, "raw-connect-check")
    assertProbeMatches(ctx.case, ctx.ssh, "probe-before-disconnect", ctx.tracker)
    runBoundedTask(clientEnv, "raw-disconnect") { ctx.ssh.disconnect() }
    assertProbeMatches(ctx.case, ctx.ssh, "probe-after-disconnect", ctx.tracker)
    awaitFutureBounded(started.serverFuture, "server-await", ctx.sampleDeadlineNanos, ctx.tracker)
    assertCondition(started.completed.get(), ctx.tracker, "fixture-precondition", "server-script-incomplete")
}

private fun assertPreConnectNullVersion(ssh: SSHClient, tracker: StageTracker) {
    tracker.stage = "pre-connect"
    val preConnect = runCatching { ssh.transport.serverVersion }
    val preErr = preConnect.exceptionOrNull()
    if (preErr != null) {
        failSanitized(tracker, preErr.javaClass.name, detail = "pre-connect-getter-failed")
    }
    if (preConnect.getOrNull() != null) {
        failSanitized(tracker, AssertionError::class.java.name, detail = "expected-null-pre-connect-version")
    }
}

private fun assertProbeMatches(case: VersionProbeCase, ssh: SSHClient, stage: String, tracker: StageTracker) {
    tracker.stage = stage
    when (case.expected) {
        ProbeExpectation.SIOOBE -> {
            val err = runCatching { ssh.transport.serverVersion }.exceptionOrNull()
            if (err !is StringIndexOutOfBoundsException) {
                val errClass = err?.javaClass?.name ?: AssertionError::class.java.name
                failSanitized(tracker, errClass, detail = "expected-sioobe")
            }
        }
        ProbeExpectation.EMPTY_STRING -> {
            val result = runCatching { ssh.transport.serverVersion }
            val err = result.exceptionOrNull()
            if (err != null) failSanitized(tracker, err.javaClass.name, detail = "expected-empty-version")
            val version = result.getOrNull()
            val detail = when {
                version == null -> "expected-empty-got-null"
                version.isNotEmpty() -> "expected-empty-got-non-empty"
                else -> null
            }
            if (detail != null) failSanitized(tracker, AssertionError::class.java.name, detail = detail)
        }
        ProbeExpectation.NON_EMPTY -> {
            val result = runCatching { ssh.transport.serverVersion }
            val err = result.exceptionOrNull()
            if (err != null) failSanitized(tracker, err.javaClass.name, detail = "expected-non-empty-version")
            if (result.getOrNull().isNullOrEmpty()) {
                failSanitized(tracker, AssertionError::class.java.name, detail = "expected-non-empty-version")
            }
        }
    }
}

internal fun verifyInputStreamPassThrough() {
    withSanitizedBoundary("eof-observer/pass-through", 0, "stream-setup") { tracker ->
        val closed = AtomicBoolean(false)
        val eofHits = AtomicInteger(0)
        val script = buildPassThroughReadScript(tracker)
        val raw = object : InputStream() {
            override fun read(): Int = script.removeFirst()(null, 0, 1)
            override fun read(b: ByteArray, off: Int, len: Int): Int = script.removeFirst()(b, off, len)
            override fun close() {
                closed.set(true)
            }
        }
        val stream = EofObservingInputStream(raw) { eofHits.incrementAndGet() }
        assertPassThroughReadSequence(stream, eofHits, closed, tracker)
    }
}

private fun buildPassThroughReadScript(tracker: StageTracker): ArrayDeque<(ByteArray?, Int, Int) -> Int> =
    ArrayDeque(
        listOf(
            { _, _, _ -> 'A'.code },
            { b, off, _ ->
                val target = b ?: failSanitized(tracker, AssertionError::class.java.name, detail = "null-buffer")
                target[off] = 'B'.code.toByte()
                target[off + 1] = 'C'.code.toByte()
                2
            },
            { _, _, len ->
                assertIntEquals(0, len, tracker, "stream-read-zero", "zero-len-arg")
                0
            },
            { b, off, len ->
                assertIntEquals(2, len, tracker, "stream-read-chunk2", "chunk2-len-arg")
                val target = b ?: failSanitized(tracker, AssertionError::class.java.name, detail = "null-buffer")
                target[off] = 'D'.code.toByte()
                target[off + 1] = 'E'.code.toByte()
                2
            },
            { _, _, _ -> throw IOException("transient read error") },
            { _, _, _ -> -1 },
            { _, _, _ -> -1 },
        ),
    )

private fun assertPassThroughReadSequence(
    stream: EofObservingInputStream,
    eofHits: AtomicInteger,
    closed: AtomicBoolean,
    tracker: StageTracker,
) {
    assertIntEquals('A'.code, stream.read(), tracker, "stream-read-single", "single-byte-mismatch")
    assertIntEquals(0, eofHits.get(), tracker, "stream-read-single", "premature-eof")

    val buf = ByteArray(4)
    assertIntEquals(2, stream.read(buf, 0, 4), tracker, "stream-read-chunk1", "chunk1-count")
    assertBytesEqual(
        byteArrayOf('B'.code.toByte(), 'C'.code.toByte()),
        buf.copyOfRange(0, 2),
        tracker,
        "stream-read-chunk1",
        "chunk1-bytes",
    )
    assertIntEquals(0, eofHits.get(), tracker, "stream-read-chunk1", "premature-eof")

    assertIntEquals(0, stream.read(buf, 0, 0), tracker, "stream-read-zero", "zero-read-result")
    assertIntEquals(0, eofHits.get(), tracker, "stream-read-zero", "zero-read-eof")

    assertIntEquals(2, stream.read(buf, 2, 2), tracker, "stream-read-chunk2", "chunk2-count")
    assertBytesEqual(
        byteArrayOf('D'.code.toByte(), 'E'.code.toByte()),
        buf.copyOfRange(2, 4),
        tracker,
        "stream-read-chunk2",
        "chunk2-bytes",
    )
    assertIntEquals(0, eofHits.get(), tracker, "stream-read-chunk2", "premature-eof")

    tracker.stage = "stream-read-ioerror"
    val readErr = runCatching { stream.read(buf, 0, 2) }.exceptionOrNull()
    assertCondition(readErr is IOException, tracker, "stream-read-ioerror", "expected-io-exception")
    assertIntEquals(0, eofHits.get(), tracker, "stream-read-ioerror", "ioerror-must-not-mark-eof")

    assertIntEquals(-1, stream.read(buf, 0, 2), tracker, "stream-read-eof", "expected-array-eof")
    assertIntEquals(1, eofHits.get(), tracker, "stream-read-eof", "expected-first-eof-hit")
    assertIntEquals(-1, stream.read(), tracker, "stream-read-eof", "expected-single-eof")
    assertIntEquals(2, eofHits.get(), tracker, "stream-read-eof", "expected-second-eof-hit")

    assertCondition(!closed.get(), tracker, "stream-close", "closed-before-close")
    stream.close()
    assertCondition(closed.get(), tracker, "stream-close", "delegate-not-closed")
}

internal fun verifySocketIsolationAndFactory(
    methodDeadlineNanos: Long,
    reclaimExecutor: ExecutorService,
) {
    val tracker = StageTracker("eof-observer/socket-isolation", 0)
    val registry = ActiveReclaimRegistry()
    var executors: SampleExecutors? = null
    var server: ServerSocket? = null
    val s1Ref = AtomicReference<EofTrackingSocket?>(null)
    val s2Ref = AtomicReference<EofTrackingSocket?>(null)
    val peersRef = AtomicReference<Pair<Socket, Socket>?>(null)
    var completedNormally = false
    var primaryFailure: Throwable? = null
    try {
        checkBudgetRemaining(methodDeadlineNanos, tracker, "isolation-start")
        val factory = obtainDefaultEofSocketFactory(registry, tracker)
        executors = createSampleExecutorsSanitized("eof-isolation", tracker)
        executors.registerWith(registry)
        val boundServer = createLoopbackServer(registry, tracker)
        server = boundServer
        val handles = IsolationHandles(factory, boundServer, executors, registry, methodDeadlineNanos, tracker)
        runSocketIsolationBody(handles, s1Ref, s2Ref, peersRef)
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
            val peers = peersRef.get()
            closeNormallyAndRecord(peers?.first, "socket-cleanup-peer1", collector)
            closeNormallyAndRecord(peers?.second, "socket-cleanup-peer2", collector)
            closeNormallyAndRecord(s1Ref.get(), "socket-cleanup-s1", collector)
            closeNormallyAndRecord(s2Ref.get(), "socket-cleanup-s2", collector)
            closeNormallyAndRecord(server, "socket-cleanup-server", collector)
            executors?.shutdownNormalAndVerify(methodDeadlineNanos, collector)
        }
    }
}

private data class IsolationHandles(
    val factory: EofTrackingSocketFactory,
    val server: ServerSocket,
    val executors: SampleExecutors,
    val registry: ActiveReclaimRegistry,
    val methodDeadlineNanos: Long,
    val tracker: StageTracker,
)

private fun obtainDefaultEofSocketFactory(
    registry: ActiveReclaimRegistry,
    tracker: StageTracker,
): EofTrackingSocketFactory {
    tracker.stage = "factory-type-check"
    val defaultClient = createDefaultSshClient()
    registry.registerClient(defaultClient)
    val factory = defaultClient.socketFactory as? EofTrackingSocketFactory
        ?: failSanitized(tracker, AssertionError::class.java.name, detail = "default-client-not-eof-factory")
    return factory
}

private fun runSocketIsolationBody(
    h: IsolationHandles,
    s1Ref: AtomicReference<EofTrackingSocket?>,
    s2Ref: AtomicReference<EofTrackingSocket?>,
    peersRef: AtomicReference<Pair<Socket, Socket>?>,
) {
    val serverReady = CountDownLatch(1)
    val serverFuture = submitTwoAcceptServer(h, serverReady, peersRef)
    awaitLatchBounded(serverReady, h.methodDeadlineNanos, h.tracker, "server-ready", ISOLATION_STEP_TIMEOUT_MS)

    val clientEnv = BoundedTaskEnv(h.executors.client, h.methodDeadlineNanos, h.tracker, h.registry)
    val serverEnv = BoundedTaskEnv(
        executor = h.executors.server,
        deadlineNanos = h.methodDeadlineNanos,
        tracker = h.tracker,
        registry = h.registry,
        trackAsClient = false,
    )

    val s1 = connectNoArgTrackingSocket(h.factory, h.server.localPort, clientEnv, "connect-s1")
    s1Ref.set(s1)
    val s2 = connectNoArgTrackingSocket(h.factory, h.server.localPort, clientEnv, "connect-s2")
    s2Ref.set(s2)

    awaitFutureBounded(serverFuture, "server-accept-await", h.methodDeadlineNanos, h.tracker, ISOLATION_STEP_TIMEOUT_MS)
    val peers = peersRef.get()
        ?: failSanitized(h.tracker, AssertionError::class.java.name, detail = "accepted-pair-missing")
    assertIsolatedSocketStreams(s1, s2, peers.first, clientEnv, serverEnv)
}

private fun submitTwoAcceptServer(
    h: IsolationHandles,
    serverReady: CountDownLatch,
    peersRef: AtomicReference<Pair<Socket, Socket>?>,
): Future<Unit> {
    checkBudgetRemaining(h.methodDeadlineNanos, h.tracker, "server-submit")
    val future = try {
        h.executors.server.submit(
            Callable {
                try {
                    h.server.soTimeout = remainingSocketTimeoutMs(h.methodDeadlineNanos, ISOLATION_STEP_TIMEOUT_MS)
                } finally {
                    serverReady.countDown()
                }
                val a1 = h.server.accept()
                h.registry.registerHandle(a1)
                h.server.soTimeout = remainingSocketTimeoutMs(h.methodDeadlineNanos, ISOLATION_STEP_TIMEOUT_MS)
                val a2 = h.server.accept()
                h.registry.registerHandle(a2)
                peersRef.set(a1 to a2)
            },
        )
    } catch (e: RejectedExecutionException) {
        failSanitized(h.tracker, e.javaClass.name, detail = "server-executor-rejected")
    }
    h.registry.registerServerFuture(future)
    return future
}

private fun connectNoArgTrackingSocket(
    factory: EofTrackingSocketFactory,
    port: Int,
    env: BoundedTaskEnv,
    stage: String,
): EofTrackingSocket = runBoundedTask(env, stage, capMs = ISOLATION_STEP_TIMEOUT_MS) {
    val raw = factory.createSocket()
    env.registry.registerHandle(raw)
    val tracked = raw as? EofTrackingSocket
        ?: throw FixtureStepException("unexpected-socket-type")
    val timeoutMs = remainingSocketTimeoutMs(env.deadlineNanos, ISOLATION_STEP_TIMEOUT_MS)
    tracked.connect(InetSocketAddress(LOOPBACK_HOST, port), timeoutMs)
    tracked
}

private fun assertIsolatedSocketStreams(
    s1: EofTrackingSocket,
    s2: EofTrackingSocket,
    peer1: Socket,
    clientEnv: BoundedTaskEnv,
    serverEnv: BoundedTaskEnv,
) {
    val tracker = clientEnv.tracker
    tracker.stage = "socket-stream-assert"
    val in1 = s1.getInputStream()
    assertCondition(in1 is EofObservingInputStream, tracker, "socket-stream-assert", "input-not-eof-observing")
    assertCondition(in1 === s1.getInputStream(), tracker, "socket-stream-assert", "input-not-cached")
    assertCondition(
        s1.getOutputStream() !is FilterOutputStream,
        tracker,
        "socket-stream-assert",
        "output-must-remain-unwrapped",
    )
    runBoundedTask(serverEnv, "peer1-shutdown-output", capMs = ISOLATION_STEP_TIMEOUT_MS) {
        peer1.shutdownOutput()
    }
    val readByte = runBoundedTask(clientEnv, "s1-read-eof", capMs = ISOLATION_STEP_TIMEOUT_MS) {
        s1.soTimeout = remainingSocketTimeoutMs(clientEnv.deadlineNanos, ISOLATION_STEP_TIMEOUT_MS)
        in1.read()
    }
    assertIntEquals(-1, readByte, tracker, "socket-stream-assert", "s1-expected-eof")
    assertCondition(s1.sawEof, tracker, "socket-stream-assert", "s1-must-record-eof")
    assertCondition(!s2.sawEof, tracker, "socket-stream-assert", "s2-must-stay-isolated")
}

internal fun verifyHostPortFactoryOverload(
    methodDeadlineNanos: Long,
    reclaimExecutor: ExecutorService,
) {
    val tracker = StageTracker("eof-observer/factory-host-port", 0)
    val registry = ActiveReclaimRegistry()
    var executors: SampleExecutors? = null
    var server: ServerSocket? = null
    val socketRef = AtomicReference<EofTrackingSocket?>(null)
    var completedNormally = false
    var primaryFailure: Throwable? = null
    try {
        checkBudgetRemaining(methodDeadlineNanos, tracker, "host-port-start")
        executors = createSampleExecutorsSanitized("eof-host-port", tracker)
        executors.registerWith(registry)
        val boundServer = createLoopbackServer(registry, tracker)
        server = boundServer
        val started = startBoundServer(
            LoopbackServerLaunch(boundServer, registry, executors.server, methodDeadlineNanos, tracker),
        ) { sock, _ ->
            sock.shutdownOutput()
            sock.close()
        }
        val clientEnv = BoundedTaskEnv(executors.client, methodDeadlineNanos, tracker, registry)
        val socket = connectHostPortTrackingSocket(started.port, clientEnv)
        socketRef.set(socket)
        awaitFutureBounded(
            future = started.serverFuture,
            stage = "server-await",
            deadlineNanos = methodDeadlineNanos,
            tracker = tracker,
            capMs = ISOLATION_STEP_TIMEOUT_MS,
        )
        assertCondition(started.completed.get(), tracker, "fixture-precondition", "server-script-incomplete")
        assertHostPortSocketEof(socket, clientEnv)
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
            closeNormallyAndRecord(socketRef.get(), "host-port-cleanup-socket", collector)
            closeNormallyAndRecord(server, "host-port-cleanup-server", collector)
            executors?.shutdownNormalAndVerify(methodDeadlineNanos, collector)
        }
    }
}

private fun connectHostPortTrackingSocket(port: Int, env: BoundedTaskEnv): EofTrackingSocket =
    runBoundedTask(env, "factory-host-port-connect", capMs = ISOLATION_STEP_TIMEOUT_MS) {
        val factory = EofTrackingSocketFactory()
        val created = factory.createSocket(LOOPBACK_HOST, port)
        env.registry.registerHandle(created)
        created as? EofTrackingSocket ?: throw FixtureStepException("unexpected-socket-type")
    }

private fun assertHostPortSocketEof(socket: EofTrackingSocket, clientEnv: BoundedTaskEnv) {
    val tracker = clientEnv.tracker
    tracker.stage = "factory-host-port-assert"
    val input = socket.getInputStream()
    assertCondition(input is EofObservingInputStream, tracker, "factory-host-port-assert", "input-not-observing")
    val readByte = runBoundedTask(clientEnv, "factory-host-port-read", capMs = ISOLATION_STEP_TIMEOUT_MS) {
        socket.soTimeout = remainingSocketTimeoutMs(clientEnv.deadlineNanos, ISOLATION_STEP_TIMEOUT_MS)
        input.read()
    }
    assertIntEquals(-1, readByte, tracker, "factory-host-port-assert", "expected-eof")
    assertCondition(socket.sawEof, tracker, "factory-host-port-assert", "saw-eof-not-set")
}

internal fun verifyDefaultConstructorConnectPath(
    context: Context,
    methodDeadlineNanos: Long,
    reclaimExecutor: ExecutorService,
) {
    val tracker = StageTracker("eof-observer/default-ctor", 0)
    val registry = ActiveReclaimRegistry()
    var executors: SampleExecutors? = null
    var server: ServerSocket? = null
    val staticMockArmed = AtomicBoolean(false)
    var completedNormally = false
    var primaryFailure: Throwable? = null
    try {
        checkBudgetRemaining(methodDeadlineNanos, tracker, "default-ctor-start")
        executors = createSampleExecutorsSanitized("default-ctor", tracker)
        executors.registerWith(registry)
        val boundServer = createLoopbackServer(registry, tracker)
        server = boundServer
        val started = startBoundServer(
            LoopbackServerLaunch(boundServer, registry, executors.server, methodDeadlineNanos, tracker),
        ) { sock, sCtx ->
            sock.shutdownOutput()
            drainUntilEof(sock, sCtx.sampleDeadlineNanos)
            sock.close()
        }
        val capturedClients = AtomicInteger(0)
        armDefaultClientProbe(registry, capturedClients, staticMockArmed, tracker)
        val exercise = DefaultCtorExercise(context, started, executors, registry, methodDeadlineNanos, capturedClients)
        executeDefaultConstructorPath(exercise, tracker)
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
                extraFinallyCleanup = { collector ->
                    disarmDefaultClientProbe(staticMockArmed, collector)
                },
            ),
        ) { collector ->
            closeNormallyAndRecord(server, "server-close", collector)
            executors?.shutdownNormalAndVerify(methodDeadlineNanos, collector)
        }
    }
}

private data class DefaultCtorExercise(
    val context: Context,
    val started: StartedLoopbackServer,
    val executors: SampleExecutors,
    val registry: ActiveReclaimRegistry,
    val methodDeadlineNanos: Long,
    val capturedClients: AtomicInteger,
)

private fun executeDefaultConstructorPath(exercise: DefaultCtorExercise, tracker: StageTracker) {
    val defaultAdapter = SftpFileClient(exercise.context)
    exercise.registry.registerCleanup { runBlocking { defaultAdapter.disconnect() } }
    val clientEnv = BoundedTaskEnv(exercise.executors.client, exercise.methodDeadlineNanos, tracker, exercise.registry)
    val source = loopbackSyncSource(exercise.started.port)
    val thrown = runBoundedTask(clientEnv, "default-ctor-connect", capMs = ISOLATION_STEP_TIMEOUT_MS) {
        runCatching { runBlocking { defaultAdapter.connect(source, "/") } }.exceptionOrNull()
    }
    awaitFutureBounded(
        future = exercise.started.serverFuture,
        stage = "server-await",
        deadlineNanos = exercise.methodDeadlineNanos,
        tracker = tracker,
        capMs = ISOLATION_STEP_TIMEOUT_MS,
    )
    assertCondition(exercise.started.completed.get(), tracker, "fixture-precondition", "server-script-incomplete")
    assertCondition(
        exercise.capturedClients.get() >= 1 && exercise.registry.latestClient() != null,
        tracker,
        "fixture-precondition",
        "default-ssh-client-not-registered",
    )
    assertClassificationOutcome(SyncErrorCode.CONNECTION_REFUSED, thrown, tracker)
    runBoundedTask(clientEnv, "default-ctor-disconnect", capMs = ISOLATION_STEP_TIMEOUT_MS) {
        runBlocking { defaultAdapter.disconnect() }
    }
}

private fun armDefaultClientProbe(
    registry: ActiveReclaimRegistry,
    capturedClients: AtomicInteger,
    staticMockArmed: AtomicBoolean,
    tracker: StageTracker,
) {
    tracker.stage = "default-ctor-probe-arm"
    mockkStatic(::createDefaultSshClient)
    staticMockArmed.set(true)
    every { createDefaultSshClient() } answers {
        val realClient = callOriginal()
        capturedClients.incrementAndGet()
        registry.registerClient(realClient)
        realClient
    }
}

private fun disarmDefaultClientProbe(
    staticMockArmed: AtomicBoolean,
    collector: FailureCollector,
) {
    if (!staticMockArmed.compareAndSet(true, false)) return
    try {
        unmockkStatic(::createDefaultSshClient)
    } catch (t: Throwable) {
        collector.recordCleanupFailure("default-ctor-probe-disarm", t, detail = "unmockk-static-failed")
    }
}

internal fun loopbackSyncSource(port: Int) = SyncSource(
    name = "loopback-s17",
    protocol = SyncProtocol.SFTP,
    host = LOOPBACK_HOST,
    port = port,
    username = "u",
    password = "p",
)
