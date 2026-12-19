package cn.vectory.syncplayer.sync.smb

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkStatic
import io.mockk.verify
import jcifs.CIFSException
import jcifs.DialectVersion
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.NtStatus
import jcifs.smb.SmbAuthException
import jcifs.smb.SmbException
import jcifs.smb.SmbFile
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.ConnectException
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * R10：[SmbFileClient.connect] 失败时释放本次新建、尚未发布的 CIFS context。
 *
 * connect() 每次新建并认证一个 CIFS context，只在握手全部成功后才发布到字段。context 构造时注册了
 * shutdown hook 并强引用凭据对象，不 `close()` 就一直留在 JVM 里。本类经 [SmbContextFactory] 记下
 * 「本次新建的 context」，逐路径断言它被 `close()` **恰好一次**、之后的 `disconnect()` 不会再关一次，
 * 以及释放自身失败或抛错时最终传播的是哪一个异常对象。
 *
 * 只断言异常类型、枚举、对象身份与调用次数，不断言文案。
 */
class SmbConnectContextReleaseTest {

    private val context = mockk<Context>(relaxed = true)
    private val factory = mockk<SmbFileFactory>()
    private val recorder = RecordingContextFactory()
    private val client = SmbFileClient(
        context, smbFileFactory = factory, smbContextFactory = recorder
    )

    /**
     * 不分发的调度器：握手块就地执行，逃出异常不经协程栈恢复复制，可以断言实例身份
     * （与 SftpConnectCleanupTest 同一做法）。
     */
    private val inlineClient = SmbFileClient(
        context,
        smbFileFactory = factory,
        smbContextFactory = recorder,
        ioDispatcher = UnconfinedTestDispatcher()
    )

    private val warnings = mutableListOf<String>()

    private val source = SyncSource(
        name = "s",
        protocol = SyncProtocol.SMB,
        host = "host",
        port = 445,
        username = "u",
        password = "p"
    )

    private class ProbeError : Error()

    /** Thrown by `close()` itself: not an `Exception`, so no catch in connect() handles it. */
    private class ReleaseError : Error()

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.w(any<String>(), any<String>()) } answers {
            warnings.add(secondArg())
            0
        }
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
    }

    /** Hands out a distinct mock context per call and remembers them in creation order. */
    private class RecordingContextFactory : SmbContextFactory {
        val created = mutableListOf<jcifs.CIFSContext>()

        /** The factory fails before handing back a context (nothing exists to release). */
        var createFailure: Throwable? = null

        /** `close()` of every context handed out from now on throws this. */
        var closeFailure: Throwable? = null

        /** Called every time a handed-out context is closed (records when and where it happened). */
        var onClose: (() -> Unit)? = null

        override fun create(
            properties: Properties,
            credentials: NtlmPasswordAuthenticator
        ): jcifs.CIFSContext {
            createFailure?.let { throw it }
            val ctx = mockk<jcifs.CIFSContext>(relaxed = true)
            closeFailure?.let { every { ctx.close() } throws it }
            onClose?.let { hook -> every { ctx.close() } answers { hook(); true } }
            created += ctx
            return ctx
        }
    }

    /**
     * Delegates to [delegate] and reports whether a task dispatched through it is running right now —
     * proof that a call happened on the injected ioDispatcher, not inline in the caller coroutine.
     */
    private class TrackingDispatcher(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
        private var runningTasks = 0

        val isRunningTask: Boolean get() = runningTasks > 0

        override fun isDispatchNeeded(context: CoroutineContext): Boolean = delegate.isDispatchNeeded(context)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            delegate.dispatch(
                context,
                Runnable {
                    runningTasks++
                    try {
                        block.run()
                    } finally {
                        runningTasks--
                    }
                }
            )
        }
    }

    private fun stubNetworkOk() {
        val cm = mockk<ConnectivityManager>()
        val network = mockk<android.net.Network>()
        val caps = mockk<NetworkCapabilities>()
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        every { cm.activeNetwork } returns network
        every { cm.getNetworkCapabilities(network) } returns caps
        every { caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
    }

    private fun stubNetworkOffline() {
        val cm = mockk<ConnectivityManager>()
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        every { cm.activeNetwork } returns null
        // checkNetworkAvailable queries the capabilities before it checks the network for null.
        every { cm.getNetworkCapabilities(null) } returns null
    }

    private fun newSmbAuthException(ntStatus: Int = NtStatus.NT_STATUS_LOGON_FAILURE): SmbAuthException {
        val ctor = SmbAuthException::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType)
        ctor.isAccessible = true
        return ctor.newInstance(ntStatus)
    }

    private fun probeRoot(connect: () -> Unit = {}): SmbFile {
        val file = mockk<SmbFile>()
        every { file.connect() } answers { connect() }
        every { factory.create("smb://host/", any()) } returns file
        return file
    }

    private fun probeRootThrowing(failure: Throwable): SmbFile {
        val file = mockk<SmbFile>()
        every { file.connect() } throws failure
        every { factory.create("smb://host/", any()) } returns file
        return file
    }

    private fun probeShareFile(url: String, exists: () -> Boolean): SmbFile {
        val file = mockk<SmbFile>()
        every { file.exists() } answers { exists() }
        every { factory.create(url, any()) } returns file
        return file
    }

    private fun newContext(index: Int = 0): jcifs.CIFSContext {
        assertEquals("one context per connect attempt", index + 1, recorder.created.size)
        return recorder.created[index]
    }

    private fun connectOutcome(remotePath: String = "/"): Throwable? =
        runBlocking { runCatching { client.connect(source, remotePath) }.exceptionOrNull() }

    private fun inlineOutcome(remotePath: String = "/"): Throwable? =
        runBlocking { runCatching { inlineClient.connect(source, remotePath) }.exceptionOrNull() }

    private fun testConnectionOutcome(): Throwable? =
        runBlocking { runCatching { client.testConnection(source, "/") }.exceptionOrNull() }

    private fun connectSuccessfully() = runBlocking { client.connect(source, "/") }

    private fun disconnectClient(target: SmbFileClient = client) = runBlocking { target.disconnect() }

    /** The context reached the probe, was released exactly once, and a later disconnect() adds nothing. */
    private fun assertReleasedOnce(ctx: jcifs.CIFSContext, probeUrl: String, target: SmbFileClient = client) {
        verify(exactly = 1) { factory.create(probeUrl, ctx) }
        verify(exactly = 1) { ctx.close() }
        disconnectClient(target)
        verify(exactly = 1) { ctx.close() }
    }

    /** The probe's own PATH_NOT_FOUND came out untouched: neither wrapped nor replaced by the release failure. */
    private fun assertPathNotChanged(thrown: Throwable?) {
        val failure = thrown as SyncException
        assertEquals(SyncErrorCode.PATH_NOT_FOUND, failure.code)
        assertEquals(SyncOperation.CONNECT, failure.operation)
        assertNull(failure.cause)
        assertTrue(failure.suppressed.isEmpty())
    }

    private fun cleanupWarnings(): List<String> = warnings.filter { it.startsWith(CLEANUP_LABEL) }

    /** One safe WARN: the label, the exception category, and no message / host / path tokens. */
    private fun assertCleanupWarnedOnce(errorSimpleName: String) {
        val logged = cleanupWarnings()
        assertEquals(1, logged.size)
        assertTrue(logged.single().startsWith(CLEANUP_LABEL))
        assertTrue(logged.single().contains(errorSimpleName))
        assertFalse(logged.single().contains("secret"))
        assertFalse(logged.single().contains("smb://"))
    }

    private fun assertNoCleanupWarning() {
        assertTrue(cleanupWarnings().isEmpty())
    }

    /**
     * Runs [block] in a child coroutine of a fresh [Job]; waits until the blocking seam
     * signals [started], cancels the parent job, releases the seam via [release], and
     * returns the terminal Throwable (null if [block] completed normally). Same harness as
     * SmbTransportCancellationTest (private there), bounded to 10s per wait.
     */
    private fun awaitTerminalAfterCancel(
        started: CountDownLatch,
        release: CountDownLatch,
        block: suspend () -> Unit
    ): Throwable? {
        val parentJob = Job()
        val terminal = CompletableDeferred<Throwable?>()
        val scope = CoroutineScope(parentJob + Dispatchers.Default)
        try {
            scope.launch {
                try {
                    block()
                    terminal.complete(null)
                } catch (t: Throwable) {
                    terminal.completeExceptionally(t)
                }
            }
            assertTrue("blocking seam never signalled start", started.await(10, TimeUnit.SECONDS))
            parentJob.cancel()
        } finally {
            release.countDown()
            parentJob.cancel()
        }
        return try {
            runBlocking { withTimeout(10_000) { terminal.await() } }
            null
        } catch (t: Throwable) {
            if (t is TimeoutCancellationException) {
                throw AssertionError("terminal never arrived within 10s", t)
            }
            t
        }
    }

    private fun assertCancelled(t: Throwable?) {
        assertTrue(
            "expected CancellationException but was ${t?.javaClass}",
            t is CancellationException
        )
    }

    // ---- probe failures: root IPC$ connect & share path missing ----

    @Test
    fun `root probe fails authentication via connect - the new context is closed exactly once`() {
        stubNetworkOk()
        val file = probeRootThrowing(newSmbAuthException())

        val thrown = connectOutcome()

        assertEquals(SyncErrorCode.AUTHENTICATION_FAILED, (thrown as SyncException).code)
        verify(exactly = 1) { file.connect() }
        verify(exactly = 0) { file.exists() }
        assertReleasedOnce(newContext(), "smb://host/")
    }

    @Test
    fun `share probe reports path missing - the new context is closed exactly once`() {
        stubNetworkOk()
        val file = probeShareFile("smb://host/media/sub/") { false }

        val thrown = connectOutcome("/media/sub")

        assertEquals(SyncErrorCode.PATH_NOT_FOUND, (thrown as SyncException).code)
        verify(exactly = 1) { file.exists() }
        assertReleasedOnce(newContext(), "smb://host/media/sub/")
    }

    // ---- root connect() throws an ordinary exception: wrapped into SyncException ----

    @Test
    fun `probe throws ConnectException - the new context is closed exactly once`() {
        stubNetworkOk()
        val file = probeRootThrowing(ConnectException("refused"))

        val thrown = connectOutcome()

        assertEquals(SyncErrorCode.CONNECTION_REFUSED, (thrown as SyncException).code)
        verify(exactly = 1) { file.connect() }
        verify(exactly = 0) { file.exists() }
        assertReleasedOnce(newContext(), "smb://host/")
    }

    @Test
    fun `probe throws SmbException with an NT status - the new context is closed exactly once`() {
        stubNetworkOk()
        val file = probeRootThrowing(SmbException(NtStatus.NT_STATUS_ACCESS_DENIED, true))

        val thrown = connectOutcome()

        assertEquals(SyncErrorCode.ACCESS_DENIED, (thrown as SyncException).code)
        verify(exactly = 1) { file.connect() }
        verify(exactly = 0) { file.exists() }
        assertReleasedOnce(newContext(), "smb://host/")
    }

    @Test
    fun `testConnection failure releases the new context exactly once`() {
        stubNetworkOk()
        val file = probeRootThrowing(ConnectException("refused"))

        val thrown = testConnectionOutcome()

        assertEquals(SyncErrorCode.CONNECTION_REFUSED, (thrown as SyncException).code)
        verify(exactly = 1) { file.connect() }
        verify(exactly = 0) { file.exists() }
        // connect() already released it; testConnection's own catch calls disconnect(), which must not repeat.
        val ctx = newContext()
        verify(exactly = 1) { ctx.close() }
        disconnectClient()
        verify(exactly = 1) { ctx.close() }
    }

    // ---- cancellation ----

    @Test
    fun `probe throws CancellationException directly - the new context is closed exactly once`() {
        stubNetworkOk()
        val file = probeRootThrowing(CancellationException("probe"))

        val thrown = connectOutcome()

        assertCancelled(thrown)
        verify(exactly = 1) { file.connect() }
        verify(exactly = 0) { file.exists() }
        assertReleasedOnce(newContext(), "smb://host/")
    }

    @Test
    fun `cancelled while the probe blocks, probe returns normally - the new context is closed exactly once`() =
        runBlocking {
            stubNetworkOk()
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val file = probeRoot {
                started.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "probe was never released" }
            }

            val thrown = awaitTerminalAfterCancel(started, release) { client.connect(source, "/") }

            assertCancelled(thrown)
            verify(exactly = 1) { file.connect() }
            verify(exactly = 0) { file.exists() }
            assertReleasedOnce(newContext(), "smb://host/")
        }

    @Test
    fun `cancelled while the probe blocks, probe ends with an ordinary exception (CQ-001)`() = runBlocking {
            stubNetworkOk()
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val file = probeRoot {
                started.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "probe was never released" }
                throw ConnectException("refused")
            }

            val thrown = awaitTerminalAfterCancel(started, release) { client.connect(source, "/") }

            assertCancelled(thrown)
            verify(exactly = 1) { file.connect() }
            verify(exactly = 0) { file.exists() }
            assertReleasedOnce(newContext(), "smb://host/")
        }

    @Test
    fun `cancelled coroutine still releases the context inside a task of the injected io dispatcher`() {
        // One hand-driven scheduler for the io dispatcher; the caller is unconfined, so its resumptions
        // run inline and every step lands in [timeline] in a fixed order.
        val ioScheduler = TestCoroutineScheduler()
        val io = TrackingDispatcher(StandardTestDispatcher(ioScheduler))
        val dispatched = SmbFileClient(
            context, smbFileFactory = factory, smbContextFactory = recorder, ioDispatcher = io
        )
        stubNetworkOk()
        val timeline = mutableListOf<String>()
        var caller: Job? = null
        val file = probeRoot {
            timeline += "probe"
            // Cancelled while the probe blocks; the call itself completes normally (shape B).
            caller?.cancel()
        }
        val closeInsideIo = mutableListOf<Boolean>()
        val closeWhileCancelled = mutableListOf<Boolean>()
        recorder.onClose = {
            timeline += "close"
            closeInsideIo += io.isRunningTask
            closeWhileCancelled += caller?.isCancelled == true
        }
        val outcome = CompletableDeferred<Throwable?>()

        caller = CoroutineScope(Dispatchers.Unconfined + Job()).launch {
            outcome.complete(runCatching { dispatched.connect(source, "/") }.exceptionOrNull())
            timeline += "returned"
        }
        verify(exactly = 0) { factory.create(any(), any()) } // parked in withContext(ioDispatcher)

        ioScheduler.advanceUntilIdle()

        val ctx = newContext()
        verify(exactly = 1) { file.connect() }
        verify(exactly = 0) { file.exists() }
        verify(exactly = 1) { ctx.close() }
        assertEquals(listOf("probe", "close", "returned"), timeline)
        assertEquals(listOf(true), closeInsideIo)
        assertEquals(listOf(true), closeWhileCancelled)
        assertTrue(runBlocking { outcome.await() } is CancellationException)
        assertTrue(caller.isCompleted)
        assertNoCleanupWarning()
    }

    @Test
    fun `cancelled while the probe blocks and the release fails - still cancelled, one safe warning`() =
        runBlocking {
            stubNetworkOk()
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val file = probeRoot {
                started.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "probe was never released" }
            }
            recorder.closeFailure = CIFSException("secret")

            val thrown = awaitTerminalAfterCancel(started, release) { client.connect(source, "/") }

            assertCancelled(thrown)
            verify(exactly = 1) { file.connect() }
            verify(exactly = 0) { file.exists() }
            assertReleasedOnce(newContext(), "smb://host/")
            assertCleanupWarnedOnce("CIFSException")
        }

    // ---- Error skips all three catches ----

    @Test
    fun `probe throws Error - it escapes every catch and the new context is closed exactly once`() {
        stubNetworkOk()
        val error = ProbeError()
        val file = probeRootThrowing(error)

        val thrown = connectOutcome()

        assertSame(error, thrown)
        verify(exactly = 1) { file.connect() }
        verify(exactly = 0) { file.exists() }
        assertReleasedOnce(newContext(), "smb://host/")
        assertNoCleanupWarning()
    }

    @Test
    fun `probe throws Error and the release fails - the same Error wins and one safe warning is logged`() {
        stubNetworkOk()
        val error = ProbeError()
        val releaseFailure = IllegalStateException("secret")
        val file = probeRootThrowing(error)
        recorder.closeFailure = releaseFailure

        val thrown = inlineOutcome()

        assertSame(error, thrown)
        assertTrue(error.suppressed.isEmpty())
        verify(exactly = 1) { file.connect() }
        verify(exactly = 0) { file.exists() }
        assertReleasedOnce(newContext(), "smb://host/", inlineClient)
        assertCleanupWarnedOnce("IllegalStateException")
    }

    @Test
    fun `probe throws Error and the release throws CancellationException - it is suppressed under the same Error`() {
        stubNetworkOk()
        val error = ProbeError()
        val releaseCancellation = CancellationException("close")
        val file = probeRootThrowing(error)
        recorder.closeFailure = releaseCancellation

        val thrown = inlineOutcome()

        assertSame(error, thrown)
        assertEquals(listOf(releaseCancellation), error.suppressed.toList())
        verify(exactly = 1) { file.connect() }
        verify(exactly = 0) { file.exists() }
        assertReleasedOnce(newContext(), "smb://host/", inlineClient)
        assertNoCleanupWarning()
    }

    @Test
    fun `reconnect throws Error - the new context is closed once and the previous one stays published`() {
        stubNetworkOk()
        val ok = mockk<SmbFile>()
        val bad = mockk<SmbFile>()
        val error = ProbeError()
        every { ok.connect() } just Runs
        every { bad.connect() } throws error
        every { factory.create("smb://host/", any()) } returnsMany listOf(ok, bad)

        connectSuccessfully()
        val previous = newContext(0)
        val thrown = connectOutcome()
        val released = newContext(1)

        assertSame(error, thrown)
        verify(exactly = 1) { ok.connect() }
        verify(exactly = 1) { bad.connect() }
        verify(exactly = 0) { ok.exists() }
        verify(exactly = 0) { bad.exists() }
        // Error skips the catches that null the field: the previous session is still reachable …
        verify(exactly = 0) { previous.close() }
        verify(exactly = 1) { released.close() }
        disconnectClient()
        verify(exactly = 1) { previous.close() }
        // … while the context created by the failed attempt was already released.
        verify(exactly = 1) { released.close() }
    }

    // ---- previous success, this attempt fails ----

    @Test
    fun `reconnect fails - the new context is closed once and the previous one is not closed early`() {
        stubNetworkOk()
        val ok = mockk<SmbFile>()
        val bad = mockk<SmbFile>()
        every { ok.connect() } just Runs
        every { bad.connect() } throws ConnectException("refused")
        every { factory.create("smb://host/", any()) } returnsMany listOf(ok, bad)

        connectSuccessfully()
        val previous = newContext(0)
        verify(exactly = 0) { previous.close() }

        val thrown = connectOutcome()
        val released = newContext(1)

        assertEquals(SyncErrorCode.CONNECTION_REFUSED, (thrown as SyncException).code)
        verify(exactly = 1) { ok.connect() }
        verify(exactly = 1) { bad.connect() }
        verify(exactly = 0) { ok.exists() }
        verify(exactly = 0) { bad.exists() }
        // The failed attempt releases its own context and never touches the previous one …
        verify(exactly = 0) { previous.close() }
        verify(exactly = 1) { released.close() }
        disconnectClient()
        verify(exactly = 1) { released.close() }
        // The failure catch cleared the field: a later disconnect() cannot reach the
        // previous context either (it is not closed twice, and not closed late).
        verify(exactly = 0) { previous.close() }
    }

    // ---- the release itself fails: the original failure still wins ----

    @Test
    fun `close throws CIFSException - the original SyncException comes out unchanged, one safe warning`() {
        stubNetworkOk()
        probeShareFile("smb://host/media/sub/") { false }
        recorder.closeFailure = CIFSException("secret")

        val thrown = inlineOutcome("/media/sub")

        assertPathNotChanged(thrown)
        assertReleasedOnce(newContext(), "smb://host/media/sub/", inlineClient)
        assertCleanupWarnedOnce("CIFSException")
    }

    @Test
    fun `close throws an ordinary exception - the original SyncException comes out unchanged, one safe warning`() {
        stubNetworkOk()
        probeShareFile("smb://host/media/sub/") { false }
        // Runtime.removeShutdownHook throws this while the VM is shutting down.
        recorder.closeFailure = IllegalStateException("secret")

        val thrown = inlineOutcome("/media/sub")

        assertPathNotChanged(thrown)
        assertReleasedOnce(newContext(), "smb://host/media/sub/", inlineClient)
        assertCleanupWarnedOnce("IllegalStateException")
    }

    @Test
    fun `close throws CIFSException - a classified failure stays the same object`() {
        stubNetworkOk()
        val original = SyncException(SyncErrorCode.PATH_NOT_FOUND, SyncOperation.CONNECT, host = "host")
        val file = probeRootThrowing(original)
        recorder.closeFailure = CIFSException("secret")

        val thrown = inlineOutcome()

        assertSame(original, thrown)
        verify(exactly = 1) { file.connect() }
        verify(exactly = 0) { file.exists() }
        assertReleasedOnce(newContext(), "smb://host/", inlineClient)
        assertCleanupWarnedOnce("CIFSException")
    }

    @Test
    fun `release throws CancellationException - the handshake CancellationException wins as the same object`() {
        stubNetworkOk()
        val handshake = CancellationException("probe")
        val releaseCancellation = CancellationException("close")
        val file = probeRootThrowing(handshake)
        recorder.closeFailure = releaseCancellation

        val thrown = inlineOutcome()

        assertSame(handshake, thrown)
        // The release CancellationException lost: it is not attached to the handshake one.
        assertTrue(handshake.suppressed.isEmpty())
        verify(exactly = 1) { file.connect() }
        verify(exactly = 0) { file.exists() }
        assertReleasedOnce(newContext(), "smb://host/", inlineClient)
        assertNoCleanupWarning()
    }

    @Test
    fun `release throws CancellationException during a classified failure - the release one is thrown`() {
        stubNetworkOk()
        val releaseCancellation = CancellationException("close")
        probeShareFile("smb://host/media/sub/") { false }
        recorder.closeFailure = releaseCancellation

        val thrown = inlineOutcome("/media/sub")

        assertSame(releaseCancellation, thrown)
        // The classified handshake failure is not attached to the release CancellationException.
        assertTrue(releaseCancellation.suppressed.isEmpty())
        assertReleasedOnce(newContext(), "smb://host/media/sub/", inlineClient)
        assertNoCleanupWarning()
    }

    @Test
    fun `release throws Error during a classified failure - the release Error is thrown`() {
        stubNetworkOk()
        val releaseError = ReleaseError()
        probeShareFile("smb://host/media/sub/") { false }
        recorder.closeFailure = releaseError

        val thrown = inlineOutcome("/media/sub")

        assertSame(releaseError, thrown)
        assertTrue(releaseError.suppressed.isEmpty())
        assertReleasedOnce(newContext(), "smb://host/media/sub/", inlineClient)
        assertNoCleanupWarning()
    }

    @Test
    fun `release throws Error during a handshake CancellationException - the release Error is thrown`() {
        stubNetworkOk()
        val releaseError = ReleaseError()
        val file = probeRootThrowing(CancellationException("probe"))
        recorder.closeFailure = releaseError

        val thrown = inlineOutcome()

        assertSame(releaseError, thrown)
        // The handshake CancellationException is not attached to the release Error.
        assertTrue(releaseError.suppressed.isEmpty())
        verify(exactly = 1) { file.connect() }
        verify(exactly = 0) { file.exists() }
        assertReleasedOnce(newContext(), "smb://host/", inlineClient)
        assertNoCleanupWarning()
    }

    @Test
    fun `probe throws Error and the release throws Error - the handshake Error wins, the other is suppressed`() {
        stubNetworkOk()
        val error = ProbeError()
        val releaseError = ReleaseError()
        val file = probeRootThrowing(error)
        recorder.closeFailure = releaseError

        val thrown = inlineOutcome()

        assertSame(error, thrown)
        assertEquals(listOf(releaseError), error.suppressed.toList())
        verify(exactly = 1) { file.connect() }
        verify(exactly = 0) { file.exists() }
        assertReleasedOnce(newContext(), "smb://host/", inlineClient)
        assertNoCleanupWarning()
    }

    // ---- the factory fails before handing back a context: nothing to release ----

    @Test
    fun `context factory throws before handing back a context - nothing is created or released`() {
        stubNetworkOk()
        recorder.createFailure = ConnectException("refused")

        val thrown = connectOutcome()

        assertEquals(SyncErrorCode.CONNECTION_REFUSED, (thrown as SyncException).code)
        assertTrue(recorder.created.isEmpty())
        verify(exactly = 0) { factory.create(any(), any()) }
    }

    @Test
    fun `context factory throws Error before handing back a context - the same Error, nothing to release`() {
        stubNetworkOk()
        val error = ProbeError()
        recorder.createFailure = error

        val thrown = inlineOutcome()

        assertSame(error, thrown)
        assertTrue(recorder.created.isEmpty())
        verify(exactly = 0) { factory.create(any(), any()) }
    }

    // ---- the factory fails while the instance still holds the previous session ----

    @Test
    fun `context factory throws with a previous session - nothing is closed, a later disconnect cannot reach it`() {
        stubNetworkOk()
        val file = probeRoot()
        connectSuccessfully()
        verify(exactly = 1) { file.connect() }
        verify(exactly = 0) { file.exists() }
        val previous = newContext(0)
        recorder.createFailure = ConnectException("refused")

        val thrown = connectOutcome()

        assertEquals(SyncErrorCode.CONNECTION_REFUSED, (thrown as SyncException).code)
        // The factory handed back nothing: no second context, no second probe, no early close …
        assertEquals(1, recorder.created.size)
        verify(exactly = 1) { factory.create(any(), any()) }
        verify(exactly = 0) { previous.close() }
        // … and the ordinary-failure catch clears the field, so a later disconnect() reaches nothing.
        disconnectClient()
        verify(exactly = 0) { previous.close() }
    }

    @Test
    fun `context factory throws Error with a previous session - the next disconnect closes the old one once`() {
        stubNetworkOk()
        val file = probeRoot()
        runBlocking { inlineClient.connect(source, "/") }
        verify(exactly = 1) { file.connect() }
        verify(exactly = 0) { file.exists() }
        val previous = newContext(0)
        val error = ProbeError()
        recorder.createFailure = error

        val thrown = inlineOutcome()

        assertSame(error, thrown)
        // Nothing was handed back, so nothing is released — and this exit keeps the field.
        assertEquals(1, recorder.created.size)
        verify(exactly = 1) { factory.create(any(), any()) }
        verify(exactly = 0) { previous.close() }
        // The previous session is still owned by disconnect(), which closes it exactly once.
        disconnectClient(inlineClient)
        verify(exactly = 1) { previous.close() }
    }

    // ---- contrasts: no context created, and the success path ----

    @Test
    fun `network unavailable fails before the context factory runs`() {
        stubNetworkOffline()

        val thrown = connectOutcome()

        assertEquals(SyncErrorCode.NETWORK_UNAVAILABLE, (thrown as SyncException).code)
        assertTrue(recorder.created.isEmpty())
        verify(exactly = 0) { factory.create(any(), any()) }
    }

    @Test
    fun `success keeps the context and disconnect closes it exactly once`() {
        stubNetworkOk()
        val file = probeRoot()

        connectSuccessfully()
        verify(exactly = 1) { file.connect() }
        verify(exactly = 0) { file.exists() }
        val ctx = newContext()
        verify(exactly = 0) { ctx.close() }

        disconnectClient()
        verify(exactly = 1) { ctx.close() }

        disconnectClient()
        verify(exactly = 1) { ctx.close() }
        assertNoCleanupWarning()
    }

    @Test
    fun `default context factory still builds the credentialed production context`() {
        stubNetworkOk()
        val captured = slot<jcifs.CIFSContext>()
        val file = mockk<SmbFile>()
        every { file.connect() } just Runs
        every { factory.create("smb://host/", capture(captured)) } returns file
        val production = SmbFileClient(context, smbFileFactory = factory)

        runBlocking { production.connect(source, "/") }

        verify(exactly = 1) { file.connect() }
        verify(exactly = 0) { file.exists() }
        val ctx = captured.captured
        assertTrue(ctx.credentials is NtlmPasswordAuthenticator)
        assertEquals(5000, ctx.config.responseTimeout)
        assertEquals(5000, ctx.config.soTimeout)
        assertEquals(DialectVersion.SMB202, ctx.config.minimumVersion)
        assertEquals(DialectVersion.SMB311, ctx.config.maximumVersion)
        // Real close(): also drops the shutdown hook this context registered in the test JVM.
        runBlocking { production.disconnect() }
    }

    private companion object {
        const val CLEANUP_LABEL = "SMB partial connection cleanup"
    }
}
