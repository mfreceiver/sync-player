package cn.vectory.syncplayer.sync.sftp

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.SFTPClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

// 下面三个握手异常类各带一个额外字段。测试 JVM 开着断言时，协程栈恢复会把跨调度器边界的普通异常复制一份
//（同类型、cause = 原异常），但跳过带额外字段的类。只有用它们做握手异常，真实换线程的用例才能断言对象身份：
// 调用方拿到的必须就是 catch 子句接住的那个对象，而不是释放段的回程新造出来的另一个异常。
private class TaggedCancellation(val marker: Any) : CancellationException("connect")

private class TaggedError(val marker: Any) : LinkageError("newSFTPClient")

private class TaggedIoFailure(val marker: Any) : IOException("secret")

/**
 * [SftpFileClient.connect] 释放未发布的 SSH 句柄（E4）时所在的线程。
 *
 * `SSHClient.disconnect()` 是同步的协议写（锁 + 网络 I/O），只能跑在 ioDispatcher 上。connect 的五条退出路径
 * （握手抛取消 / 握手正常返回但在调度器回程边界拿到取消 / 已归类的 SyncException / 普通异常含 CQ-001 形态 /
 * 越过三个 catch 的逃逸异常）都必须在 ioDispatcher 的线程上断开；释放之后调用方回到自己的调度器继续，拿到的
 * 异常在类别与对象身份上不变。调用方 Job 在释放期间被取消时释放仍然做完，原异常不被顶替、不被挂上 suppressed。
 *
 * 真实双线程：ioDispatcher 是单线程 executor（线程名 [IO_THREAD]），调用方协程跑在另一个单线程 executor
 * （线程名 [CALLER_THREAD]）上。断言线程名、异常身份、suppressed、调用次数与 WARN 条数；不断言用户文案。
 */
class SftpConnectCleanupDispatcherTest {

    private val context = mockk<Context>(relaxed = true)
    private val sshClient = mockk<SSHClient>(relaxed = true)

    private lateinit var ioExecutor: ExecutorService
    private lateinit var callerExecutor: ExecutorService
    private lateinit var callerDispatcher: CoroutineDispatcher
    private lateinit var client: SftpFileClient

    /** 每次 disconnect() 被调用时所在的线程名，按调用顺序。 */
    private val disconnectThreads = CopyOnWriteArrayList<String>()

    /** Log.w(tag, message) 的 message 快照（容器线程安全：清理不保证在测试线程上记日志）。 */
    private val warnings = CopyOnWriteArrayList<String>()

    /** 释放闸门等到超时才打开：说明用例没有按预期放开释放。 */
    private val releaseGateMissed = AtomicBoolean(false)

    private var tempDir: File? = null

    private val source = SyncSource(
        name = "s",
        protocol = SyncProtocol.SFTP,
        host = "host",
        port = 22,
        username = "u",
        password = "p"
    )

    @Before
    fun setUp() {
        // 主机密钥校验器在构造时就解析 filesDir 下的信任库：给它一个真实目录（同 SftpConnectCleanupTest）。
        tempDir = java.nio.file.Files.createTempDirectory("sftp-cleanup-dispatcher-test-").toFile()
        every { context.filesDir } returns tempDir
        ioExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, IO_THREAD).apply { isDaemon = true }
        }
        callerExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, CALLER_THREAD).apply { isDaemon = true }
        }
        callerDispatcher = callerExecutor.asCoroutineDispatcher()
        client = newClient()
        stubRelease()
        mockkStatic(Log::class)
        every { Log.w(any<String>(), any<String>()) } answers {
            warnings.add(secondArg())
            0
        }
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
        ioExecutor.shutdownNow()
        callerExecutor.shutdownNow()
        tempDir?.deleteRecursively()
        tempDir = null
    }

    private fun newClient(factory: () -> SSHClient = { sshClient }): SftpFileClient =
        SftpFileClient(context, sshClientFactory = factory, ioDispatcher = ioExecutor.asCoroutineDispatcher())

    private fun stubNetworkOk() {
        val cm = mockk<ConnectivityManager>()
        val network = mockk<android.net.Network>()
        val caps = mockk<NetworkCapabilities>()
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        every { cm.activeNetwork } returns network
        every { cm.getNetworkCapabilities(network) } returns caps
        every { caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
    }

    /** 认证已完成、SFTP 通道建立失败：SSH 会话还只在 connect 的局部变量里，尚未发布到字段。 */
    private fun stubHalfBuiltConnection(failure: Throwable) {
        stubNetworkOk()
        every { sshClient.newSFTPClient() } throws failure
    }

    /** 握手停在 connect 上：IO 线程发 [blocked] 信号后阻塞，直到 [finishHandshake] 被打开才正常返回。 */
    private fun stubBlockedHandshake(blocked: CountDownLatch, finishHandshake: CountDownLatch) {
        every { sshClient.connect(any<String>(), any<Int>()) } answers {
            blocked.countDown()
            finishHandshake.await(10, TimeUnit.SECONDS)
        }
    }

    /**
     * 断开：记录线程名。给了闸门就先发 [enteredRelease] 信号、等它打开，最后以 [failure] 收场（null = 正常返回）。
     * [failure] 不限类型：释放自己也可能以 Error 收场，它要原对象回到调用方。
     */
    private fun stubRelease(
        enteredRelease: CountDownLatch? = null,
        finishRelease: CountDownLatch? = null,
        failure: Throwable? = null
    ) {
        every { sshClient.disconnect() } answers {
            disconnectThreads += currentThreadName()
            enteredRelease?.countDown()
            if (finishRelease != null && !finishRelease.await(10, TimeUnit.SECONDS)) {
                releaseGateMissed.set(true)
            }
            if (failure != null) throw failure
        }
    }

    /** 当前线程名去掉协程调试后缀（断言开启时线程名形如 `sftp-io @coroutine#12`）。 */
    private fun currentThreadName(): String = Thread.currentThread().name.substringBefore(' ')

    /** 一次 connect：跑在 [dispatcher] 上（默认 = 调用方线程），逃出的异常，以及 connect 返回 / 抛出之后那一行所在的线程名。 */
    private class ConnectCall {
        lateinit var job: Job
        @Volatile var thrown: Throwable? = null
        @Volatile var exitedOn: String? = null

        /** connect 退出之后调用方 Job 自己的取消异常实例（公开 API 取得；没有取消则为 null）。 */
        @Volatile var jobCancellation: Throwable? = null
    }

    private fun launchConnect(
        target: SftpFileClient = client,
        dispatcher: CoroutineDispatcher = callerDispatcher,
    ): ConnectCall {
        val call = ConnectCall()
        call.job = CoroutineScope(Job()).launch(dispatcher) {
            call.thrown = runCatching { target.connect(source, "/") }.exceptionOrNull()
            call.exitedOn = currentThreadName()
            call.jobCancellation = runCatching { currentCoroutineContext().ensureActive() }.exceptionOrNull()
        }
        return call
    }

    private fun awaitExit(call: ConnectCall) {
        try {
            runBlocking { withTimeout(10_000) { call.job.join() } }
        } catch (e: TimeoutCancellationException) {
            throw AssertionError("connect never returned within 10s", e)
        }
        assertFalse("the release gate was never opened", releaseGateMissed.get())
    }

    /** 在调用方线程上跑一次 connect 并等它退出（[dispatcher] 默认 = 调用方线程）。 */
    private fun connectOnCaller(
        target: SftpFileClient = client,
        dispatcher: CoroutineDispatcher = callerDispatcher,
    ): ConnectCall {
        val call = launchConnect(target, dispatcher)
        awaitExit(call)
        return call
    }

    /**
     * 等 IO 线程发出 [reached]（握手或释放里的 mock 已经停住）之后取消调用方 Job，再放开 [release]，等 connect 退出。
     */
    private fun cancelAt(call: ConnectCall, reached: CountDownLatch, release: CountDownLatch): ConnectCall {
        val signalled = reached.await(10, TimeUnit.SECONDS)
        call.job.cancel()
        release.countDown()
        assertTrue("the io thread never reached the blocking point", signalled)
        awaitExit(call)
        return call
    }

    /** 恰一次断开，且只发生在 ioDispatcher 的线程上。 */
    private fun assertReleasedOnceOnIoDispatcher() {
        verify(exactly = 1) { sshClient.disconnect() }
        assertEquals("disconnect threads", listOf(IO_THREAD), disconnectThreads.toList())
    }

    /** 释放之后调用方的后续代码回到自己的调度器上继续。 */
    private fun assertCallerResumedOnItsOwnThread(call: ConnectCall) {
        assertEquals(CALLER_THREAD, call.exitedOn)
    }

    /** 释放之后实例处于未连接状态，后续调用与既有失败路径一致。 */
    private fun assertNotConnected(target: SftpFileClient = client) {
        val dirs = runCatching { runBlocking { target.listDirectories("/x") } }.exceptionOrNull()
        assertTrue("post-failure listDirectories: $dirs", dirs is SyncException)
        assertEquals(SyncErrorCode.NOT_CONNECTED, (dirs as SyncException).code)
    }

    /** 释放自身的普通失败只记一次安全 WARN：沿用既有标签，只含异常类名，不含底层 message。 */
    private fun assertCleanupWarnedOnce() {
        assertEquals("warnings=$warnings", 1, warnings.size)
        val message = warnings.single()
        assertTrue(message, message.startsWith(CLEANUP_LABEL))
        assertTrue(message, message.contains("IOException"))
        assertFalse(message, message.contains("secret"))
    }

    private fun assertNoWarning() {
        assertTrue("warnings=$warnings", warnings.isEmpty())
    }

    // ------------------------------------------------------------------ S1：五条退出路径的线程

    @Test
    fun `handshake cancellation releases the pending handle on the io dispatcher`() {
        val handshake = TaggedCancellation(Any())
        stubNetworkOk()
        every { sshClient.connect(any<String>(), any<Int>()) } throws handshake

        val call = connectOnCaller()

        assertSame(handshake, call.thrown)
        assertReleasedOnceOnIoDispatcher()
        assertCallerResumedOnItsOwnThread(call)
        assertNoWarning()
        assertNotConnected()
    }

    @Test
    fun `cancellation at the handshake return boundary releases the pending handle on the io dispatcher`() {
        val blockedHandshake = CountDownLatch(1)
        val finishHandshake = CountDownLatch(1)
        stubNetworkOk()
        every { sshClient.newSFTPClient() } returns mockk<SFTPClient>(relaxed = true)
        stubBlockedHandshake(blockedHandshake, finishHandshake)

        val call = cancelAt(launchConnect(), blockedHandshake, finishHandshake)

        assertTrue("thrown=${call.thrown}", call.thrown is CancellationException)
        verify(exactly = 1) { sshClient.authPassword(any<String>(), any<String>()) }
        assertReleasedOnceOnIoDispatcher()
        assertCallerResumedOnItsOwnThread(call)
    }

    @Test
    fun `structured handshake failure releases the pending handle on the io dispatcher`() {
        val structured = SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.CONNECT)
        stubNetworkOk()
        every { sshClient.connect(any<String>(), any<Int>()) } throws structured

        val call = connectOnCaller()

        assertSame(structured, call.thrown)
        assertReleasedOnceOnIoDispatcher()
        assertCallerResumedOnItsOwnThread(call)
        assertNotConnected()
    }

    @Test
    fun `ordinary handshake failure releases the pending handle on the io dispatcher`() {
        val transportFailure = TaggedIoFailure(Any())
        stubHalfBuiltConnection(transportFailure)

        val call = connectOnCaller()

        val thrown = call.thrown as SyncException
        assertEquals(SyncOperation.CONNECT, thrown.operation)
        assertSame(transportFailure, thrown.cause)
        assertReleasedOnceOnIoDispatcher()
        assertCallerResumedOnItsOwnThread(call)
    }

    @Test
    fun `ordinary failure after cancellation releases the handle on the io dispatcher and stays cancelled`() {
        val blockedHandshake = CountDownLatch(1)
        val finishHandshake = CountDownLatch(1)
        stubHalfBuiltConnection(IOException("secret"))
        stubBlockedHandshake(blockedHandshake, finishHandshake)

        val call = cancelAt(launchConnect(), blockedHandshake, finishHandshake)

        assertTrue("thrown=${call.thrown}", call.thrown is CancellationException)
        // CQ-001：取消来自 ensureActive()，是调用方 Job 自己的那个实例，不是释放段回程新造的边界异常。
        assertSame(call.jobCancellation, call.thrown)
        assertReleasedOnceOnIoDispatcher()
        assertCallerResumedOnItsOwnThread(call)
    }

    @Test
    fun `escaping error releases the pending handle on the io dispatcher and propagates unwrapped`() {
        val linkageError = TaggedError(Any())
        stubHalfBuiltConnection(linkageError)

        val call = connectOnCaller()

        assertSame(linkageError, call.thrown)
        assertEquals(0, linkageError.suppressed.size)
        assertReleasedOnceOnIoDispatcher()
        assertCallerResumedOnItsOwnThread(call)
    }

    // ------------------------------------------------------------------ S2：恰一次 / 没有句柄

    @Test
    fun `unavailable network fails before any client exists and never dispatches a disconnect`() {
        val cm = mockk<ConnectivityManager>(relaxed = true)
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        every { cm.activeNetwork } returns null

        val call = connectOnCaller()

        val thrown = call.thrown as SyncException
        assertEquals(SyncErrorCode.NETWORK_UNAVAILABLE, thrown.code)
        verify(exactly = 0) { sshClient.connect(any<String>(), any<Int>()) }
        assertTrue("disconnect threads=$disconnectThreads", disconnectThreads.isEmpty())
        assertCallerResumedOnItsOwnThread(call)
    }

    @Test
    fun `factory failure before any handle exists never dispatches a disconnect`() {
        val factoryFailure = TaggedError(Any())
        stubNetworkOk()

        val call = connectOnCaller(newClient { throw factoryFailure })

        assertSame(factoryFailure, call.thrown)
        assertEquals(0, factoryFailure.suppressed.size)
        verify(exactly = 0) { sshClient.disconnect() }
        assertCallerResumedOnItsOwnThread(call)
    }

    // ------------------------------------------------------------------ S3 / S4：释放期间调用方被取消

    @Test
    fun `cancellation during the release finishes the release and keeps the handshake cancellation`() {
        val handshake = TaggedCancellation(Any())
        val enteredRelease = CountDownLatch(1)
        val finishRelease = CountDownLatch(1)
        stubNetworkOk()
        every { sshClient.connect(any<String>(), any<Int>()) } throws handshake
        stubRelease(enteredRelease, finishRelease, IOException("secret"))

        val call = cancelAt(launchConnect(), enteredRelease, finishRelease)

        assertSame(handshake, call.thrown)
        assertReleasedOnceOnIoDispatcher()
        assertCleanupWarnedOnce()
        assertCallerResumedOnItsOwnThread(call)
    }

    @Test
    fun `cancellation during the release keeps the structured failure without suppressed`() {
        val structured = SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.CONNECT)
        val enteredRelease = CountDownLatch(1)
        val finishRelease = CountDownLatch(1)
        stubNetworkOk()
        every { sshClient.connect(any<String>(), any<Int>()) } throws structured
        stubRelease(enteredRelease, finishRelease)

        val call = cancelAt(launchConnect(), enteredRelease, finishRelease)

        assertSame(structured, call.thrown)
        assertEquals(0, structured.suppressed.size)
        assertReleasedOnceOnIoDispatcher()
        assertNoWarning()
        assertCallerResumedOnItsOwnThread(call)
    }

    @Test
    fun `cancellation during the release lets the escaping error win without suppressed`() {
        val linkageError = TaggedError(Any())
        val enteredRelease = CountDownLatch(1)
        val finishRelease = CountDownLatch(1)
        stubHalfBuiltConnection(linkageError)
        stubRelease(enteredRelease, finishRelease)

        val call = cancelAt(launchConnect(), enteredRelease, finishRelease)

        assertSame(linkageError, call.thrown)
        assertEquals(0, linkageError.suppressed.size)
        assertReleasedOnceOnIoDispatcher()
        assertNoWarning()
        assertCallerResumedOnItsOwnThread(call)
    }

    // ------------------------------------------------------------------ S6：释放自身的普通失败

    @Test
    fun `ordinary release failure on the error path warns once and keeps the error`() {
        val linkageError = TaggedError(Any())
        stubHalfBuiltConnection(linkageError)
        stubRelease(failure = IOException("secret"))

        val call = connectOnCaller()

        assertSame(linkageError, call.thrown)
        assertEquals(0, linkageError.suppressed.size)
        assertReleasedOnceOnIoDispatcher()
        assertCleanupWarnedOnce()
        assertCallerResumedOnItsOwnThread(call)
    }

    @Test
    fun `ordinary release failure on the cancellation path warns once and keeps the cancellation`() {
        val handshake = TaggedCancellation(Any())
        stubNetworkOk()
        every { sshClient.connect(any<String>(), any<Int>()) } throws handshake
        stubRelease(failure = IOException("secret"))

        val call = connectOnCaller()

        assertSame(handshake, call.thrown)
        assertReleasedOnceOnIoDispatcher()
        assertCleanupWarnedOnce()
        assertCallerResumedOnItsOwnThread(call)
    }

    @Test
    fun `ordinary release failure on the structured path warns once and keeps the structured failure`() {
        val structured = SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.CONNECT)
        stubNetworkOk()
        every { sshClient.connect(any<String>(), any<Int>()) } throws structured
        stubRelease(failure = IOException("secret"))

        val call = connectOnCaller()

        assertSame(structured, call.thrown)
        assertEquals(0, structured.suppressed.size)
        assertReleasedOnceOnIoDispatcher()
        assertCleanupWarnedOnce()
        assertCallerResumedOnItsOwnThread(call)
    }

    // ------------------------------------------------------------------ S6：释放抛出的 CE / Error 不换对象

    @Test
    fun `erroring release over the io dispatcher attaches the same instance under the escaping error`() {
        val linkageError = TaggedError(Any())
        val releaseError = OutOfMemoryError("secret")
        stubHalfBuiltConnection(linkageError)
        stubRelease(failure = releaseError)

        val call = connectOnCaller()

        assertSame(linkageError, call.thrown)
        assertEquals(listOf(releaseError), linkageError.suppressed.toList())
        assertReleasedOnceOnIoDispatcher()
        assertNoWarning()
        assertCallerResumedOnItsOwnThread(call)
    }

    @Test
    fun `cancelling release over the io dispatcher attaches the same instance under the escaping error`() {
        val linkageError = TaggedError(Any())
        val releaseCancellation = CancellationException("release")
        stubHalfBuiltConnection(linkageError)
        stubRelease(failure = releaseCancellation)

        val call = connectOnCaller()

        assertSame(linkageError, call.thrown)
        assertEquals(listOf(releaseCancellation), linkageError.suppressed.toList())
        assertReleasedOnceOnIoDispatcher()
        assertNoWarning()
        assertCallerResumedOnItsOwnThread(call)
    }

    // ------------------------------------------------------------------ S7：释放自己抛出的 CE / Error 直接逃出

    @Test
    fun `structuredHandshakeYieldsToReleaseCancellation`() {
        val structured = SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.CONNECT)
        val releaseCancellation = TaggedCancellation(Any())
        stubNetworkOk()
        every { sshClient.connect(any<String>(), any<Int>()) } throws structured
        stubRelease(failure = releaseCancellation)

        val call = connectOnCaller()

        // 已归类的握手失败还没交出去，释放的取消接任：不把原失败挂在它下面——检查的是胜者（释放的取消），
        // 败者（原握手失败）的 suppressed 在这个分支里本来就不会被写。
        assertSame(releaseCancellation, call.thrown)
        assertEquals(0, releaseCancellation.suppressed.size)
        assertReleasedOnceOnIoDispatcher()
        assertNoWarning()
        assertCallerResumedOnItsOwnThread(call)
        assertNotConnected()
    }

    @Test
    fun `handshakeCancellationYieldsToReleaseError`() {
        val handshake = TaggedCancellation(Any())
        val releaseError = TaggedError(Any())
        stubNetworkOk()
        every { sshClient.connect(any<String>(), any<Int>()) } throws handshake
        stubRelease(failure = releaseError)

        val call = connectOnCaller()

        // 释放的 Error 直接逃出：原握手取消没有被追加到它下面。
        assertSame(releaseError, call.thrown)
        assertEquals(0, releaseError.suppressed.size)
        assertReleasedOnceOnIoDispatcher()
        assertNoWarning()
        assertCallerResumedOnItsOwnThread(call)
        assertNotConnected()
    }

    // ------------------------------------------------------------------ S8：调用方与适配器共用同一个 IO 调度器

    @Test
    fun `pendingReleaseUsesConfiguredDispatcherWhenCallerSharesIt`() {
        val handshake = TaggedCancellation(Any())
        // 调用方就跑在适配器配置的那个 IO 调度器上：握手、释放与调用方的回程之间没有线程切换，
        // 释放仍在该调度器的线程上做完，connect 的调用方随后在同一线程上继续。
        val sharedDispatcher = ioExecutor.asCoroutineDispatcher()
        val target = SftpFileClient(context, sshClientFactory = { sshClient }, ioDispatcher = sharedDispatcher)
        stubNetworkOk()
        every { sshClient.connect(any<String>(), any<Int>()) } throws handshake

        val call = connectOnCaller(target, dispatcher = sharedDispatcher)

        assertSame(handshake, call.thrown)
        assertReleasedOnceOnIoDispatcher()
        assertEquals(IO_THREAD, call.exitedOn)
        assertNoWarning()
        assertNotConnected(target)
    }

    private companion object {
        /** ioDispatcher 背后的线程名。 */
        const val IO_THREAD = "sftp-io"

        /** 调用方协程所在的线程名。 */
        const val CALLER_THREAD = "sftp-caller"

        /** 适配器里半建连清理 WARN 的标签（只记类名，不进底层 message）。 */
        const val CLEANUP_LABEL = "SSH partial connection cleanup"
    }
}
