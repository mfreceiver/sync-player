package cn.vectory.syncplayer.sync.smb

import jcifs.config.PropertyConfiguration
import jcifs.internal.smb1.ServerMessageBlock
import jcifs.internal.smb1.com.SmbComNegotiate
import jcifs.internal.smb2.nego.Smb2NegotiateRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.Socket
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Self-checks for [ProcNetSocketProbe], [ProcNetSocketSampler], and [LoopbackTcpServer]
 * in the same JVM environment as [SmbNegotiateSocketLeakTest].
 *
 * Intentionally contains NO `Assume`: the positive control must actually execute on Linux `/proc`,
 * and unreadable tables/fds or truncated/timed-out negotiate reads must fail loudly or return
 * [ProbeResult.Unverifiable] / [NegotiateFrameRead.Failed] rather than passing as zero sockets.
 */
class ProcNetSocketProbeTest {

    @Test
    fun probeSeesKnownOpenClient() {
        LoopbackTcpServer.rawHold().use { server ->
            val baseline = ProcNetSocketProbe.requireClientSocketsToLoopbackPort(server.port)
            assertTrue("tcp table must be read", "tcp" in baseline.tablesRead)

            val clientSocket = Socket("127.0.0.1", server.port)
            try {
                assertTrue("server should accept known loopback client", server.awaitAccepted())
                val whileOpen = ProcNetSocketProbe.requireClientSocketsToLoopbackPort(server.port)
                assertEquals(
                    "probe should see exactly 1 open client socket while live: $whileOpen",
                    baseline.sockets.size + 1,
                    whileOpen.sockets.size,
                )
                val observedTable = whileOpen.sockets.single().table
                assertTrue(
                    "matched table $observedTable must be in verified tablesRead=${whileOpen.tablesRead}",
                    observedTable in whileOpen.tablesRead,
                )
            } finally {
                clientSocket.close()
            }

            // Server is still open here; only the client socket closed.
            val afterClose = ProcNetSocketProbe.requireSocketsAtMost(
                remotePort = server.port,
                maxCount = baseline.sockets.size,
                timeoutMs = 500L,
            )
            assertEquals(
                "probe should return to baseline after client closes: $afterClose",
                baseline.sockets.size,
                afterClose.sockets.size,
            )
        }
    }

    @Test
    fun unreadableTcpTableIsUnverifiableNotZero() {
        withTempProcFixture { dir, fdDir, _, tcp6File ->
            val missingTcp = dir.resolve("missing-tcp")
            val sampler = ProcNetSocketSampler(
                fdDir = fdDir,
                tcpPath = missingTcp,
                tcp6Path = tcp6File,
                preferIpv4Stack = false,
            )

            val sample = sampler.sampleClientSocketsToLoopbackPort(445)
            assertEquals(ProbeFailureReason.TCP_TABLE_UNREADABLE, (sample as? ProbeResult.Unverifiable)?.reason)

            val awaited = sampler.awaitSocketsAtMost(remotePort = 445, maxCount = 0, timeoutMs = 100L)
            assertEquals(ProbeFailureReason.TCP_TABLE_UNREADABLE, (awaited as? ProbeResult.Unverifiable)?.reason)

            val thrown = runCatching { sampler.requireSocketsAtMost(445, maxCount = 0, timeoutMs = 100L) }
                .exceptionOrNull()
            assertTrue("requireSocketsAtMost must fail on unreadable tcp table", thrown is AssertionError)
        }
    }

    @Test
    fun unreadableTcp6TableIsUnverifiableUnderDualStack() {
        withTempProcFixture { dir, fdDir, tcpFile, _ ->
            val missingTcp6 = dir.resolve("missing-tcp6")
            val sampler = ProcNetSocketSampler(
                fdDir = fdDir,
                tcpPath = tcpFile,
                tcp6Path = missingTcp6,
                preferIpv4Stack = false,
            )

            val sample = sampler.sampleClientSocketsToLoopbackPort(445)
            assertEquals(ProbeFailureReason.TCP6_TABLE_UNREADABLE, (sample as? ProbeResult.Unverifiable)?.reason)

            val awaited = sampler.awaitSocketsAtMost(remotePort = 445, maxCount = 0, timeoutMs = 100L)
            assertEquals(ProbeFailureReason.TCP6_TABLE_UNREADABLE, (awaited as? ProbeResult.Unverifiable)?.reason)
        }
    }

    @Test
    fun unreadableFdDirOrLinkIsUnverifiable() {
        withTempProcFixture { dir, fdDir, tcpFile, tcp6File ->
            val missingFdDir = dir.resolve("missing-fd")
            val dirSampler = ProcNetSocketSampler(
                fdDir = missingFdDir,
                tcpPath = tcpFile,
                tcp6Path = tcp6File,
                preferIpv4Stack = false,
            )
            val dirResult = dirSampler.sampleClientSocketsToLoopbackPort(445)
            assertEquals(ProbeFailureReason.FD_DIR_UNREADABLE, (dirResult as? ProbeResult.Unverifiable)?.reason)

            Files.createFile(fdDir.resolve("10"))
            val linkSampler = ProcNetSocketSampler(
                fdDir = fdDir,
                tcpPath = tcpFile,
                tcp6Path = tcp6File,
                preferIpv4Stack = false,
                readSymbolicLink = { throw AccessDeniedException("denied") },
            )
            val linkResult = linkSampler.sampleClientSocketsToLoopbackPort(445)
            assertEquals(ProbeFailureReason.FD_LINK_UNREADABLE, (linkResult as? ProbeResult.Unverifiable)?.reason)
        }
    }

    @Test
    fun c2ServerReportsTimeoutAndPartialFrameAsFailure() {
        LoopbackTcpServer.immediateClose(readTimeoutMs = 150).use { server ->
            Socket("127.0.0.1", server.port).use {
                val readResult = server.awaitNegotiateRead(timeoutMs = 2_000L)
                assertEquals(
                    NegotiateReadFailure.TIMEOUT,
                    (readResult as? NegotiateFrameRead.Failed)?.reason,
                )
            }
        }

        LoopbackTcpServer.immediateClose(readTimeoutMs = 500).use { server ->
            Socket("127.0.0.1", server.port).use { client ->
                // Direct TCP header announces 32 payload bytes, but client sends only 4 and closes.
                val partial = byteArrayOf(
                    0, 0, 0, 32,
                    0xFF.toByte(), 'S'.code.toByte(), 'M'.code.toByte(), 'B'.code.toByte(),
                )
                client.getOutputStream().write(partial)
                client.getOutputStream().flush()
            }
            val readResult = server.awaitNegotiateRead(timeoutMs = 2_000L)
            assertEquals(
                NegotiateReadFailure.EOF_MID_FRAME,
                (readResult as? NegotiateFrameRead.Failed)?.reason,
            )
        }
    }

    @Test
    fun serverRejectsShortHeadersAndNonNegotiateCommands() {
        // 4-byte SMB1 magic-only payload (shorter than 32-byte SMB1 header) must not pass.
        assertFrameRejected(
            payload = byteArrayOf(0xFF.toByte(), 'S'.code.toByte(), 'M'.code.toByte(), 'B'.code.toByte()),
            expectedReason = NegotiateReadFailure.HEADER_TOO_SHORT,
        )

        // 4-byte SMB2 magic-only payload (shorter than 64-byte SMB2 header) must not pass.
        assertFrameRejected(
            payload = byteArrayOf(0xFE.toByte(), 'S'.code.toByte(), 'M'.code.toByte(), 'B'.code.toByte()),
            expectedReason = NegotiateReadFailure.HEADER_TOO_SHORT,
        )

        // Complete 32-byte SMB1 frame carrying SESSION_SETUP_ANDX (0x73), not NEGOTIATE (0x72).
        val smb1SessionSetup = ByteArray(32).apply {
            this[0] = 0xFF.toByte()
            this[1] = 'S'.code.toByte()
            this[2] = 'M'.code.toByte()
            this[3] = 'B'.code.toByte()
            this[4] = ServerMessageBlock.SMB_COM_SESSION_SETUP_ANDX
        }
        assertFrameRejected(smb1SessionSetup, NegotiateReadFailure.UNEXPECTED_COMMAND)

        // Complete 64-byte SMB2 frame carrying SMB2_SESSION_SETUP (0x0001), not SMB2_NEGOTIATE (0x0000).
        val smb2SessionSetup = ByteArray(64).apply {
            this[0] = 0xFE.toByte()
            this[1] = 'S'.code.toByte()
            this[2] = 'M'.code.toByte()
            this[3] = 'B'.code.toByte()
            this[4] = 64
            this[5] = 0
            this[12] = SMB2_COM_SESSION_SETUP.toByte()
            this[13] = 0
        }
        assertFrameRejected(smb2SessionSetup, NegotiateReadFailure.UNEXPECTED_COMMAND)

        // Complete 64-byte SMB2 frame with wrong StructureSize (0 instead of 64) must fail header check.
        val smb2ZeroHeader = ByteArray(64).apply {
            this[0] = 0xFE.toByte()
            this[1] = 'S'.code.toByte()
            this[2] = 'M'.code.toByte()
            this[3] = 'B'.code.toByte()
        }
        assertFrameRejected(smb2ZeroHeader, NegotiateReadFailure.INVALID_HEADER)
    }

    @Test
    fun serverAcceptsRealJcifsSmb1AndSmb2NegotiateFrames() {
        val config = PropertyConfiguration(testSmbProps())

        val smb1Buf = ByteArray(512)
        val smb1Len = SmbComNegotiate(config, false).encode(smb1Buf, 0)
        val smb1Payload = smb1Buf.copyOf(smb1Len)
        assertEquals(ServerMessageBlock.SMB_COM_NEGOTIATE, smb1Payload[4])
        LoopbackTcpServer.immediateClose(readTimeoutMs = 500).use { server ->
            sendDirectTcpFrame(server.port, smb1Payload)
            val complete = server.requireNegotiateRead(timeoutMs = 2_000L)
            assertEquals(smb1Len, complete.payloadLength)
            assertFalse(complete.smb2)
        }

        val smb2Buf = ByteArray(512)
        val smb2Len = Smb2NegotiateRequest(config, 1).encode(smb2Buf, 0)
        val smb2Payload = smb2Buf.copyOf(smb2Len)
        assertEquals(64, (smb2Payload[4].toInt() and 0xFF) or ((smb2Payload[5].toInt() and 0xFF) shl 8))
        assertEquals(0, (smb2Payload[12].toInt() and 0xFF) or ((smb2Payload[13].toInt() and 0xFF) shl 8))
        LoopbackTcpServer.immediateClose(readTimeoutMs = 500).use { server ->
            sendDirectTcpFrame(server.port, smb2Payload)
            val complete = server.requireNegotiateRead(timeoutMs = 2_000L)
            assertEquals(smb2Len, complete.payloadLength)
            assertTrue(complete.smb2)
        }
    }

    private fun assertFrameRejected(payload: ByteArray, expectedReason: NegotiateReadFailure) {
        LoopbackTcpServer.immediateClose(readTimeoutMs = 500).use { server ->
            sendDirectTcpFrame(server.port, payload)
            val readResult = server.awaitNegotiateRead(timeoutMs = 2_000L)
            assertFalse("frame must not succeed as Complete: $readResult", readResult is NegotiateFrameRead.Complete)
            assertEquals(expectedReason, (readResult as? NegotiateFrameRead.Failed)?.reason)
            assertThrows(AssertionError::class.java) {
                server.requireNegotiateRead(timeoutMs = 2_000L)
            }
        }
    }

    private fun sendDirectTcpFrame(port: Int, payload: ByteArray) {
        val frame = ByteArray(4 + payload.size)
        frame[0] = 0
        frame[1] = ((payload.size ushr 16) and 0xFF).toByte()
        frame[2] = ((payload.size ushr 8) and 0xFF).toByte()
        frame[3] = (payload.size and 0xFF).toByte()
        System.arraycopy(payload, 0, frame, 4, payload.size)
        Socket("127.0.0.1", port).use { client ->
            client.getOutputStream().write(frame)
            client.getOutputStream().flush()
        }
    }

    companion object {
        private const val SMB2_COM_SESSION_SETUP = 0x0001
    }

    private fun withTempProcFixture(
        block: (dir: Path, fdDir: Path, tcpFile: Path, tcp6File: Path) -> Unit,
    ) {
        val dir = Files.createTempDirectory("proc-probe-test")
        try {
            val fdDir = Files.createDirectory(dir.resolve("fd"))
            val tcpFile = Files.writeString(dir.resolve("tcp"), "  sl local_address rem_address st\n")
            val tcp6File = Files.writeString(dir.resolve("tcp6"), "  sl local_address remote_address st\n")
            block(dir, fdDir, tcpFile, tcp6File)
        } finally {
            try {
                dir.toFile().deleteRecursively()
            } catch (_: IOException) {
                // Best-effort temp dir cleanup.
            }
        }
    }
}
