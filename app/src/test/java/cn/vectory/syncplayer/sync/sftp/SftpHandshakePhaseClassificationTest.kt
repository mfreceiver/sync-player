package cn.vectory.syncplayer.sync.sftp

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.sync.RemotePresence
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.DisconnectReason
import net.schmizz.sshj.common.SSHException
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.transport.Transport
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.OutputStream
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.util.concurrent.atomic.AtomicInteger

/**
 * S17 unit tests for SFTP handshake-close classification through the public [SftpFileClient.connect]
 * entry point (Ruling Section 4.1).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SftpHandshakePhaseClassificationTest {

    private val context = mockk<Context>(relaxed = true)
    private val sshClient = mockk<SSHClient>(relaxed = true)
    private val sftpClient = mockk<SFTPClient>(relaxed = true)
    private val client = SftpFileClient(
        context,
        sshClientFactory = { sshClient },
        ioDispatcher = UnconfinedTestDispatcher(),
    )

    private val source = SyncSource(
        name = "s",
        protocol = SyncProtocol.SFTP,
        host = "host",
        port = 22,
        username = "u",
        password = "p",
    )

    private var tempDir: File? = null

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("sftp-phase-test-").toFile()
        every { context.filesDir } returns tempDir
        stubNetworkOk()
    }

    @After
    fun tearDown() {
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

    private fun stubServerVersion(version: String?) {
        val transport = mockk<Transport>(relaxed = true)
        every { transport.serverVersion } returns version
        every { sshClient.transport } returns transport
    }

    private fun stubEofSocket(sawEof: Boolean): EofTrackingSocket =
        object : EofTrackingSocket() {
            override val sawEof: Boolean get() = sawEof
        }

    private fun stubThrowingEofSocket(throwable: () -> Throwable): EofTrackingSocket =
        object : EofTrackingSocket() {
            override val sawEof: Boolean get() = throw throwable()
        }

    private fun identificationClose(message: String? = "Server closed connection during identification exchange"):
        TransportException = TransportException(TransportException(message))

    private fun resetDuringHandshake(): TransportException =
        TransportException(SocketException("Connection reset"))

    private fun assertConnectResult(failure: Throwable, expected: SyncErrorCode, label: String) = runBlocking {
        every { sshClient.connect(any<String>(), any<Int>()) } throws failure
        val error = runCatching { client.connect(source, "/remote") }.exceptionOrNull() as SyncException
        assertEquals(label, expected, error.code)
        assertEquals(label, SyncOperation.CONNECT, error.operation)
        assertTrue("$label cause", error.cause === failure)
    }

    @Test(timeout = 10_000)
    fun parsedOrUncertainPhaseBlocksBothShapes() = runBlocking {
        val blockedSetups: List<Pair<String, () -> Unit>> = listOf(
            "non-empty" to { stubServerVersion("OpenSSH_9.0") },
            "empty-string" to { stubServerVersion("") },
            "getter-runtime" to {
                val t = mockk<Transport>(relaxed = true)
                every { t.serverVersion } throws IllegalStateException("getter failed")
                every { sshClient.transport } returns t
            },
            "transport-runtime" to {
                every { sshClient.transport } throws IllegalStateException("transport failed")
            },
            "transport-sioobe" to {
                every { sshClient.transport } throws StringIndexOutOfBoundsException("not getter")
            },
            "null-transport" to {
                every { sshClient.transport } returns null
            },
        )

        var attempts = 0
        for ((name, setup) in blockedSetups) {
            for (shapeName in listOf("reset", "eof")) {
                setup()
                every { sshClient.socket } returns stubEofSocket(true)
                val failure = if (shapeName == "reset") resetDuringHandshake() else identificationClose()
                assertConnectResult(failure, SyncErrorCode.UNKNOWN, "$name/$shapeName")
                attempts++
            }
        }

        val allowedSetups: List<Pair<String, () -> Unit>> = listOf(
            "sioobe-getter" to {
                val t = mockk<Transport>(relaxed = true)
                every { t.serverVersion } throws StringIndexOutOfBoundsException("begin 8, end 0")
                every { sshClient.transport } returns t
            },
            "null-version" to { stubServerVersion(null) },
        )
        for ((name, setup) in allowedSetups) {
            setup()
            every { sshClient.socket } returns java.net.Socket()
            assertConnectResult(resetDuringHandshake(), SyncErrorCode.CONNECTION_REFUSED, "$name/reset")
            attempts++
        }

        verify(exactly = 0) { sshClient.authPassword(any<String>(), any<String>()) }
        verify(exactly = attempts) { sshClient.disconnect() }
    }

    @Test(timeout = 10_000)
    fun identEofNeedsAnObservedEnd() = runBlocking {
        val phaseSetups: List<Pair<String, () -> Unit>> = listOf(
            "null" to { stubServerVersion(null) },
            "sioobe" to {
                val t = mockk<Transport>(relaxed = true)
                every { t.serverVersion } throws StringIndexOutOfBoundsException("begin 8, end 0")
                every { sshClient.transport } returns t
            },
        )
        var attempts = 0
        for ((phaseName, setupPhase) in phaseSetups) {
            setupPhase()
            every { sshClient.socket } returns stubEofSocket(true)
            assertConnectResult(identificationClose(), SyncErrorCode.CONNECTION_REFUSED, "$phaseName/eof=true")
            assertConnectResult(identificationClose(""), SyncErrorCode.CONNECTION_REFUSED, "$phaseName/empty-msg")
            assertConnectResult(
                identificationClose("Incorrect identification: line too long: 2d"),
                SyncErrorCode.CONNECTION_REFUSED,
                "$phaseName/swapped-msg",
            )
            assertConnectResult(identificationClose(null), SyncErrorCode.CONNECTION_REFUSED, "$phaseName/null-msg")

            every { sshClient.socket } returns stubEofSocket(false)
            assertConnectResult(identificationClose(), SyncErrorCode.UNKNOWN, "$phaseName/eof=false")

            every { sshClient.socket } returns java.net.Socket()
            assertConnectResult(identificationClose(), SyncErrorCode.UNKNOWN, "$phaseName/plain-socket")

            every { sshClient.socket } throws IllegalStateException("socket unavailable")
            assertConnectResult(identificationClose(), SyncErrorCode.UNKNOWN, "$phaseName/socket-throws")

            every { sshClient.socket } returns stubThrowingEofSocket { IllegalStateException("eof bit failed") }
            assertConnectResult(identificationClose(), SyncErrorCode.UNKNOWN, "$phaseName/sawEof-throws")
            attempts += 8
        }

        // Explicit disconnect reason or extra cause depth stays blocked even with pre-ident + sawEof=true.
        stubServerVersion(null)
        every { sshClient.socket } returns stubEofSocket(true)
        val blockedShapes = listOf(
            TransportException(DisconnectReason.CONNECTION_LOST, "outer", TransportException("inner")),
            TransportException(TransportException(DisconnectReason.PROTOCOL_ERROR)),
            TransportException(TransportException(TransportException("too deep"))),
            TransportException(TransportException(java.io.IOException("inner cause"))),
        )
        blockedShapes.forEachIndexed { idx, failure ->
            assertConnectResult(failure, SyncErrorCode.UNKNOWN, "blocked-shape#$idx")
            attempts++
        }

        verify(exactly = 0) { sshClient.authPassword(any<String>(), any<String>()) }
        verify(exactly = attempts) { sshClient.disconnect() }
    }

    private fun simulateLocalRejectionWrapped() {
        val verifier = slot<HostKeyVerifier>()
        every { sshClient.addHostKeyVerifier(capture(verifier)) } answers { }
        val generator = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }
        val first = generator.generateKeyPair().public
        val second = generator.generateKeyPair().public
        every { sshClient.connect(any<String>(), any<Int>()) } answers {
            assertTrue(verifier.captured.verify(source.host, source.port, first))
            assertFalse(verifier.captured.verify(source.host, source.port, second))
            throw TransportException(TransportException(DisconnectReason.HOST_KEY_NOT_VERIFIABLE))
        }
    }

    @Test(timeout = 10_000)
    fun bareSocketFailureKeepsOriginalCode() = runBlocking {
        val cases = listOf(
            Triple(SocketException("Connection reset"), null as String?, SyncErrorCode.UNKNOWN),
            Triple(ConnectException("Connection refused"), "OpenSSH_9.0", SyncErrorCode.CONNECTION_REFUSED),
            Triple(
                TransportException(ConnectException("Connection refused")),
                null as String?,
                SyncErrorCode.CONNECTION_REFUSED,
            ),
            Triple(
                TransportException(ConnectException("Connection refused")),
                "OpenSSH_9.0",
                SyncErrorCode.UNKNOWN,
            ),
        )

        cases.forEachIndexed { index, (failure, version, expected) ->
            stubServerVersion(version)
            every { sshClient.connect(any<String>(), any<Int>()) } throws failure

            val error = runCatching { client.connect(source, "/remote") }.exceptionOrNull() as SyncException

            assertEquals("case#$index", expected, error.code)
            assertEquals("case#$index", SyncOperation.CONNECT, error.operation)
            assertTrue("case#$index cause", error.cause === failure)
        }
        verify(exactly = 0) { sshClient.authPassword(any<String>(), any<String>()) }
        verify(exactly = cases.size) { sshClient.disconnect() }
    }

    @Test(timeout = 10_000)
    fun snapshotPrecedesCleanupAndIsAttemptLocal() = runBlocking {
        val transport = mockk<Transport>(relaxed = true)
        var version: String? = null
        var sawEofNow = true
        val eofSocket = object : EofTrackingSocket() {
            override val sawEof: Boolean get() = sawEofNow
        }
        every { sshClient.transport } returns transport
        every { transport.serverVersion } answers { version }
        every { sshClient.socket } returns eofSocket
        every { sshClient.disconnect() } answers {
            version = if (version == null) "OpenSSH_9.0" else null
            sawEofNow = !sawEofNow
        }

        val firstFailure = identificationClose()
        assertConnectResult(firstFailure, SyncErrorCode.CONNECTION_REFUSED, "first-pre-ident-eof")

        val secondFailure = resetDuringHandshake()
        assertConnectResult(secondFailure, SyncErrorCode.UNKNOWN, "second-post-ident-reset")

        val thirdFailure = resetDuringHandshake()
        assertConnectResult(thirdFailure, SyncErrorCode.CONNECTION_REFUSED, "third-pre-ident-reset")

        verify(exactly = 0) { sshClient.authPassword(any<String>(), any<String>()) }
        verify(exactly = 3) { sshClient.disconnect() }
    }

    @Test(timeout = 10_000)
    fun probeCancellationEscapesAfterCleanup() = runBlocking {
        val transport = mockk<Transport>(relaxed = true)
        every { sshClient.transport } returns transport

        val getterCe = CancellationException("getter cancelled")
        every { transport.serverVersion } throws getterCe
        every { sshClient.connect(any<String>(), any<Int>()) } throws resetDuringHandshake()
        assertTrue(runCatching { client.connect(source, "/remote") }.exceptionOrNull() === getterCe)

        val eofCe = CancellationException("eof bit cancelled")
        every { transport.serverVersion } returns null
        every { sshClient.socket } returns stubThrowingEofSocket { eofCe }
        every { sshClient.connect(any<String>(), any<Int>()) } throws identificationClose()
        assertTrue(runCatching { client.connect(source, "/remote") }.exceptionOrNull() === eofCe)

        val probeReads = AtomicInteger(0)
        every { transport.serverVersion } answers { probeReads.incrementAndGet(); null }
        every { sshClient.socket } answers { probeReads.incrementAndGet(); stubEofSocket(true) }
        val directCe = CancellationException("direct connect cancelled")
        every { sshClient.connect(any<String>(), any<Int>()) } throws directCe
        assertTrue(runCatching { client.connect(source, "/remote") }.exceptionOrNull() === directCe)
        assertEquals(0, probeReads.get())

        val origFailure = resetDuringHandshake()
        every { transport.serverVersion } throws IllegalStateException("probe boom")
        assertConnectResult(origFailure, SyncErrorCode.UNKNOWN, "ordinary-probe-failure")

        val probeError = AssertionError("probe fatal")
        every { transport.serverVersion } throws probeError
        every { sshClient.connect(any<String>(), any<Int>()) } throws resetDuringHandshake()
        assertTrue(runCatching { client.connect(source, "/remote") }.exceptionOrNull() === probeError)

        val eofError = AssertionError("eof fatal")
        every { transport.serverVersion } returns null
        every { sshClient.socket } returns stubThrowingEofSocket { eofError }
        every { sshClient.connect(any<String>(), any<Int>()) } throws identificationClose()
        assertTrue(runCatching { client.connect(source, "/remote") }.exceptionOrNull() === eofError)

        verify(exactly = 0) { sshClient.authPassword(any<String>(), any<String>()) }
        verify(exactly = 6) { sshClient.disconnect() }
    }

    @Test(timeout = 10_000)
    fun earlierRulesAndLaterStagesStayIntact() = runBlocking {
        val transport = mockk<Transport>(relaxed = true)
        val versionReads = AtomicInteger(0)
        every { sshClient.transport } returns transport
        every { transport.serverVersion } answers { versionReads.incrementAndGet(); null }

        val inner = SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.CONNECT)
        every { sshClient.connect(any<String>(), any<Int>()) } throws TransportException(SSHException(inner))
        assertTrue(runCatching { client.connect(source, "/remote") }.exceptionOrNull() === inner)

        for (cause in listOf(SocketTimeoutException("t"), UnknownHostException("h"))) {
            every { sshClient.connect(any<String>(), any<Int>()) } throws TransportException(cause)
            val err = runCatching { client.connect(source, "/remote") }.exceptionOrNull() as SyncException
            assertEquals(SyncErrorCode.TIMEOUT, err.code)
        }

        simulateLocalRejectionWrapped()
        val hostKeyErr = runCatching { client.connect(source, "/remote") }.exceptionOrNull() as SyncException
        assertEquals(SyncErrorCode.HOST_KEY_MISMATCH, hostKeyErr.code)

        every { sshClient.connect(any<String>(), any<Int>()) } answers { }
        every { sshClient.authPassword(any<String>(), any<String>()) } throws resetDuringHandshake()
        val authErr = runCatching { client.connect(source, "/remote") }.exceptionOrNull() as SyncException
        assertEquals(SyncErrorCode.UNKNOWN, authErr.code)

        every { sshClient.authPassword(any<String>(), any<String>()) } answers { }
        every { sshClient.newSFTPClient() } throws resetDuringHandshake()
        val chanErr = runCatching { client.connect(source, "/remote") }.exceptionOrNull() as SyncException
        assertEquals(SyncErrorCode.UNKNOWN, chanErr.code)

        every { sshClient.newSFTPClient() } returns sftpClient
        client.connect(source, "/remote")
        every { sftpClient.ls(any()) } throws resetDuringHandshake()
        assertEquals(
            SyncErrorCode.UNKNOWN,
            (runCatching { client.listDirectories("/remote") }.exceptionOrNull() as SyncException).code,
        )

        every { sftpClient.stat(any()) } throws resetDuringHandshake()
        val dlErr = runCatching { client.downloadTo("a.mp4", OutputStream.nullOutputStream()) }
            .exceptionOrNull() as SyncException
        assertEquals(SyncErrorCode.DOWNLOAD_FAILED, dlErr.code)

        every { sftpClient.lstat(any()) } throws resetDuringHandshake()
        assertEquals(RemotePresence.Unknown(SyncErrorCode.UNKNOWN), client.probePresence("a.mp4"))

        assertEquals(0, versionReads.get())
    }
}
