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
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.runBlocking
import net.schmizz.sshj.common.SSHException
import net.schmizz.sshj.connection.ConnectionException
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPException
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.userauth.UserAuthException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException

/**
 * [SftpFileClient.connect] 以异常退出时，尚未发布到字段的 SSH 句柄（E4）的释放边界。
 *
 * SSHJ 会话在 connect 的局部变量里保存到 newSFTPClient() 成功之后才发布到字段；建连途中抛出的 Error 越过
 * 三个既有 catch（CE / SyncException / 普通异常），出口断开只看已发布的字段——半建连的句柄必须由 connect
 * 自己释放，恰好一次，原异常原样抛出。原 Error 在飞时：释放自身的普通失败只记一次安全 WARN，取消 / Error
 * 挂在原 Error 下面（CleanupBoundary.handling）。
 *
 * 既有三条路径的 WARN 标签、异常映射与恰一次 disconnect 在这里钉住。适配器的清理 WARN 走
 * android.util.Log（单测里默认是空实现），用例用 mockkStatic 收集 message。
 * 断言异常身份 / suppressed 顺序、枚举码、调用次数与 WARN 条数；不断言用户文案。
 */
class SftpConnectCleanupTest {

    private val context = mockk<Context>(relaxed = true)
    private val sshClient = mockk<net.schmizz.sshj.SSHClient>(relaxed = true)
    private val client = SftpFileClient(
        context,
        sshClientFactory = { sshClient },
        // 不分发的调度器：建连块就地执行，逃出异常不经协程栈恢复复制，可以断言实例身份。
        ioDispatcher = UnconfinedTestDispatcher()
    )

    /** 生产构造（ioDispatcher = Dispatchers.IO）：建连块在别的线程上跑，句柄跨线程交回。 */
    private val ioClient = SftpFileClient(context, sshClientFactory = { sshClient })

    private val source = SyncSource(
        name = "s",
        protocol = SyncProtocol.SFTP,
        host = "host",
        port = 22,
        username = "u",
        password = "p"
    )

    /** Log.w(tag, message) 的 message 快照。 */
    private val warnings = mutableListOf<String>()

    private var tempDir: File? = null

    @Before
    fun setUp() {
        // 主机密钥校验器在构造时就解析 filesDir 下的信任库：给它一个真实目录（同 SftpTransportCancellationTest）。
        tempDir = java.nio.file.Files.createTempDirectory("sftp-connect-cleanup-test-").toFile()
        every { context.filesDir } returns tempDir
        mockkStatic(Log::class)
        every { Log.w(any<String>(), any<String>()) } answers {
            warnings.add(secondArg())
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

    private fun connectFailure(): Throwable? =
        runCatching { runBlocking { client.connect(source, "/") } }.exceptionOrNull()

    /** 半建连的句柄由 connect 释放：认证确实发生过，disconnect 恰一次。 */
    private fun assertPendingHandleReleasedOnce() {
        verify(exactly = 1) { sshClient.authPassword(any<String>(), any<String>()) }
        verify(exactly = 1) { sshClient.disconnect() }
    }

    /** 释放之后实例处于未连接状态，后续调用与既有失败路径一致。 */
    private fun assertNotConnected() {
        val dirs = runCatching { runBlocking { client.listDirectories("/x") } }.exceptionOrNull()
        assertTrue("post-failure listDirectories: $dirs", dirs is SyncException)
        assertEquals(SyncErrorCode.NOT_CONNECTED, (dirs as SyncException).code)
    }

    /** 释放自身的普通失败只记一次安全 WARN：沿用既有标签，只含异常类名，不含底层 message。 */
    private fun assertCleanupWarnedOnce() {
        assertTrue("warnings=$warnings", warnings.size == 1)
        val message = warnings.single()
        assertTrue(message, message.startsWith(CLEANUP_LABEL))
        assertTrue(message, message.contains("IOException"))
        assertFalse(message, message.contains("secret"))
    }

    private fun assertNoWarning() {
        assertTrue("warnings=$warnings", warnings.isEmpty())
    }

    /** 沿 cause 链读回最初的异常对象（协程栈恢复的复制以原始异常为 cause）。 */
    private fun rootCause(error: Throwable): Throwable =
        generateSequence(error) { current -> current.cause?.takeIf { it !== current } }.last()

    // ------------------------------------------------------------------ Error：未发布的句柄

    @Test
    fun `half-built connect failing with an error disconnects the pending SSH handle exactly once`() {
        val linkageError = LinkageError("newSFTPClient")
        stubHalfBuiltConnection(linkageError)

        val thrown = connectFailure()

        assertSame(linkageError, thrown)
        assertPendingHandleReleasedOnce()
        assertNotConnected()
        assertNoWarning()
    }

    @Test
    fun `error with an ordinary release failure warns once and still propagates unchanged`() {
        val linkageError = LinkageError("newSFTPClient")
        stubHalfBuiltConnection(linkageError)
        every { sshClient.disconnect() } throws IOException("secret")

        val thrown = connectFailure()

        assertSame(linkageError, thrown)
        assertEquals(0, linkageError.suppressed.size)
        verify(exactly = 1) { sshClient.disconnect() }
        assertCleanupWarnedOnce()
        assertNotConnected()
    }

    @Test
    fun `error with a cancelling release keeps the error and attaches the cancellation under it`() {
        val linkageError = LinkageError("newSFTPClient")
        val releaseCancellation = CancellationException("release")
        stubHalfBuiltConnection(linkageError)
        every { sshClient.disconnect() } throws releaseCancellation

        val thrown = connectFailure()

        assertSame(linkageError, thrown)
        assertEquals(listOf(releaseCancellation), linkageError.suppressed.toList())
        verify(exactly = 1) { sshClient.disconnect() }
        assertNoWarning()
        assertNotConnected()
    }

    @Test
    fun `error with an erroring release keeps the earliest error and attaches the later one under it`() {
        val linkageError = LinkageError("newSFTPClient")
        val releaseError = OutOfMemoryError("release")
        stubHalfBuiltConnection(linkageError)
        every { sshClient.disconnect() } throws releaseError

        val thrown = connectFailure()

        assertSame(linkageError, thrown)
        assertEquals(listOf(releaseError), linkageError.suppressed.toList())
        verify(exactly = 1) { sshClient.disconnect() }
        assertNoWarning()
        assertNotConnected()
    }

    @Test
    fun `half-built connect failing with an error on the IO dispatcher releases once and propagates unwrapped`() {
        val linkageError = LinkageError("newSFTPClient")
        stubHalfBuiltConnection(linkageError)

        val thrown = checkNotNull(
            runCatching { runBlocking { ioClient.connect(source, "/") } }.exceptionOrNull()
        )

        // 换线程的返回边界上协程栈恢复可能复制异常（同类型、cause = 原始异常）：不算被包装或顶替。
        assertEquals(LinkageError::class.java, thrown.javaClass)
        assertSame(linkageError, rootCause(thrown))
        verify(exactly = 1) { sshClient.authPassword(any<String>(), any<String>()) }
        verify(exactly = 1) { sshClient.disconnect() }
    }

    // ------------------------------------------------------------------ 既有路径：回归钉子

    @Test
    fun `cancellation still disconnects the pending handle exactly once`() {
        stubNetworkOk()
        every { sshClient.connect(any<String>(), any<Int>()) } throws CancellationException("connect")

        val thrown = connectFailure()

        assertTrue("thrown=$thrown", thrown is CancellationException)
        verify(exactly = 0) { sshClient.authPassword(any<String>(), any<String>()) }
        verify(exactly = 1) { sshClient.disconnect() }
        assertNoWarning()
        assertNotConnected()
    }

    @Test
    fun `cancellation with an ordinary release failure warns once and keeps the cancellation`() {
        stubNetworkOk()
        every { sshClient.connect(any<String>(), any<Int>()) } throws CancellationException("connect")
        every { sshClient.disconnect() } throws IOException("secret")

        val thrown = connectFailure()

        assertTrue("thrown=$thrown", thrown is CancellationException)
        verify(exactly = 1) { sshClient.disconnect() }
        assertCleanupWarnedOnce()
        assertNotConnected()
    }

    @Test
    fun `structured failure from the handshake keeps its code and disconnects once`() {
        val structured = SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.CONNECT)
        stubNetworkOk()
        every { sshClient.connect(any<String>(), any<Int>()) } throws TransportException(SSHException(structured))

        val thrown = connectFailure()

        assertSame(structured, thrown)
        verify(exactly = 1) { sshClient.disconnect() }
        assertNoWarning()
    }

    @Test
    fun `ordinary failure keeps its mapping and disconnects once`() {
        val transportFailure = IOException("secret")
        stubHalfBuiltConnection(transportFailure)

        val thrown = connectFailure() as SyncException

        assertEquals(SyncOperation.CONNECT, thrown.operation)
        assertSame(transportFailure, thrown.cause)
        assertPendingHandleReleasedOnce()
        assertNoWarning()
        assertNotConnected()
    }

    @Test
    fun `unavailable network fails before any client exists and never disconnects`() {
        val cm = mockk<ConnectivityManager>(relaxed = true)
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        every { cm.activeNetwork } returns null

        val thrown = connectFailure()

        assertTrue("thrown=$thrown", thrown is SyncException)
        assertEquals(SyncErrorCode.NETWORK_UNAVAILABLE, (thrown as SyncException).code)
        verify(exactly = 0) { sshClient.connect(any<String>(), any<Int>()) }
        verify(exactly = 0) { sshClient.disconnect() }
    }

    // ------------------------------------------------------------------ S13：握手阶段其余失败类型的回归钉子

    @Test
    fun `S13 认证失败保持原映射并释放一次待发布句柄`() {
        stubNetworkOk()
        every { sshClient.authPassword(any<String>(), any<String>()) } throws UserAuthException("denied")

        val thrown = connectFailure() as SyncException

        assertEquals(SyncErrorCode.AUTHENTICATION_FAILED, thrown.code)
        assertEquals(SyncOperation.CONNECT, thrown.operation)
        assertPendingHandleReleasedOnce()
        assertNoWarning()
        assertNotConnected()
    }

    @Test
    fun `S13 SFTP 通道建立阶段的失败类型保持各自映射并各释放一次句柄`() {
        val expectations = listOf(
            SFTPException(Response.StatusCode.PERMISSION_DENIED, "denied") to SyncErrorCode.ACCESS_DENIED,
            SFTPException(Response.StatusCode.NO_CONNECTION, "gone") to SyncErrorCode.NETWORK_UNAVAILABLE,
            SFTPException(Response.StatusCode.NO_SUCH_FILE, "missing") to SyncErrorCode.PATH_NOT_FOUND,
            ConnectionException("channel") to SyncErrorCode.UNKNOWN
        )

        val codes = expectations.map { (failure, _) ->
            stubHalfBuiltConnection(failure)
            val thrown = connectFailure() as SyncException
            assertEquals(SyncOperation.CONNECT, thrown.operation)
            assertSame(failure, thrown.cause)
            thrown.code
        }

        assertEquals(expectations.map { it.second }, codes)
        verify(exactly = expectations.size) { sshClient.authPassword(any<String>(), any<String>()) }
        verify(exactly = expectations.size) { sshClient.disconnect() }
        assertNoWarning()
        assertNotConnected()
    }

    private companion object {
        /** 适配器里半建连清理 WARN 的标签（只记类名，不进底层 message）。 */
        const val CLEANUP_LABEL = "SSH partial connection cleanup"
    }
}
