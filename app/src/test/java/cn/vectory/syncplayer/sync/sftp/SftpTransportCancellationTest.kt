package cn.vectory.syncplayer.sync.sftp

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.sync.RemoteDownloadVersion
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.schmizz.sshj.common.DisconnectReason
import net.schmizz.sshj.common.SSHException
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPException
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.RemoteFile
import net.schmizz.sshj.transport.Transport
import net.schmizz.sshj.transport.TransportException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Cancellation-propagation regression tests for [SftpFileClient] (CQ-001 + rev-sgpt).
 *
 * Two cancellation shapes are covered for connect():
 *  (A) the underlying sshj call itself throws CancellationException, and
 *  (B) the coroutine is cancelled while the call blocks, the call then completes
 *      NORMALLY, and withContext throws prompt CancellationException at its return
 *      boundary — a shape no catch INSIDE the lambda can ever observe.
 * Both shapes must: best-effort disconnect the pending SSHClient (cleanup failures
 * only logged, never replacing the original CE), reset sshClient/sftpClient, and
 * leave the client NOT_CONNECTED (no further browsing).
 *
 * For data operations the mechanism under test is: cancel in flight → underlying
 * call completes with a NORMAL exception (or an in-loop ensureActive fires) → the
 * client must terminate with the original CancellationException (CE-first, no
 * wrapping into SyncException, no degradation to empty results).
 *
 * Asserts on exception TYPES, disconnect counts, and enum codes only — never on
 * message text.
 */
class SftpTransportCancellationTest {

    private val context = mockk<Context>(relaxed = true)
    private val sshClient = mockk<net.schmizz.sshj.SSHClient>(relaxed = true)
    private val sftpClient = mockk<net.schmizz.sshj.sftp.SFTPClient>(relaxed = true) {
        // ADR-052: the scan first re-checks that the scan root is a directory.
        every { stat(any()) } returns FileAttributes.Builder().withType(FileMode.Type.DIRECTORY).build()
    }
    private val client = SftpFileClient(context, sshClientFactory = { sshClient })

    private val source = SyncSource(
        name = "s",
        protocol = SyncProtocol.SFTP,
        host = "host",
        port = 22,
        username = "u",
        password = "p"
    )

    private var tempDir: File? = null

    @org.junit.Before
    fun setUp() {
        tempDir = java.nio.file.Files.createTempDirectory("sftp-cancel-test-").toFile()
        every { context.filesDir } returns tempDir
    }

    @org.junit.After
    fun tearDown() {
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

    @Test
    fun `corrupt trust store stops connect before network handshake`() = kotlinx.coroutines.test.runTest {
        stubNetworkOk()
        File(tempDir, "known_hosts.properties").writeText("broken=\\uZZZZ")
        val error = runCatching { client.connect(source, "/remote") }.exceptionOrNull() as SyncException
        assertEquals(SyncErrorCode.ACCESS_DENIED, error.code)
        verify(exactly = 0) { sshClient.connect(any<String>(), any<Int>()) }
        verify(exactly = 0) { sshClient.authPassword(any<String>(), any<String>()) }
    }

    @Test
    fun `structured SyncException from the host key verifier survives sshj wrapping`() = kotlinx.coroutines.test.runTest {
        stubNetworkOk()
        // sshj runs the verifier on its reader thread: the exception reaches the caller as
        // TransportException(SSHException(<ours>)). It must keep its code instead of being
        // classified UNKNOWN (which would silently enter the retry whitelist).
        every { sshClient.connect(any<String>(), any<Int>()) } throws net.schmizz.sshj.transport.TransportException(
            net.schmizz.sshj.common.SSHException(
                SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.CONNECT)
            )
        )

        val error = runCatching { client.connect(source, "/remote") }.exceptionOrNull() as SyncException

        assertEquals(SyncErrorCode.STORAGE_ERROR, error.code)
        assertEquals(SyncOperation.CONNECT, error.operation)
        verify(exactly = 0) { sshClient.authPassword(any<String>(), any<String>()) }
    }

    /**
     * @param wrapInReasonLessWrapper S13: nest the rejection one level deeper, below a
     * `TransportException` that carries no disconnect reason (the level the handshake-close
     * rule looks at).
     */
    private fun simulateLocalRejection(wrapInReasonLessWrapper: Boolean = false) {
        val verifier = io.mockk.slot<net.schmizz.sshj.transport.verification.HostKeyVerifier>()
        every { sshClient.addHostKeyVerifier(capture(verifier)) } answers { }
        val generator = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }
        val first = generator.generateKeyPair().public
        val second = generator.generateKeyPair().public
        every { sshClient.connect(any<String>(), any<Int>()) } answers {
            assertTrue(verifier.captured.verify(source.host, source.port, first))
            assertFalse(verifier.captured.verify(source.host, source.port, second))
            val rejection = net.schmizz.sshj.transport.TransportException(
                net.schmizz.sshj.common.DisconnectReason.HOST_KEY_NOT_VERIFIABLE
            )
            throw if (wrapInReasonLessWrapper) net.schmizz.sshj.transport.TransportException(rejection) else rejection
        }
    }

    @Test
    fun `locally rejected host key yields mismatch`() = kotlinx.coroutines.test.runTest {
        stubNetworkOk()
        simulateLocalRejection()
        val error = runCatching { client.connect(source, "/remote") }.exceptionOrNull() as SyncException
        assertEquals(SyncErrorCode.HOST_KEY_MISMATCH, error.code)
        verify(exactly = 0) { sshClient.authPassword(any<String>(), any<String>()) }
    }

    @Test
    fun `remote disconnect with host key reason is unknown without local rejection`() = kotlinx.coroutines.test.runTest {
        stubNetworkOk()
        every { sshClient.connect(any<String>(), any<Int>()) } throws net.schmizz.sshj.transport.TransportException(
            net.schmizz.sshj.common.DisconnectReason.HOST_KEY_NOT_VERIFIABLE
        )
        val error = runCatching { client.connect(source, "/remote") }.exceptionOrNull() as SyncException
        assertEquals(SyncErrorCode.UNKNOWN, error.code)
    }

    @Test
    fun `sshj errors with another disconnect reason keep their own classification`() =
        kotlinx.coroutines.test.runTest {
            stubNetworkOk()
            every { sshClient.connect(any<String>(), any<Int>()) } throws net.schmizz.sshj.transport.TransportException(
                net.schmizz.sshj.common.DisconnectReason.PROTOCOL_ERROR
            )

            val error = runCatching { client.connect(source, "/remote") }.exceptionOrNull() as SyncException

            assertEquals(SyncErrorCode.UNKNOWN, error.code)
        }

    // ------------------------------------------------------------- S13: peer closes right after accepting

    /**
     * sshj 0.41.2, graceful close: the TCP connect succeeds and the server closes before sending
     * its identification. `TransportImpl.receiveServerIdent()` raises `TransportException(String)`
     * — no disconnect reason (the single-argument constructors fill in DisconnectReason.UNKNOWN)
     * and no cause — and `init()` re-wraps it in a second such TransportException.
     */
    private fun identificationClose(): TransportException =
        TransportException(TransportException("Server closed connection during identification exchange"))

    /** Same peer behaviour, reset variant: the handshake sees the socket exception as the cause. */
    private fun resetDuringHandshake(socketCause: Throwable? = null): TransportException =
        TransportException(
            SocketException("Connection reset").apply { if (socketCause != null) initCause(socketCause) },
        )

    @Test
    fun `S13 peer closing during the identification exchange yields CONNECTION_REFUSED`() = runBlocking {
        stubNetworkOk()
        stubSshHandshakeState(sshClient, preIdentSioobe = true, sawEof = true)
        every { sshClient.connect(any<String>(), any<Int>()) } throws identificationClose()

        val error = runCatching { client.connect(source, "/remote") }.exceptionOrNull() as SyncException

        assertEquals(SyncErrorCode.CONNECTION_REFUSED, error.code)
        assertEquals(SyncOperation.CONNECT, error.operation)
        verify(exactly = 0) { sshClient.authPassword(any<String>(), any<String>()) }
    }

    @Test
    fun `S13 peer resetting before server identification yields CONNECTION_REFUSED`() = runBlocking {
        stubNetworkOk()
        stubSshHandshakeState(sshClient, version = null, sawEof = false)
        val failures = listOf(
            resetDuringHandshake(),
            resetDuringHandshake(IOException("recvfrom failed: ECONNRESET")),
            TransportException(ConnectException("Connection refused")),
        )

        val codes = failures.map { failure ->
            every { sshClient.connect(any<String>(), any<Int>()) } throws failure
            (runCatching { client.connect(source, "/remote") }.exceptionOrNull() as SyncException).code
        }

        assertEquals(List(failures.size) { SyncErrorCode.CONNECTION_REFUSED }, codes)
        verify(exactly = 0) { sshClient.authPassword(any<String>(), any<String>()) }
    }

    @Test(timeout = 10_000)
    fun postIdentSocketCloseIsUnknown() = assertResetClose(
        { stubNetworkOk() }, sshClient, client, "OpenSSH_9.0", SyncErrorCode.UNKNOWN,
    )

    @Test(timeout = 10_000)
    fun preIdentSameSocketCloseIsRefused() = assertResetClose(
        { stubNetworkOk() }, sshClient, client, null, SyncErrorCode.CONNECTION_REFUSED,
    )

    @Test
    fun `S13 handshake close rule leaves other transport failures untouched`() = runBlocking {
        stubNetworkOk()
        val expectations = s13NonMatchingExpectations(identificationClose())
        val codes = expectations.map { (failure, version, _) ->
            stubSshHandshakeState(sshClient, version = version, sawEof = true)
            every { sshClient.connect(any<String>(), any<Int>()) } throws failure
            (runCatching { client.connect(source, "/remote") }.exceptionOrNull() as SyncException).code
        }
        assertEquals(expectations.map { it.third }, codes)
    }

    @Test
    fun `S13 locally rejected host key below a reason-less wrapper stays HOST_KEY_MISMATCH`() = runBlocking {
        stubNetworkOk()
        stubSshHandshakeState(sshClient, version = null, sawEof = true)
        simulateLocalRejection(wrapInReasonLessWrapper = true)

        val error = runCatching { client.connect(source, "/remote") }.exceptionOrNull() as SyncException

        // Local rejection evidence plus the reason constant found along the chain win over the
        // handshake-close rule, which only looks at the outer node and its cause.
        assertEquals(SyncErrorCode.HOST_KEY_MISMATCH, error.code)
        verify(exactly = 0) { sshClient.authPassword(any<String>(), any<String>()) }
    }

    /**
     * Sol R1 MINOR 1: the session is established and has already delivered one chunk when the
     * peer resets. The next READ fails while it is being transmitted — `TransportImpl.write()`
     * wraps the socket exception in the very same `TransportException(SocketException)` shape the
     * identification exchange produces. Outside the initial handshake this is a download failure,
     * not a refused connection.
     */
    @Test
    fun `S13 established session whose next READ transmit resets stays DOWNLOAD_FAILED`() = runBlocking {
        connectSuccessfully()
        val attrs = mockk<net.schmizz.sshj.sftp.FileAttributes>()
        val remoteFile = mockk<net.schmizz.sshj.sftp.RemoteFile>(relaxed = true)
        every { attrs.size } returns 16L
        every { sftpClient.stat(any()) } returns attrs
        every { sftpClient.open(any()) } returns remoteFile
        val reads = java.util.concurrent.atomic.AtomicInteger()
        every { remoteFile.read(any<Long>(), any(), any<Int>(), any<Int>()) } answers {
            if (reads.incrementAndGet() == 1) 8 else throw resetDuringHandshake()
        }

        val thrown = runCatching { client.downloadTo("v.mp4", OutputStream.nullOutputStream(), null) }
            .exceptionOrNull() as SyncException

        assertEquals(SyncErrorCode.DOWNLOAD_FAILED, thrown.code)
        assertEquals(SyncOperation.DOWNLOAD, thrown.operation)
        assertEquals(2, reads.get())
    }

    /** Same restriction for an established browsing session: the original rule, UNKNOWN. */
    @Test
    fun `S13 established session browsing failure keeps its original rule`() = runBlocking {
        connectSuccessfully()
        every { sftpClient.ls(any()) } throws resetDuringHandshake()

        val thrown = runCatching { client.listDirectories("/remote") }.exceptionOrNull() as SyncException

        assertEquals(SyncErrorCode.UNKNOWN, thrown.code)
        assertEquals(SyncOperation.BROWSE, thrown.operation)
    }

    @Test
    fun `S13 authPassword transport reset after connect succeeds stays UNKNOWN`() = runBlocking {
        stubNetworkOk()
        every { sshClient.authPassword(any<String>(), any<String>()) } throws resetDuringHandshake()

        val thrown = runCatching { client.connect(source, "/remote") }.exceptionOrNull() as SyncException

        assertEquals(SyncErrorCode.UNKNOWN, thrown.code)
        assertEquals(SyncOperation.CONNECT, thrown.operation)
        verify(exactly = 1) { sshClient.connect(any<String>(), any<Int>()) }
        verify(exactly = 1) { sshClient.authPassword(any<String>(), any<String>()) }
        verify(exactly = 0) { sshClient.newSFTPClient() }
        verify(exactly = 1) { sshClient.disconnect() }
    }

    @Test
    fun `S13 newSFTPClient transport reset after auth succeeds stays UNKNOWN`() = runBlocking {
        stubNetworkOk()
        every { sshClient.newSFTPClient() } throws resetDuringHandshake()

        val thrown = runCatching { client.connect(source, "/remote") }.exceptionOrNull() as SyncException

        assertEquals(SyncErrorCode.UNKNOWN, thrown.code)
        assertEquals(SyncOperation.CONNECT, thrown.operation)
        verify(exactly = 1) { sshClient.connect(any<String>(), any<Int>()) }
        verify(exactly = 1) { sshClient.authPassword(any<String>(), any<String>()) }
        verify(exactly = 1) { sshClient.newSFTPClient() }
        verify(exactly = 1) { sshClient.disconnect() }
    }

    @Test
    fun `S13 overlong identification line during connect stays UNKNOWN`() = runBlocking {
        stubNetworkOk()
        stubSshHandshakeState(sshClient, preIdentSioobe = true, sawEof = false)
        val overlongIdent = TransportException(TransportException("Incorrect identification: line too long: 2d"))
        every { sshClient.connect(any<String>(), any<Int>()) } throws overlongIdent

        val thrown = runCatching { client.connect(source, "/remote") }.exceptionOrNull() as SyncException

        assertEquals(SyncErrorCode.UNKNOWN, thrown.code)
        assertEquals(SyncOperation.CONNECT, thrown.operation)
        verify(exactly = 0) { sshClient.authPassword(any<String>(), any<String>()) }
        verify(exactly = 1) { sshClient.disconnect() }
    }

    /**
     * Runs [block] in a child coroutine of a fresh [Job]; waits until the blocking seam
     * signals [started], cancels the parent job, releases the seam via [release], and
     * returns the terminal Throwable (null if [block] completed normally).
     *
     * try/finally guarantees the seam is always released and the job always cancelled
     * (no leaks, no hung threads) even if the start signal times out; the terminal
     * wait is bounded to 10s. Uses a structured scope on Dispatchers.Default —
     * no GlobalScope.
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

    private fun connectSuccessfully() {
        stubNetworkOk()
        every { sshClient.newSFTPClient() } returns sftpClient
        runCatching { runBlocking { client.connect(source, "/") } }
            .exceptionOrNull()?.let { throw AssertionError("connect setup failed: ${it.javaClass}: cause=${it.cause?.javaClass}", it) }
    }

    /** After a cancelled connect, browsing must terminate with NOT_CONNECTED. */
    private fun assertBrowseBlockedAfterCancellation() {
        val dirs = runCatching { runBlocking { client.listDirectories("/x") } }.exceptionOrNull()
        assertTrue("post-cancel listDirectories must fail NOT_CONNECTED, got ${dirs?.javaClass}", dirs is SyncException)
        assertEquals(SyncErrorCode.NOT_CONNECTED, (dirs as SyncException).code)
        val files = runCatching { runBlocking { client.listFiles("/x") } }.exceptionOrNull()
        assertTrue("post-cancel listFiles must fail NOT_CONNECTED, got ${files?.javaClass}", files is SyncException)
        assertEquals(SyncErrorCode.NOT_CONNECTED, (files as SyncException).code)
    }

    // ------------------------------------------------------------------ pre-fix RED

    @Test
    fun `connect cancelled mid-handshake terminates with CancellationException not SyncException`() {
        stubNetworkOk()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { sshClient.connect(any<String>(), any<Int>()) } answers {
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
            throw SocketTimeoutException("simulated transport timeout")
        }

        val terminal = awaitTerminalAfterCancel(started, release) { client.connect(source, "/") }

        assertCancelled(terminal)
        // Partially-established connection must still be cleaned up.
        verify(exactly = 1) { sshClient.disconnect() }
    }

    @Test
    fun `downloadTo cancelled mid-read terminates with CancellationException not SyncException`() {
        connectSuccessfully()
        val attrs = mockk<net.schmizz.sshj.sftp.FileAttributes>()
        val remoteFile = mockk<net.schmizz.sshj.sftp.RemoteFile>(relaxed = true)
        every { attrs.size } returns 8L
        every { sftpClient.stat(any()) } returns attrs
        every { sftpClient.open(any()) } returns remoteFile
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { remoteFile.read(any<Long>(), any(), any<Int>(), any<Int>()) } answers {
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
            8
        }
        val sink = mockk<OutputStream>(relaxed = true)

        val terminal = awaitTerminalAfterCancel(started, release) {
            client.downloadTo("v.mp4", sink, null)
        }

        assertCancelled(terminal)
    }

    @Test
    fun `deleteFile cancelled mid-rm terminates with CancellationException not SyncException`() {
        connectSuccessfully()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { sftpClient.rm(any()) } answers {
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
            throw IOException("simulated transport teardown")
        }

        val terminal = awaitTerminalAfterCancel(started, release) { client.deleteFile("v.mp4") }

        assertCancelled(terminal)
    }

    // ------------------------------------- connect cancellation cleanup (rev-sgpt)

    /** Type A: the underlying handshake throws CancellationException DIRECTLY. */
    @Test
    fun `connect direct CancellationException disconnects pending client and blocks browsing`() {
        stubNetworkOk()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { sshClient.connect(any<String>(), any<Int>()) } answers {
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
            throw CancellationException("cancelled by test")
        }

        val terminal = awaitTerminalAfterCancel(started, release) { client.connect(source, "/") }

        assertCancelled(terminal)
        verify(exactly = 1) { sshClient.disconnect() }
        assertBrowseBlockedAfterCancellation()
    }

    /**
     * Type B: the underlying handshake returns NORMALLY after cancellation;
     * withContext throws prompt CancellationException at its return boundary.
     */
    @Test
    fun `connect normal return after cancel disconnects pending client and blocks browsing`() {
        stubNetworkOk()
        every { sshClient.newSFTPClient() } returns sftpClient
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { sshClient.connect(any<String>(), any<Int>()) } answers {
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
        }

        val terminal = awaitTerminalAfterCancel(started, release) { client.connect(source, "/") }

        assertCancelled(terminal)
        verify(exactly = 1) { sshClient.disconnect() }
        assertBrowseBlockedAfterCancellation()
    }

    /** Cleanup failure must never mask the original CancellationException. */
    @Test
    fun `connect direct CE with failing disconnect still rethrows original CancellationException`() {
        stubNetworkOk()
        every { sshClient.disconnect() } throws IOException("simulated cleanup failure")
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { sshClient.connect(any<String>(), any<Int>()) } answers {
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
            throw CancellationException("cancelled by test")
        }

        val terminal = awaitTerminalAfterCancel(started, release) { client.connect(source, "/") }

        assertCancelled(terminal)
        verify(exactly = 1) { sshClient.disconnect() }
        assertBrowseBlockedAfterCancellation()
    }

    // ------------------------------------------------------------------ pre/post GUARD

    @Test
    fun `listDirectories cancelled mid-ls terminates with CancellationException`() {
        connectSuccessfully()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { sftpClient.ls(any()) } answers {
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
            throw IOException("simulated transport teardown")
        }

        val terminal = awaitTerminalAfterCancel(started, release) { client.listDirectories("/base") }

        assertCancelled(terminal)
    }

    @Test
    fun `listDirectories uncanceled IOException throws SyncException not empty list`() {
        connectSuccessfully()
        every { sftpClient.ls(any()) } throws IOException("simulated transport failure")

        // listDirectories 契约：枚举失败 fail-loud —— SyncException 而非空列表。
        val t = runCatching { runBlocking { client.listDirectories("/base") } }.exceptionOrNull()

        assertTrue("expected SyncException but was ${t?.javaClass}", t is SyncException)
        assertEquals(SyncErrorCode.UNKNOWN, (t as SyncException).code)
        assertEquals(SyncOperation.BROWSE, t.operation)
    }

    @Test
    fun `deleteFile uncanceled IOException still classified as REMOTE_DELETE_FAILED`() {
        connectSuccessfully()
        every { sftpClient.rm(any()) } throws IOException("simulated transport failure")

        val t = runCatching { runBlocking { client.deleteFile("v.mp4") } }
            .exceptionOrNull()

        assertTrue(t is SyncException)
        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED, (t as SyncException).code)
    }

    @Test
    fun `SFTP terminal download statuses retain nonretryable codes`() {
        connectSuccessfully()
        for ((status, code) in listOf(
            Response.StatusCode.NO_SUCH_FILE to SyncErrorCode.PATH_NOT_FOUND,
            Response.StatusCode.PERMISSION_DENIED to SyncErrorCode.ACCESS_DENIED,
        )) {
            every { sftpClient.stat(any()) } throws SFTPException(status, "test")
            val error = runCatching {
                runBlocking { client.downloadTo("media.mp4", OutputStream.nullOutputStream()) }
            }.exceptionOrNull() as SyncException
            assertEquals(code, error.code)
        }
        verify(exactly = 2) { sftpClient.stat(any()) }
        verify(exactly = 1) { sshClient.connect(any<String>(), any<Int>()) }
    }

    private fun regularAttributes(mtime: Long): FileAttributes = mockk {
        every { type } returns FileMode.Type.REGULAR
        every { has(FileAttributes.Flag.SIZE) } returns true
        every { has(FileAttributes.Flag.ACMODTIME) } returns true
        every { size } returns 1L
        every { this@mockk.mtime } returns mtime
    }

    @Test
    fun `SFTP rejects a different regular file returned by open`() {
        connectSuccessfully()
        val atPath = regularAttributes(2)
        val opened = mockk<RemoteFile>(relaxed = true)
        every { sftpClient.lstat("/media.mp4") } returns atPath
        every { sftpClient.open("/media.mp4") } returns opened
        every { opened.fetchAttributes() } returns regularAttributes(3)

        val error = runCatching {
            runBlocking { client.downloadConfirmedTo("media.mp4", RemoteDownloadVersion(1, 2000), OutputStream.nullOutputStream()) }
        }.exceptionOrNull() as SyncException

        assertEquals(SyncErrorCode.SCAN_INCOMPLETE, error.code)
        verify(exactly = 0) { opened.read(any(), any(), any(), any()) }
    }

    @Test
    fun `SFTP cannot rename into an unreadable quarantine directory`() {
        connectSuccessfully()
        every { sftpClient.lstat("/media.mp4") } returns regularAttributes(2)
        val directory = mockk<FileAttributes> { every { type } returns FileMode.Type.DIRECTORY }
        every { sftpClient.lstat("/.sync-player-quarantine") } returns directory
        every { sftpClient.ls("/.sync-player-quarantine") } throws SFTPException(Response.StatusCode.PERMISSION_DENIED, "test")

        val error = runCatching {
            runBlocking { client.quarantineAndDelete("media.mp4", RemoteDownloadVersion(1L, 2000L), "scan") { true } }
        }.exceptionOrNull() as SyncException

        assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, error.code)
        verify(exactly = 0) { sftpClient.rename(any(), any()); sftpClient.rm(any()) }
    }

    @Test
    fun `SFTP close failure still disconnects SSH and propagates cancellation`() {
        connectSuccessfully()
        every { sftpClient.close() } throws IOException()
        runBlocking { client.disconnect() }
        verify(exactly = 1) { sshClient.disconnect() }

        connectSuccessfully()
        every { sftpClient.close() } throws CancellationException()
        val error = runCatching { runBlocking { client.disconnect() } }.exceptionOrNull()
        assertTrue(error is CancellationException)
        verify(exactly = 2) { sshClient.disconnect() }
    }

    @Test
    fun `SFTP emits bounded batches past ten thousand entries and filters sidecars`() {
        connectSuccessfully()
        val info = mockk<net.schmizz.sshj.sftp.FileAttributes>()
        every { info.size } returns 1L
        every { info.mtime } returns 1L
        every { info.type } returns net.schmizz.sshj.sftp.FileMode.Type.REGULAR
        fun entry(name: String) = net.schmizz.sshj.sftp.RemoteResourceInfo(
            net.schmizz.sshj.sftp.PathComponents("/remote", name, "/"),
            info,
        )
        every { sftpClient.ls("/remote") } returns
            (List(10_001) { entry("video-$it.mp4") } + entry("video.nfo"))
        val sizes = mutableListOf<Int>()

        runBlocking { client.scanFiles("/remote") { sizes.add(it.size) } }

        assertEquals(10_001, sizes.sum())
        assertEquals(51, sizes.size)
        assertTrue(sizes.all { it in 1..200 })
    }

    // -------------------------------------- BUG-009: deleteFile NO_SUCH_FILE idempotency

    @Test
    fun `deleteFile maps NO_SUCH_FILE to idempotent false`() {
        connectSuccessfully()
        every { sftpClient.rm(any()) } throws SFTPException(Response.StatusCode.NO_SUCH_FILE, "no such file")

        // BUG-009 (red under old catch-all): already-gone must return false (idempotent success,
        // aligned with SMB !exists → false), never REMOTE_DELETE_FAILED.
        val result = runCatching { runBlocking { client.deleteFile("v.mp4") } }

        assertFalse("NO_SUCH_FILE must be idempotent false, not an exception", result.isFailure)
        assertFalse(result.getOrNull() ?: true)
    }

    @Test
    fun `deleteFile maps other SFTP errors to REMOTE_DELETE_FAILED`() {
        connectSuccessfully()
        every { sftpClient.rm(any()) } throws SFTPException(Response.StatusCode.PERMISSION_DENIED, "permission denied")

        val t = runCatching { runBlocking { client.deleteFile("v.mp4") } }.exceptionOrNull()

        assertTrue("expected SyncException but was ${t?.javaClass}", t is SyncException)
        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED, (t as SyncException).code)
        assertEquals(SyncOperation.DELETE, t.operation)
    }

    @Test
    fun `deleteFile wraps SyncException input per existing catch-all contract`() {
        connectSuccessfully()
        val input = SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)
        every { sftpClient.rm(any()) } throws input

        val t = runCatching { runBlocking { client.deleteFile("v.mp4") } }.exceptionOrNull()

        assertTrue("expected SyncException but was ${t?.javaClass}", t is SyncException)
        val se = t as SyncException
        assertTrue("catch-all must rewrap into a NEW instance, not pass through", se !== input)
        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED, se.code)
        assertEquals(SyncOperation.DELETE, se.operation)
        assertTrue("cause must be the original input instance", se.cause === input)
    }

    @Test
    fun `deleteFile success returns true`() {
        connectSuccessfully()

        val result = runBlocking { client.deleteFile("v.mp4") }

        assertTrue(result)
    }

    @Test
    fun `deleteFile requires connection`() {
        val fresh = SftpFileClient(context, sshClientFactory = { sshClient })

        val t = runCatching { runBlocking { fresh.deleteFile("v.mp4") } }.exceptionOrNull()

        assertTrue("expected SyncException but was ${t?.javaClass}", t is SyncException)
        assertEquals(SyncErrorCode.NOT_CONNECTED, (t as SyncException).code)
    }

    @Test
    fun `deleteFile rethrows direct CancellationException without wrapping`() {
        connectSuccessfully()
        every { sftpClient.rm(any()) } throws CancellationException("cancelled by test")

        val t = runCatching { runBlocking { client.deleteFile("v.mp4") } }.exceptionOrNull()

        assertTrue(
            "expected CancellationException but was ${t?.javaClass}",
            t is CancellationException
        )
    }

    // ------------------------------------------- recursion active check (directed)

    @Test
    fun `listFiles cancelled mid-recursion does not scan deeper directories`() {
        connectSuccessfully()
        val dirA = mockk<net.schmizz.sshj.sftp.RemoteResourceInfo>()
        val dirB = mockk<net.schmizz.sshj.sftp.RemoteResourceInfo>()
        every { dirA.name } returns "dirA"
        every { dirA.isDirectory } returns true
        every { dirB.name } returns "dirB"
        every { dirB.isDirectory } returns true
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        var dirBLsCalls = 0
        every { sftpClient.ls("/remote") } returns listOf(dirA)
        every { sftpClient.ls("/remote/dirA") } answers {
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
            listOf(dirB)
        }
        every { sftpClient.ls("/remote/dirB") } answers {
            dirBLsCalls++
            emptyList<net.schmizz.sshj.sftp.RemoteResourceInfo>()
        }

        val terminal = awaitTerminalAfterCancel(started, release) { client.listFiles("/remote") }

        assertCancelled(terminal)
        // The entry whose parent scan straddled the cancellation must never be touched.
        assertEquals(0, dirBLsCalls)
    }
}

private fun assertResetClose(
    stubNetwork: () -> Unit,
    sshClient: net.schmizz.sshj.SSHClient,
    client: SftpFileClient,
    version: String?,
    expected: SyncErrorCode,
) = runBlocking {
    stubNetwork()
    val transport = mockk<Transport>(relaxed = true)
    every { transport.serverVersion } returns version
    every { sshClient.transport } returns transport
    val failure = TransportException(SocketException("Connection reset"))
    every { sshClient.connect(any<String>(), any<Int>()) } throws failure
    val src = SyncSource(
        name = "s", protocol = SyncProtocol.SFTP, host = "host", port = 22, username = "u", password = "p",
    )
    val error = runCatching { client.connect(src, "/remote") }.exceptionOrNull() as SyncException
    assertEquals(expected, error.code)
    assertEquals(SyncOperation.CONNECT, error.operation)
    assertTrue(error.cause === failure)
    verify(exactly = 0) { sshClient.authPassword(any<String>(), any<String>()) }
    verify(exactly = 1) { sshClient.disconnect() }
}

private fun stubSshHandshakeState(
    sshClient: net.schmizz.sshj.SSHClient,
    version: String? = null,
    preIdentSioobe: Boolean = false,
    sawEof: Boolean = false,
) {
    val transport = mockk<Transport>(relaxed = true)
    if (preIdentSioobe) {
        every { transport.serverVersion } throws StringIndexOutOfBoundsException("begin 8, end 0")
    } else {
        every { transport.serverVersion } returns version
    }
    every { sshClient.transport } returns transport
    every { sshClient.socket } returns object : EofTrackingSocket() {
        override val sawEof: Boolean get() = sawEof
    }
}

private fun s13NonMatchingExpectations(
    identificationClose: TransportException,
): List<Triple<TransportException, String?, SyncErrorCode>> = listOf(
    Triple(TransportException(SocketTimeoutException("timed out")), null, SyncErrorCode.TIMEOUT),
    Triple(TransportException(UnknownHostException("nope")), null, SyncErrorCode.TIMEOUT),
    Triple(
        TransportException(DisconnectReason.CONNECTION_LOST, "lost", SocketException("reset")),
        null,
        SyncErrorCode.UNKNOWN,
    ),
    Triple(
        TransportException(TransportException(DisconnectReason.HOST_KEY_NOT_VERIFIABLE)),
        null,
        SyncErrorCode.UNKNOWN,
    ),
    Triple(
        TransportException(DisconnectReason.KEY_EXCHANGE_FAILED, "kex", TransportException("inner")),
        null,
        SyncErrorCode.UNKNOWN,
    ),
    Triple(TransportException(IOException("plain")), null, SyncErrorCode.UNKNOWN),
    Triple(TransportException(SSHException("inner")), null, SyncErrorCode.UNKNOWN),
    Triple(TransportException(identificationClose), null, SyncErrorCode.UNKNOWN),
    Triple(TransportException("Broken transport; encountered EOF"), "OpenSSH_9.0", SyncErrorCode.UNKNOWN),
)
