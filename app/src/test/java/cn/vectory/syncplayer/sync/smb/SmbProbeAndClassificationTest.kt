package cn.vectory.syncplayer.sync.smb

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.sync.RemotePresence
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import jcifs.CIFSContext
import jcifs.smb.NtStatus
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbAuthException
import jcifs.smb.SmbException
import jcifs.smb.SmbFile
import jcifs.util.transport.ConnectionTimeoutException
import jcifs.util.transport.TransportException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Regression tests for SMB root probing (S2, S3) and cause-chain exception classification (S4).
 *
 * Exception chains match real jcifs-ng 2.1.10 behavior observed against real Samba (127.0.0.1:1445).
 * Asserts exception types, [SyncErrorCode], [SyncOperation], and seam call counts only — never UI text.
 */
class SmbProbeAndClassificationTest {

    private val context = mockk<Context>(relaxed = true)
    private val fileFactory = mockk<SmbFileFactory>()
    private val createdContexts = mutableListOf<CIFSContext>()
    private val contextFactory = SmbContextFactory { _: Properties, _: NtlmPasswordAuthenticator ->
        mockk<CIFSContext>(relaxed = true).also { createdContexts += it }
    }
    private val client = SmbFileClient(
        context = context,
        smbFileFactory = fileFactory,
        smbContextFactory = contextFactory
    )
    private val inlineClient = SmbFileClient(
        context = context,
        smbFileFactory = fileFactory,
        smbContextFactory = contextFactory,
        ioDispatcher = UnconfinedTestDispatcher()
    )

    private val ipSource = SyncSource(
        name = "smb-ip",
        protocol = SyncProtocol.SMB,
        host = "127.0.0.1:1445",
        port = 445,
        username = "test",
        password = "p"
    )

    private val unknownHostSource = SyncSource(
        name = "smb-bad-host",
        protocol = SyncProtocol.SMB,
        host = "no-such-host-xyz.invalid",
        port = 445,
        username = "test",
        password = "p"
    )

    private fun stubNetworkOk() {
        val cm = mockk<ConnectivityManager>()
        val network = mockk<android.net.Network>()
        val caps = mockk<NetworkCapabilities>()
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        every { cm.activeNetwork } returns network
        every { cm.getNetworkCapabilities(network) } returns caps
        every { caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
    }

    private fun newSmbAuthException(ntStatus: Int = NtStatus.NT_STATUS_LOGON_FAILURE): SmbAuthException {
        val ctor = SmbAuthException::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType)
        ctor.isAccessible = true
        return ctor.newInstance(ntStatus)
    }

    private fun connectRefusedChain(): SmbException = SmbException(
        "Failed to connect: 0.0.0.0<00>/127.0.0.1",
        TransportException(ConnectException("Connection refused"))
    )

    private fun unknownHostChain(): SmbException = SmbException(
        "Failed to connect to server",
        UnknownHostException("no-such-host-xyz.invalid")
    )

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

    // ------------------------------------------------------------- S4: cause-chain classification

    @Test
    fun `S4 share probe classifies SmbException wrapping ConnectException as CONNECTION_REFUSED`() =
        runBlocking {
            stubNetworkOk()
            val dir = mockk<SmbFile>(relaxed = true)
            every { fileFactory.create("smb://127.0.0.1:1445/media/player/", any()) } returns dir
            every { dir.exists() } throws connectRefusedChain()

            val thrown = runCatching { client.connect(ipSource, "/media/player") }.exceptionOrNull()

            assertTrue("expected SyncException, got $thrown", thrown is SyncException)
            assertEquals(SyncErrorCode.CONNECTION_REFUSED, (thrown as SyncException).code)
            assertEquals(SyncOperation.CONNECT, thrown.operation)
        }

    @Test
    fun `S4 share probe classifies SmbException wrapping UnknownHostException as UNKNOWN_HOST`() = runBlocking {
        stubNetworkOk()
        val dir = mockk<SmbFile>(relaxed = true)
        every { fileFactory.create("smb://no-such-host-xyz.invalid/media/player/", any()) } returns dir
        every { dir.exists() } throws unknownHostChain()

        val thrown = runCatching { client.connect(unknownHostSource, "/media/player") }.exceptionOrNull()

        assertTrue("expected SyncException, got $thrown", thrown is SyncException)
        assertEquals(SyncErrorCode.UNKNOWN_HOST, (thrown as SyncException).code)
        assertEquals(SyncOperation.CONNECT, thrown.operation)
    }

    @Test
    fun `S4 share probe classifies SmbException wrapping SocketTimeoutException as TIMEOUT`() = runBlocking {
        stubNetworkOk()
        val dir = mockk<SmbFile>(relaxed = true)
        every { fileFactory.create("smb://127.0.0.1:1445/media/player/", any()) } returns dir
        every { dir.exists() } throws SmbException(
            "Failed to connect to server",
            TransportException(SocketTimeoutException("timed out"))
        )

        val thrown = runCatching { client.connect(ipSource, "/media/player") }.exceptionOrNull()

        assertTrue("expected SyncException, got $thrown", thrown is SyncException)
        assertEquals(SyncErrorCode.TIMEOUT, (thrown as SyncException).code)
    }

    @Test
    fun `S4 wrapped SmbAuthException inside outer SmbException classifies as AUTHENTICATION_FAILED`() = runBlocking {
        stubNetworkOk()
        val dir = mockk<SmbFile>(relaxed = true)
        every { fileFactory.create("smb://127.0.0.1:1445/media/", any()) } returns dir
        every { dir.exists() } throws SmbException("wrapper", newSmbAuthException())

        val thrown = runCatching { client.connect(ipSource, "/media") }.exceptionOrNull()

        assertTrue("expected SyncException, got $thrown", thrown is SyncException)
        assertEquals(SyncErrorCode.AUTHENTICATION_FAILED, (thrown as SyncException).code)
    }

    @Test
    fun `S4 wrapped SmbException with NT_STATUS_ACCESS_DENIED inside IOException classifies as ACCESS_DENIED`() =
        runBlocking {
            stubNetworkOk()
            val dir = mockk<SmbFile>(relaxed = true)
            every { fileFactory.create("smb://127.0.0.1:1445/media/", any()) } returns dir
            every { dir.exists() } throws IOException(
                "outer",
                SmbException(NtStatus.NT_STATUS_ACCESS_DENIED, true)
            )

            val thrown = runCatching { client.connect(ipSource, "/media") }.exceptionOrNull()

            assertTrue("expected SyncException, got $thrown", thrown is SyncException)
            assertEquals(SyncErrorCode.ACCESS_DENIED, (thrown as SyncException).code)
        }

    @Test
    fun `S4 cause chain finds ConnectException at exact 16-node bound`() = runBlocking {
        stubNetworkOk()
        val dir = mockk<SmbFile>(relaxed = true)
        every { fileFactory.create("smb://127.0.0.1:1445/media/", any()) } returns dir
        // 15 wrappers + ConnectException = 16 nodes (indices 0..15).
        // inlineClient avoids coroutine stack-trace recovery copying IOException across threads.
        var chain: Throwable = ConnectException("refused")
        repeat(15) { i -> chain = IOException("wrap-$i", chain) }
        every { dir.exists() } throws chain

        val thrown = runCatching { inlineClient.connect(ipSource, "/media") }.exceptionOrNull()

        assertTrue("expected SyncException, got $thrown", thrown is SyncException)
        assertEquals(SyncErrorCode.CONNECTION_REFUSED, (thrown as SyncException).code)
    }

    @Test
    fun `S4 listDirectories classifies wrapped ConnectException as CONNECTION_REFUSED`() = runBlocking {
        stubNetworkOk()
        val dir = mockk<SmbFile>(relaxed = true)
        every { fileFactory.create("smb://127.0.0.1:1445/media/", any()) } returns dir
        every { dir.exists() } returns true
        every { dir.isDirectory } returns true
        client.connect(ipSource, "/media")
        every { dir.listFiles() } throws connectRefusedChain()

        val thrown = runCatching { client.listDirectories("media") }.exceptionOrNull()

        assertTrue("expected SyncException, got $thrown", thrown is SyncException)
        assertEquals(SyncErrorCode.CONNECTION_REFUSED, (thrown as SyncException).code)
        assertEquals(SyncOperation.BROWSE, thrown.operation)
    }

    // ------------------------------------------------------------- S3: root unknown host

    @Test
    fun `S3 root testConnection with unresolvable hostname throws UNKNOWN_HOST instead of PATH_NOT_FOUND`() =
        runBlocking {
            stubNetworkOk()
            val root = mockk<SmbFile>()
            every { fileFactory.create("smb://no-such-host-xyz.invalid/", any()) } returns root
            // Real jcifs-ng root.exists() swallows UnknownHostException and returns false;
            // root.connect() throws SmbException(UnknownHostException).
            every { root.exists() } returns false
            every { root.connect() } throws unknownHostChain()

            val thrown = runCatching { client.testConnection(unknownHostSource, "/") }.exceptionOrNull()

            assertTrue("expected SyncException, got $thrown", thrown is SyncException)
            assertEquals(SyncErrorCode.UNKNOWN_HOST, (thrown as SyncException).code)
            assertEquals(SyncOperation.CONNECT, thrown.operation)
            verify(exactly = 1) { root.connect() }
            verify(exactly = 0) { root.exists() }
            assertEquals(1, createdContexts.size)
            verify(exactly = 1) { createdContexts.single().close() }
        }

    // ------------------------------------------------------------- S2: root authentication & reachability

    @Test
    fun `S2 root testConnection with wrong password throws AUTHENTICATION_FAILED even when exists returns true`() =
        runBlocking {
            stubNetworkOk()
            val root = mockk<SmbFile>()
            every { fileFactory.create("smb://127.0.0.1:1445/", any()) } returns root
            // Real jcifs-ng root.exists() returns true for IP literals without opening TCP;
            // root.connect() performs NEGOTIATE + SESSION_SETUP and throws SmbAuthException.
            every { root.exists() } returns true
            every { root.connect() } throws newSmbAuthException(NtStatus.NT_STATUS_LOGON_FAILURE)

            val thrown = runCatching { client.testConnection(ipSource, "/") }.exceptionOrNull()

            assertTrue("expected SyncException, got $thrown", thrown is SyncException)
            assertEquals(SyncErrorCode.AUTHENTICATION_FAILED, (thrown as SyncException).code)
            assertEquals(SyncOperation.CONNECT, thrown.operation)
            verify(exactly = 1) { root.connect() }
            verify(exactly = 0) { root.exists() }
            assertEquals(1, createdContexts.size)
            verify(exactly = 1) { createdContexts.single().close() }
        }

    @Test
    fun `S2 root testConnection with stopped server throws CONNECTION_REFUSED even when exists returns true`() =
        runBlocking {
            stubNetworkOk()
            val root = mockk<SmbFile>()
            every { fileFactory.create("smb://127.0.0.1:1445/", any()) } returns root
            every { root.exists() } returns true
            every { root.connect() } throws connectRefusedChain()

            val thrown = runCatching { client.testConnection(ipSource, "/") }.exceptionOrNull()

            assertTrue("expected SyncException, got $thrown", thrown is SyncException)
            assertEquals(SyncErrorCode.CONNECTION_REFUSED, (thrown as SyncException).code)
            assertEquals(SyncOperation.CONNECT, thrown.operation)
            verify(exactly = 1) { root.connect() }
            verify(exactly = 0) { root.exists() }
            assertEquals(1, createdContexts.size)
            verify(exactly = 1) { createdContexts.single().close() }
        }

    @Test
    fun `S2 root testConnection invokes connect without enumerating shares or directory entries`() = runBlocking {
        stubNetworkOk()
        val root = mockk<SmbFile>()
        every { fileFactory.create("smb://127.0.0.1:1445/", any()) } returns root
        every { root.connect() } just Runs
        every { root.exists() } returns true

        val ok = client.testConnection(ipSource, "/")

        assertTrue(ok)
        verify(exactly = 1) { root.connect() }
        verify(exactly = 0) { root.exists() }
        verify(exactly = 0) { root.listFiles() }
        assertEquals(1, createdContexts.size)
        verify(exactly = 1) { createdContexts.single().close() }
    }

    // ------------------------------------------------------------- classification boundaries & guards

    @Test
    fun `outermost explicit NT status is not overridden by inner ConnectException`() = runBlocking {
        stubNetworkOk()
        val dir = mockk<SmbFile>(relaxed = true)
        every { fileFactory.create("smb://127.0.0.1:1445/media/", any()) } returns dir
        every { dir.exists() } throws SmbException(
            NtStatus.NT_STATUS_ACCESS_DENIED,
            ConnectException("refused")
        )

        val thrown = runCatching { client.connect(ipSource, "/media") }.exceptionOrNull()

        assertEquals(SyncErrorCode.ACCESS_DENIED, (thrown as SyncException).code)
    }

    @Test
    fun `outermost SmbAuthException is not overridden by inner ConnectException`() = runBlocking {
        stubNetworkOk()
        val dir = mockk<SmbFile>(relaxed = true)
        every { fileFactory.create("smb://127.0.0.1:1445/media/", any()) } returns dir
        val authCtor = SmbAuthException::class.java.getDeclaredConstructor(
            String::class.java,
            Throwable::class.java
        )
        authCtor.isAccessible = true
        every { dir.exists() } throws authCtor.newInstance("auth", ConnectException("refused"))

        val thrown = runCatching { client.connect(ipSource, "/media") }.exceptionOrNull()

        assertEquals(SyncErrorCode.AUTHENTICATION_FAILED, (thrown as SyncException).code)
    }

    @Test
    fun `cause chain beyond 16 nodes stops walking and falls back to UNKNOWN`() = runBlocking {
        stubNetworkOk()
        val dir = mockk<SmbFile>(relaxed = true)
        every { fileFactory.create("smb://127.0.0.1:1445/media/", any()) } returns dir
        // 16 wrappers + ConnectException = 17 nodes (ConnectException at index 16, outside 0..15).
        var chain: Throwable = ConnectException("refused")
        repeat(16) { i -> chain = IOException("wrap-$i", chain) }
        every { dir.exists() } throws chain

        val thrown = runCatching { inlineClient.connect(ipSource, "/media") }.exceptionOrNull()

        assertEquals(SyncErrorCode.UNKNOWN, (thrown as SyncException).code)
    }

    @Test
    fun `cyclic cause chain terminates safely and returns UNKNOWN`() = runBlocking {
        stubNetworkOk()
        val dir = mockk<SmbFile>(relaxed = true)
        every { fileFactory.create("smb://127.0.0.1:1445/media/", any()) } returns dir
        val a = IOException("a")
        val b = IOException("b", a)
        a.initCause(b)
        every { dir.exists() } throws a

        val thrown = runCatching { client.connect(ipSource, "/media") }.exceptionOrNull()

        assertEquals(SyncErrorCode.UNKNOWN, (thrown as SyncException).code)
    }

    @Test
    fun `legacy English phrase fallback remains active on outermost SmbException only`() = runBlocking {
        stubNetworkOk()
        val dir = mockk<SmbFile>(relaxed = true)
        every { fileFactory.create("smb://127.0.0.1:1445/media/", any()) } returns dir

        every { dir.exists() } throws SmbException("bad network name")
        val outerPhrase = runCatching { client.connect(ipSource, "/media") }.exceptionOrNull()
        assertEquals(SyncErrorCode.PATH_NOT_FOUND, (outerPhrase as SyncException).code)

        every { dir.exists() } throws IOException("outer", SmbException("not found"))
        val innerPhrase = runCatching { client.connect(ipSource, "/media") }.exceptionOrNull()
        assertEquals(SyncErrorCode.UNKNOWN, (innerPhrase as SyncException).code)
    }

    @Test
    fun `probePresence classifies wrapped ConnectException as CONNECTION_REFUSED`() = runBlocking {
        stubNetworkOk()
        val root = mockk<SmbFile>(relaxed = true)
        val target = mockk<SmbFile>(relaxed = true)
        every { fileFactory.create("smb://127.0.0.1:1445/media/", any()) } returns root
        every { fileFactory.create("smb://127.0.0.1:1445/media/clip.mp4", any()) } returns target
        every { root.exists() } returns true
        every { target.inputStream } throws connectRefusedChain()
        client.connect(ipSource, "/media")

        val presence = client.probePresence("clip.mp4")

        assertEquals(RemotePresence.Unknown(SyncErrorCode.CONNECTION_REFUSED), presence)
    }

    // ------------------------------------------------------------- S13: peer closes right after accepting

    /**
     * jcifs-ng 2.1.10: the TCP connect succeeds and the peer closes during NEGOTIATE.
     * `SmbTransportImpl.negotiatePeek()` raises `IOException("transport closed in negotiate")`;
     * `Transport.run()` turns it into a TransportException and `SmbTransportImpl.ensureConnected()`
     * wraps that in `SmbException("Failed to connect: " + address, cause)` — the chain carries no
     * ConnectException / timeout / NT status signal, only this wrapper.
     */
    private fun negotiateCloseChain(): SmbException = SmbException(
        "Failed to connect: 0.0.0.0<00>/127.0.0.1",
        TransportException(IOException("transport closed in negotiate"))
    )

    /** Same peer behaviour, reset variant: the transport sees the socket exception instead of the EOF. */
    private fun negotiateResetChain(): SmbException = SmbException(
        "Failed to connect: 0.0.0.0<00>/127.0.0.1",
        TransportException(SocketException("Connection reset"))
    )

    // The share probe sees the reset variant here; the root probe below sees the graceful close.
    @Test
    fun `S13 share probe reports a peer that resets right after accepting as CONNECTION_REFUSED`() =
        runBlocking {
            stubNetworkOk()
            val dir = mockk<SmbFile>(relaxed = true)
            every { fileFactory.create("smb://127.0.0.1:1445/media/", any()) } returns dir
            every { dir.exists() } throws negotiateResetChain()

            val thrown = runCatching { client.connect(ipSource, "/media") }.exceptionOrNull()

            assertTrue("expected SyncException, got $thrown", thrown is SyncException)
            assertEquals(SyncErrorCode.CONNECTION_REFUSED, (thrown as SyncException).code)
            assertEquals(SyncOperation.CONNECT, thrown.operation)
        }

    @Test
    fun `S13 root testConnection reports a peer that closes right after accepting as CONNECTION_REFUSED`() =
        runBlocking {
            stubNetworkOk()
            val root = mockk<SmbFile>()
            every { fileFactory.create("smb://127.0.0.1:1445/", any()) } returns root
            every { root.exists() } returns true
            every { root.connect() } throws negotiateCloseChain()

            val thrown = runCatching { client.testConnection(ipSource, "/") }.exceptionOrNull()

            assertTrue("expected SyncException, got $thrown", thrown is SyncException)
            assertEquals(SyncErrorCode.CONNECTION_REFUSED, (thrown as SyncException).code)
            assertEquals(SyncOperation.CONNECT, thrown.operation)
            verify(exactly = 1) { root.connect() }
            verify(exactly = 0) { root.exists() }
            assertEquals(1, createdContexts.size)
            verify(exactly = 1) { createdContexts.single().close() }
        }

    // Sol R1 MINOR 2: `Transport.run()` wraps whatever `doConnect()` raised and `ensureConnected()`
    // wraps that again, so the outer wrapper alone proves nothing. An incompatible NEGOTIATE reply
    // is an `SmbException` at the position the disconnects occupy: a protocol response did arrive.
    // The tree wrapper `connectWrapException()` builds and the generic I/O it wraps carry no
    // disconnect evidence either (an existing `SmbException` passes through it untouched).
    @Test
    fun `S13 connect wrapper without a NEGOTIATE disconnect stays UNKNOWN`() = runBlocking {
        stubNetworkOk()
        val dir = mockk<SmbFile>(relaxed = true)
        every { fileFactory.create("smb://127.0.0.1:1445/media/", any()) } returns dir
        val wrapper = "Failed to connect: 0.0.0.0<00>/127.0.0.1"
        val codes = listOf(
            SmbException(wrapper, TransportException(SmbException("This client is not compatible with the server."))),
            SmbException("Failed to connect to server", IOException("plain")),
            SmbException("Failed to connect to server", SocketException("Connection reset"))
        ).map {
            every { dir.exists() } throws it
            (runCatching { client.connect(ipSource, "/media") }.exceptionOrNull() as SyncException).code
        }

        assertEquals(List(3) { SyncErrorCode.UNKNOWN }, codes)
    }

    @Test
    fun `S13 typed causes under the connect wrapper keep their own codes`() = runBlocking {
        stubNetworkOk()
        val dir = mockk<SmbFile>(relaxed = true)
        every { fileFactory.create("smb://127.0.0.1:1445/media/", any()) } returns dir
        val expectations = listOf(
            newSmbAuthException() to SyncErrorCode.AUTHENTICATION_FAILED,
            SmbException(NtStatus.NT_STATUS_LOGON_FAILURE, true) to SyncErrorCode.AUTHENTICATION_FAILED,
            ConnectionTimeoutException("timeout") to SyncErrorCode.TIMEOUT,
            SocketTimeoutException("timed out") to SyncErrorCode.TIMEOUT,
            UnknownHostException("no-such-host-xyz.invalid") to SyncErrorCode.UNKNOWN_HOST,
            ConnectException("Connection refused") to SyncErrorCode.CONNECTION_REFUSED
        )

        val codes = expectations.map { (cause, _) ->
            every { dir.exists() } throws SmbException("Failed to connect: 0.0.0.0<00>/127.0.0.1", cause)
            (runCatching { client.connect(ipSource, "/media") }.exceptionOrNull() as SyncException).code
        }

        assertEquals(expectations.map { it.second }, codes)
    }

    @Test
    fun `S13 SmbException without an outermost connect wrapper stays UNKNOWN`() = runBlocking {
        stubNetworkOk()
        val dir = mockk<SmbFile>(relaxed = true)
        every { fileFactory.create("smb://127.0.0.1:1445/media/", any()) } returns dir

        every { dir.exists() } throws SmbException("tree connect failed", IOException("x"))
        val noWrapper = runCatching { client.connect(ipSource, "/media") }.exceptionOrNull()
        assertEquals(SyncErrorCode.UNKNOWN, (noWrapper as SyncException).code)

        every { dir.exists() } throws IOException("outer", negotiateCloseChain())
        val innerWrapper = runCatching { client.connect(ipSource, "/media") }.exceptionOrNull()
        assertEquals(SyncErrorCode.UNKNOWN, (innerWrapper as SyncException).code)
    }

    // ------------------------------------------------------------- R2: single connect probe & cancellation

    @Test
    fun `R3 cancellation during network preflight delivers CE without creating a connection`() {
        val cm = mockk<ConnectivityManager>()
        val network = mockk<android.net.Network>()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        every { cm.activeNetwork } returns network
        every { cm.getNetworkCapabilities(network) } answers {
            started.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            null
        }

        val thrown = awaitTerminalAfterCancel(started, release) { inlineClient.connect(ipSource, "/") }

        assertTrue(thrown is CancellationException)
        verify(exactly = 0) { fileFactory.create(any(), any()) }
        assertEquals(0, createdContexts.size)
    }

    @Test
    fun `R3 cancellation during root file creation skips connect and closes context once`() {
        stubNetworkOk()
        val root = mockk<SmbFile>(relaxed = true)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { fileFactory.create("smb://127.0.0.1:1445/", any()) } answers {
            started.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            root
        }

        val thrown = awaitTerminalAfterCancel(started, release) { inlineClient.connect(ipSource, "/") }

        assertTrue(thrown is CancellationException)
        verify(exactly = 0) { root.connect() }
        verify(exactly = 0) { root.exists() }
        assertEquals(1, createdContexts.size)
        verify(exactly = 1) { createdContexts.single().close() }
    }

    @Test
    fun `R2 root connect cancelled while blocking delivers CE without calling exists when exists returns false`() =
        runBlocking {
            stubNetworkOk()
            val root = mockk<SmbFile>()
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            every { fileFactory.create("smb://127.0.0.1:1445/", any()) } returns root
            every { root.exists() } returns false
            every { root.connect() } answers {
                started.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "connect seam was never released" }
            }

            val thrown = awaitTerminalAfterCancel(started, release) { client.connect(ipSource, "/") }

            assertTrue("expected CancellationException, got $thrown", thrown is CancellationException)
            verify(exactly = 1) { root.connect() }
            verify(exactly = 0) { root.exists() }
            assertEquals(1, createdContexts.size)
            verify(exactly = 1) { createdContexts.single().close() }
            client.disconnect()
            verify(exactly = 1) { createdContexts.single().close() }
            val browseError = runCatching { client.listShares() }.exceptionOrNull()
            assertEquals(SyncErrorCode.NOT_CONNECTED, (browseError as SyncException).code)
        }

    @Test
    fun `R2 root connect cancelled while blocking skips exists even when exists returns true`() = runBlocking {
        stubNetworkOk()
        val root = mockk<SmbFile>()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { fileFactory.create("smb://127.0.0.1:1445/", any()) } returns root
        every { root.exists() } returns true
        every { root.connect() } answers {
            started.countDown()
            check(release.await(10, TimeUnit.SECONDS)) { "connect seam was never released" }
        }

        val thrown = awaitTerminalAfterCancel(started, release) { client.connect(ipSource, "/") }

        assertTrue("expected CancellationException, got $thrown", thrown is CancellationException)
        verify(exactly = 1) { root.connect() }
        verify(exactly = 0) { root.exists() }
        assertEquals(1, createdContexts.size)
        verify(exactly = 1) { createdContexts.single().close() }
        client.disconnect()
        verify(exactly = 1) { createdContexts.single().close() }
    }

    @Test
    fun `R2 root connect cancelled between normal return and publish delivers CE without publishing`() =
        runBlocking {
            stubNetworkOk()
            val callerScheduler = TestCoroutineScheduler()
            val ioScheduler = TestCoroutineScheduler()
            val dispatched = SmbFileClient(
                context = context,
                smbFileFactory = fileFactory,
                smbContextFactory = contextFactory,
                ioDispatcher = StandardTestDispatcher(ioScheduler)
            )
            val root = mockk<SmbFile>()
            every { fileFactory.create("smb://127.0.0.1:1445/", any()) } returns root
            every { root.connect() } just Runs
            every { root.exists() } returns true
            val outcome = CompletableDeferred<Throwable?>()

            val caller = CoroutineScope(StandardTestDispatcher(callerScheduler) + Job()).launch {
                outcome.complete(runCatching { dispatched.connect(ipSource, "/") }.exceptionOrNull())
            }
            callerScheduler.runCurrent()
            // Root probe completes normally while caller is still active; caller has not resumed to publish yet.
            ioScheduler.runCurrent()
            verify(exactly = 1) { root.connect() }
            assertFalse(outcome.isCompleted)

            // Cancel strictly between connect() normal return and field publication.
            caller.cancel()
            callerScheduler.runCurrent()
            ioScheduler.advanceUntilIdle()
            callerScheduler.advanceUntilIdle()

            val thrown = outcome.await()
            assertTrue("expected CancellationException, got $thrown", thrown is CancellationException)
            verify(exactly = 0) { root.exists() }
            assertEquals(1, createdContexts.size)
            verify(exactly = 1) { createdContexts.single().close() }
            val disconnectJob = CoroutineScope(Dispatchers.Unconfined + Job()).launch { dispatched.disconnect() }
            ioScheduler.advanceUntilIdle()
            assertTrue(disconnectJob.isCompleted)
            verify(exactly = 1) { createdContexts.single().close() }
            val browseError = CompletableDeferred<Throwable?>()
            CoroutineScope(Dispatchers.Unconfined + Job()).launch {
                browseError.complete(runCatching { dispatched.listShares() }.exceptionOrNull())
            }
            ioScheduler.advanceUntilIdle()
            assertEquals(SyncErrorCode.NOT_CONNECTED, (browseError.await() as SyncException).code)
        }

    @Test
    fun `R2 root probe succeeds via connect alone even when exists would return false`() = runBlocking {
        stubNetworkOk()
        val root = mockk<SmbFile>()
        every { fileFactory.create("smb://127.0.0.1:1445/", any()) } returns root
        every { root.connect() } just Runs
        every { root.exists() } returns false

        val result = runCatching { client.testConnection(ipSource, "/") }

        assertTrue(result.isSuccess)
        assertEquals(true, result.getOrNull())
        verify(exactly = 1) { root.connect() }
        verify(exactly = 0) { root.exists() }
        verify(exactly = 0) { root.listFiles() }
        assertEquals(1, createdContexts.size)
        verify(exactly = 1) { createdContexts.single().close() }
    }

    @Test
    fun `R2 root probe success invokes connect once and exists zero times`() = runBlocking {
        stubNetworkOk()
        val root = mockk<SmbFile>()
        every { fileFactory.create("smb://127.0.0.1:1445/", any()) } returns root
        every { root.connect() } just Runs
        every { root.exists() } returns true

        client.connect(ipSource, "/")
        client.disconnect()

        verify(exactly = 1) { root.connect() }
        verify(exactly = 0) { root.exists() }
        verify(exactly = 0) { root.listFiles() }
        assertEquals(1, createdContexts.size)
        verify(exactly = 1) { createdContexts.single().close() }
    }

    @Test
    fun `R2 root connect throwing ConnectException classifies as CONNECTION_REFUSED without calling exists`() =
        runBlocking {
            stubNetworkOk()
            val root = mockk<SmbFile>()
            every { fileFactory.create("smb://127.0.0.1:1445/", any()) } returns root
            every { root.connect() } throws ConnectException("refused")
            every { root.exists() } returns true

            val thrown = runCatching { client.connect(ipSource, "/") }.exceptionOrNull()

            assertTrue("expected SyncException, got $thrown", thrown is SyncException)
            assertEquals(SyncErrorCode.CONNECTION_REFUSED, (thrown as SyncException).code)
            assertEquals(SyncOperation.CONNECT, thrown.operation)
            verify(exactly = 1) { root.connect() }
            verify(exactly = 0) { root.exists() }
            assertEquals(1, createdContexts.size)
            verify(exactly = 1) { createdContexts.single().close() }
            client.disconnect()
            verify(exactly = 1) { createdContexts.single().close() }
        }

    @Test
    fun `R2 root connect throwing SmbAuthException classifies as AUTHENTICATION_FAILED without calling exists`() =
        runBlocking {
            stubNetworkOk()
            val root = mockk<SmbFile>()
            every { fileFactory.create("smb://127.0.0.1:1445/", any()) } returns root
            every { root.connect() } throws newSmbAuthException(NtStatus.NT_STATUS_LOGON_FAILURE)
            every { root.exists() } returns true

            val thrown = runCatching { client.connect(ipSource, "/") }.exceptionOrNull()

            assertTrue("expected SyncException, got $thrown", thrown is SyncException)
            assertEquals(SyncErrorCode.AUTHENTICATION_FAILED, (thrown as SyncException).code)
            assertEquals(SyncOperation.CONNECT, thrown.operation)
            verify(exactly = 1) { root.connect() }
            verify(exactly = 0) { root.exists() }
            assertEquals(1, createdContexts.size)
            verify(exactly = 1) { createdContexts.single().close() }
            client.disconnect()
            verify(exactly = 1) { createdContexts.single().close() }
        }
}
