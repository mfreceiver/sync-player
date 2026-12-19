package cn.vectory.syncplayer.sync.smb

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import io.mockk.every
import io.mockk.mockk
import jcifs.CIFSContext
import jcifs.CIFSException
import jcifs.internal.SMBProtocolDecodingException
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbException
import jcifs.smb.SmbFile
import jcifs.util.transport.TransportException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.BindException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.util.Properties
import java.util.concurrent.atomic.AtomicInteger

/**
 * Narrowed NEGOTIATE disconnect evidence tests for [SmbFileClient] (S13 round 3).
 *
 * Kept separate from [SmbProbeAndClassificationTest] to stay within detekt's LargeClass budget.
 * Asserts [SyncErrorCode], [SyncOperation], and read counts only — never user-facing copy.
 */
class SmbNegotiateDisconnectEvidenceTest {

    private val context = mockk<Context>(relaxed = true)
    private val fileFactory = mockk<SmbFileFactory>()
    private val contextFactory = SmbContextFactory { _: Properties, _: NtlmPasswordAuthenticator ->
        mockk<CIFSContext>(relaxed = true)
    }
    private val client = SmbFileClient(
        context = context,
        smbFileFactory = fileFactory,
        smbContextFactory = contextFactory
    )

    private val source = SyncSource(
        name = "smb-ip",
        protocol = SyncProtocol.SMB,
        host = "10.0.0.1",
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

    private fun negotiateWrapper(inner: Throwable): SmbException = SmbException(
        "Failed to connect: 10.0.0.1",
        TransportException(inner)
    )

    private fun connectAndStubDownload(failureOnSecondRead: Throwable): AtomicInteger {
        stubNetworkOk()
        val shareDir = mockk<SmbFile>(relaxed = true)
        every { fileFactory.create("smb://10.0.0.1/media/", any()) } returns shareDir
        every { shareDir.exists() } returns true
        runBlocking { client.connect(source, "/media") }

        val reads = AtomicInteger()
        val stream = object : InputStream() {
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (reads.incrementAndGet() == 1) return 8
                throw failureOnSecondRead
            }
        }
        val remoteFile = mockk<SmbFile>(relaxed = true)
        every { fileFactory.create("smb://10.0.0.1/media/clip.mp4", any()) } returns remoteFile
        every { remoteFile.exists() } returns true
        every { remoteFile.length() } returns 16L
        every { remoteFile.inputStream } returns stream
        return reads
    }

    @Test
    fun `S13 invalid payload size under connect wrapper stays UNKNOWN`() = runBlocking {
        stubNetworkOk()
        val dir = mockk<SmbFile>(relaxed = true)
        every { fileFactory.create("smb://10.0.0.1/media/", any()) } returns dir
        every { dir.exists() } throws negotiateWrapper(IOException("Invalid payload size: 70000"))

        val thrown = runCatching { client.connect(source, "/media") }.exceptionOrNull() as SyncException

        assertEquals(SyncErrorCode.UNKNOWN, thrown.code)
        assertEquals(SyncOperation.CONNECT, thrown.operation)
    }

    @Test
    fun `S13 protocol decoding and CIFS exceptions under connect wrapper stay UNKNOWN`() = runBlocking {
        stubNetworkOk()
        val dir = mockk<SmbFile>(relaxed = true)
        every { fileFactory.create("smb://10.0.0.1/media/", any()) } returns dir
        val inputs = listOf(
            negotiateWrapper(SMBProtocolDecodingException("Structure size is not 65")),
            negotiateWrapper(CIFSException("Server does not support SMB2")),
            negotiateWrapper(CIFSException("transport closed in negotiate"))
        )

        val results = inputs.map { failure ->
            every { dir.exists() } throws failure
            val thrown = runCatching { client.connect(source, "/media") }.exceptionOrNull() as SyncException
            thrown.code to thrown.operation
        }

        assertEquals(List(inputs.size) { SyncErrorCode.UNKNOWN to SyncOperation.CONNECT }, results)
    }

    @Test
    fun `S13 non-reset socket failure and SocketException subclasses stay UNKNOWN`() = runBlocking {
        stubNetworkOk()
        val dir = mockk<SmbFile>(relaxed = true)
        every { fileFactory.create("smb://10.0.0.1/media/", any()) } returns dir
        val inputs = listOf(
            negotiateWrapper(SocketException("Socket is closed")),
            negotiateWrapper(SocketException()),
            negotiateWrapper(BindException("Connection reset")),
            negotiateWrapper(NoRouteToHostException("No route to host"))
        )

        val results = inputs.map { failure ->
            every { dir.exists() } throws failure
            val thrown = runCatching { client.connect(source, "/media") }.exceptionOrNull() as SyncException
            thrown.code to thrown.operation
        }

        assertEquals(List(inputs.size) { SyncErrorCode.UNKNOWN to SyncOperation.CONNECT }, results)
    }

    @Test
    fun `S13 download scope maps invalid payload size under connect wrapper to DOWNLOAD_FAILED`() =
        runBlocking {
            val reads = connectAndStubDownload(negotiateWrapper(IOException("Invalid payload size: 70000")))

            val thrown = runCatching {
                client.downloadTo("clip.mp4", OutputStream.nullOutputStream(), null)
            }.exceptionOrNull() as SyncException

            assertEquals(SyncErrorCode.DOWNLOAD_FAILED, thrown.code)
            assertEquals(SyncOperation.DOWNLOAD, thrown.operation)
            assertEquals(2, reads.get())
        }

    @Test
    fun `S13 exact SocketException with reset message variants yields CONNECTION_REFUSED`() =
        runBlocking {
            stubNetworkOk()
            val dir = mockk<SmbFile>(relaxed = true)
            every { fileFactory.create("smb://10.0.0.1/media/", any()) } returns dir
            val inputs = listOf(
                negotiateWrapper(SocketException("Connection reset by peer")),
                negotiateWrapper(SocketException("CONNECTION RESET")),
                negotiateWrapper(SocketException("recvfrom failed: ECONNRESET (Connection reset by peer)"))
            )

            val results = inputs.map { failure ->
                every { dir.exists() } throws failure
                val thrown = runCatching { client.connect(source, "/media") }.exceptionOrNull() as SyncException
                thrown.code to thrown.operation
            }

            assertEquals(List(inputs.size) { SyncErrorCode.CONNECTION_REFUSED to SyncOperation.CONNECT }, results)
        }

    @Test
    fun `S13 download scope keeps CONNECTION_REFUSED for genuine NEGOTIATE disconnect on reconnect`() =
        runBlocking {
            val reads = connectAndStubDownload(negotiateWrapper(IOException("transport closed in negotiate")))

            val thrown = runCatching {
                client.downloadTo("clip.mp4", OutputStream.nullOutputStream(), null)
            }.exceptionOrNull() as SyncException

            assertEquals(SyncErrorCode.CONNECTION_REFUSED, thrown.code)
            assertEquals(SyncOperation.DOWNLOAD, thrown.operation)
            assertEquals(2, reads.get())
        }
}
