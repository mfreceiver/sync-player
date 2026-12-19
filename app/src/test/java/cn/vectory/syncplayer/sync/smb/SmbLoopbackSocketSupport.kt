package cn.vectory.syncplayer.sync.smb

import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal enum class NegotiateReadFailure {
    TIMEOUT,
    EOF_BEFORE_HEADER,
    INVALID_HEADER,
    EOF_MID_FRAME,
    INVALID_MAGIC,
    HEADER_TOO_SHORT,
    UNEXPECTED_COMMAND,
    IO_ERROR,
}

internal sealed interface NegotiateFrameRead {
    data class Complete(val payloadLength: Int, val smb2: Boolean) : NegotiateFrameRead
    data class Failed(val reason: NegotiateReadFailure, val detail: String) : NegotiateFrameRead
}

/**
 * Real loopback TCP server for exercising jcifs-ng's live socket lifecycle in unit tests.
 *
 * Uses an ephemeral port on `127.0.0.1` so concurrent runs never collide, and closes every
 * accepted socket on [close] so background jcifs transport threads unblock promptly.
 */
internal class LoopbackTcpServer private constructor(
    private val mode: Mode,
    private val readTimeoutMs: Int,
) : AutoCloseable {

    enum class Mode {
        /** Accept the TCP connection, read one complete SMB NEGOTIATE frame, then close (C2). */
        IMMEDIATE_CLOSE,

        /** Accept, read one complete SMB NEGOTIATE frame, then stay silent until [close] (B). */
        SILENT_AFTER_NEGOTIATE,

        /** Accept a raw TCP connection and hold it open without reading or writing (probe self-check). */
        RAW_HOLD,
    }

    private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val closed = AtomicBoolean(false)
    private val firstAccepted = CountDownLatch(1)
    private val firstNegotiateDone = CountDownLatch(1)
    private val firstNegotiateResult = AtomicReference<NegotiateFrameRead?>(null)
    private val acceptedSockets = Collections.synchronizedList(mutableListOf<Socket>())
    private val acceptThread: Thread

    val port: Int
        get() = serverSocket.localPort

    init {
        acceptThread = Thread({ acceptLoop() }, "smb-loopback-$mode-$port").apply {
            isDaemon = true
            start()
        }
    }

    private fun acceptLoop() {
        while (!closed.get()) {
            val peer = try {
                serverSocket.accept()
            } catch (_: IOException) {
                break
            }
            handlePeer(peer)
        }
    }

    private fun handlePeer(peer: Socket) {
        when (mode) {
            Mode.IMMEDIATE_CLOSE -> {
                // Drain one full SMB NEGOTIATE frame before closing so Linux loopback sends a clean
                // FIN (leaving a leaked client socket in CLOSE_WAIT in /proc/net/tcp{,6}) instead
                // of RST (which unhashes TCP_CLOSE from /proc/net/tcp{,6} while leaking the fd).
                val readResult = readOneNegotiateFrame(peer)
                closeQuietly(peer)
                recordFirstNegotiate(readResult)
                firstAccepted.countDown()
            }
            Mode.SILENT_AFTER_NEGOTIATE -> {
                acceptedSockets.add(peer)
                firstAccepted.countDown()
                val readResult = readOneNegotiateFrame(peer)
                recordFirstNegotiate(readResult)
            }
            Mode.RAW_HOLD -> {
                acceptedSockets.add(peer)
                firstAccepted.countDown()
            }
        }
    }

    private fun recordFirstNegotiate(result: NegotiateFrameRead) {
        if (firstNegotiateResult.compareAndSet(null, result)) {
            firstNegotiateDone.countDown()
        }
    }

    private fun readOneNegotiateFrame(peer: Socket): NegotiateFrameRead = try {
        peer.soTimeout = readTimeoutMs
        readNegotiateFrame(peer.getInputStream())
    } catch (e: SocketTimeoutException) {
        NegotiateFrameRead.Failed(NegotiateReadFailure.TIMEOUT, e.javaClass.simpleName)
    } catch (e: IOException) {
        NegotiateFrameRead.Failed(NegotiateReadFailure.IO_ERROR, e.javaClass.simpleName)
    }

    fun awaitAccepted(timeoutMs: Long = 5_000L): Boolean =
        firstAccepted.await(timeoutMs, TimeUnit.MILLISECONDS)

    fun awaitNegotiateRead(timeoutMs: Long = 5_000L): NegotiateFrameRead {
        val finished = firstNegotiateDone.await(timeoutMs, TimeUnit.MILLISECONDS)
        return if (!finished) {
            NegotiateFrameRead.Failed(NegotiateReadFailure.TIMEOUT, "awaitNegotiateRead timed out after ${timeoutMs}ms")
        } else {
            firstNegotiateResult.get()
                ?: NegotiateFrameRead.Failed(NegotiateReadFailure.IO_ERROR, "missing negotiate result")
        }
    }

    fun requireNegotiateRead(timeoutMs: Long = 5_000L): NegotiateFrameRead.Complete =
        when (val result = awaitNegotiateRead(timeoutMs)) {
            is NegotiateFrameRead.Complete -> result
            is NegotiateFrameRead.Failed -> throw AssertionError(
                "expected complete SMB NEGOTIATE frame, got $result",
            )
        }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        closeQuietly(serverSocket)
        synchronized(acceptedSockets) {
            acceptedSockets.forEach(::closeQuietly)
            acceptedSockets.clear()
        }
        acceptThread.interrupt()
        try {
            acceptThread.join(1_000L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        private const val DEFAULT_READ_TIMEOUT_MS = 2_000
        private const val DIRECT_TCP_HEADER_BYTES = 4
        private const val MAX_NEGOTIATE_PAYLOAD_BYTES = 65_535
        private const val MIN_SMB_MAGIC_BYTES = 4
        // Bytecode-verified against locked jcifs-ng 2.1.10:
        // - SMB1: ServerMessageBlock.writeHeaderWireFormat returns 32 bytes; command at offset 4;
        //   SmbComNegotiate.<init> passes SMB_COM_NEGOTIATE = 114 (0x72).
        // - SMB2/3: ServerMessageBlock2.writeHeaderWireFormat returns 64 bytes; SMBUtil.SMB2_HEADER
        //   sets StructureSize = 64 (uint16 LE at offset 4..5); command (uint16 LE) at offset 12..13;
        //   Smb2NegotiateRequest.<init> passes SMB2_NEGOTIATE = 0 (0x0000).
        private const val SMB1_MIN_HEADER_BYTES = 32
        private const val SMB1_COMMAND_OFFSET = 4
        private const val SMB1_COM_NEGOTIATE: Byte = 0x72
        private const val SMB2_MIN_HEADER_BYTES = 64
        private const val SMB2_STRUCTURE_SIZE_OFFSET = 4
        private const val SMB2_HEADER_STRUCTURE_SIZE = 64
        private const val SMB2_COMMAND_OFFSET = 12
        private const val SMB2_COM_NEGOTIATE = 0x0000

        fun immediateClose(readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS): LoopbackTcpServer =
            LoopbackTcpServer(Mode.IMMEDIATE_CLOSE, readTimeoutMs)

        fun silentAfterNegotiate(readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS): LoopbackTcpServer =
            LoopbackTcpServer(Mode.SILENT_AFTER_NEGOTIATE, readTimeoutMs)

        fun rawHold(): LoopbackTcpServer =
            LoopbackTcpServer(Mode.RAW_HOLD, DEFAULT_READ_TIMEOUT_MS)

        private fun readNegotiateFrame(input: InputStream): NegotiateFrameRead {
            val header = ByteArray(DIRECT_TCP_HEADER_BYTES)
            val headerRead = readFully(input, header)
            if (headerRead < DIRECT_TCP_HEADER_BYTES) {
                return NegotiateFrameRead.Failed(
                    NegotiateReadFailure.EOF_BEFORE_HEADER,
                    "read $headerRead/$DIRECT_TCP_HEADER_BYTES header bytes",
                )
            }
            val payloadLength = parseDirectTcpPayloadLength(header)
                ?: return NegotiateFrameRead.Failed(
                    NegotiateReadFailure.INVALID_HEADER,
                    "invalid Direct TCP header",
                )
            val payload = ByteArray(payloadLength)
            val bodyRead = readFully(input, payload)
            if (bodyRead < payloadLength) {
                return NegotiateFrameRead.Failed(
                    NegotiateReadFailure.EOF_MID_FRAME,
                    "read $bodyRead/$payloadLength payload bytes",
                )
            }
            return validateNegotiateFrame(payload, payloadLength)
        }

        private fun parseDirectTcpPayloadLength(header: ByteArray): Int? {
            if (header[0] != 0.toByte()) return null
            val length = ((header[1].toInt() and 0xFF) shl 16) or
                ((header[2].toInt() and 0xFF) shl 8) or
                (header[3].toInt() and 0xFF)
            return length.takeIf { it in MIN_SMB_MAGIC_BYTES..MAX_NEGOTIATE_PAYLOAD_BYTES }
        }

        private fun validateNegotiateFrame(payload: ByteArray, payloadLength: Int): NegotiateFrameRead {
            val isSmbTail = payload[1] == 'S'.code.toByte() &&
                payload[2] == 'M'.code.toByte() &&
                payload[3] == 'B'.code.toByte()
            val smb1 = payload[0] == 0xFF.toByte() && isSmbTail
            val smb2 = payload[0] == 0xFE.toByte() && isSmbTail
            return when {
                smb1 -> validateSmb1Negotiate(payload, payloadLength)
                smb2 -> validateSmb2Negotiate(payload, payloadLength)
                else -> NegotiateFrameRead.Failed(
                    NegotiateReadFailure.INVALID_MAGIC,
                    "unexpected SMB magic",
                )
            }
        }

        private fun validateSmb1Negotiate(payload: ByteArray, payloadLength: Int): NegotiateFrameRead {
            if (payload.size < SMB1_MIN_HEADER_BYTES) {
                return NegotiateFrameRead.Failed(
                    NegotiateReadFailure.HEADER_TOO_SHORT,
                    "SMB1 header too short: ${payload.size} < $SMB1_MIN_HEADER_BYTES",
                )
            }
            val command = payload[SMB1_COMMAND_OFFSET]
            return if (command == SMB1_COM_NEGOTIATE) {
                NegotiateFrameRead.Complete(payloadLength = payloadLength, smb2 = false)
            } else {
                NegotiateFrameRead.Failed(
                    NegotiateReadFailure.UNEXPECTED_COMMAND,
                    String.format(Locale.ROOT, "unexpected SMB1 command 0x%02X", command.toInt() and 0xFF),
                )
            }
        }

        private fun validateSmb2Negotiate(payload: ByteArray, payloadLength: Int): NegotiateFrameRead {
            if (payload.size < SMB2_MIN_HEADER_BYTES) {
                return NegotiateFrameRead.Failed(
                    NegotiateReadFailure.HEADER_TOO_SHORT,
                    "SMB2 header too short: ${payload.size} < $SMB2_MIN_HEADER_BYTES",
                )
            }
            val structureSize = readUInt16Le(payload, SMB2_STRUCTURE_SIZE_OFFSET)
            if (structureSize != SMB2_HEADER_STRUCTURE_SIZE) {
                return NegotiateFrameRead.Failed(
                    NegotiateReadFailure.INVALID_HEADER,
                    "unexpected SMB2 header structureSize $structureSize",
                )
            }
            val command = readUInt16Le(payload, SMB2_COMMAND_OFFSET)
            return if (command == SMB2_COM_NEGOTIATE) {
                NegotiateFrameRead.Complete(payloadLength = payloadLength, smb2 = true)
            } else {
                NegotiateFrameRead.Failed(
                    NegotiateReadFailure.UNEXPECTED_COMMAND,
                    String.format(Locale.ROOT, "unexpected SMB2 command 0x%04X", command),
                )
            }
        }

        private fun readUInt16Le(bytes: ByteArray, offset: Int): Int =
            (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

        private fun readFully(input: InputStream, buffer: ByteArray): Int {
            var offset = 0
            while (offset < buffer.size) {
                val count = input.read(buffer, offset, buffer.size - offset)
                if (count < 0) break
                offset += count
            }
            return offset
        }

        private fun closeQuietly(closeable: AutoCloseable) {
            try {
                closeable.close()
            } catch (_: IOException) {
                // Cleanup path for test peer/server sockets.
            }
        }
    }
}

internal enum class ProbeFailureReason {
    FD_DIR_UNREADABLE,
    FD_LINK_UNREADABLE,
    TCP_TABLE_UNREADABLE,
    TCP6_TABLE_UNREADABLE,
    TCP_TABLE_EMPTY,
}

internal sealed interface ProbeResult {
    data class Sample(
        val sockets: List<ProcNetSocketProbe.SocketEntry>,
        val tablesRead: Set<String>,
        val ownedSocketFdCount: Int,
    ) : ProbeResult

    data class Unverifiable(
        val reason: ProbeFailureReason,
        val detail: String,
    ) : ProbeResult
}

/**
 * Inspects TCP sockets currently owned by the test JVM process via Linux `/proc/self/fd`
 * joined with `/proc/net/tcp` and `/proc/net/tcp6` (dual-stack JVM connects IPv4 via
 * `::ffff:127.0.0.1` in `tcp6` when `java.net.preferIPv4Stack` is false).
 *
 * Read failures are returned explicitly as [ProbeResult.Unverifiable] and are never treated
 * as zero sockets / release success.
 */
internal class ProcNetSocketSampler(
    private val fdDir: Path = Paths.get("/proc/self/fd"),
    tcpPath: Path = Paths.get("/proc/net/tcp"),
    private val tcp6Path: Path = Paths.get("/proc/net/tcp6"),
    private val preferIpv4Stack: Boolean = java.lang.Boolean.getBoolean("java.net.preferIPv4Stack"),
    private val readSymbolicLink: (Path) -> Path = Files::readSymbolicLink,
) {
    private data class ProcTable(
        val path: Path,
        val name: String,
        val failureReason: ProbeFailureReason,
        val allowedRemoteIps: Set<String>,
    )

    private sealed interface FdReadResult {
        data class Ok(val inodes: Set<Long>) : FdReadResult
        data class Failed(val error: ProbeResult.Unverifiable) : FdReadResult
    }

    private val tcpTable = ProcTable(tcpPath, "tcp", ProbeFailureReason.TCP_TABLE_UNREADABLE, LOOPBACK_IPV4_HEX)
    private val tcp6Table = ProcTable(tcp6Path, "tcp6", ProbeFailureReason.TCP6_TABLE_UNREADABLE, LOOPBACK_IPV6_HEX)

    fun sampleClientSocketsToLoopbackPort(remotePort: Int): ProbeResult {
        val owned = readOwnedSocketInodes()
        if (owned is FdReadResult.Failed) return owned.error
        val ownedInodes = (owned as FdReadResult.Ok).inodes

        val expectedPortHex = String.format(Locale.ROOT, "%04X", remotePort)
        val matches = mutableListOf<ProcNetSocketProbe.SocketEntry>()
        val tablesRead = linkedSetOf<String>()
        val tablesToRead = if (!preferIpv4Stack || Files.exists(tcp6Path)) {
            listOf(tcpTable, tcp6Table)
        } else {
            listOf(tcpTable)
        }
        var failure: ProbeResult.Unverifiable? = null
        for (table in tablesToRead) {
            val tableError = collectMatches(table, expectedPortHex, ownedInodes, matches)
            if (tableError != null) {
                failure = tableError
                break
            }
            tablesRead.add(table.name)
        }
        return failure ?: ProbeResult.Sample(
            sockets = matches,
            tablesRead = tablesRead,
            ownedSocketFdCount = ownedInodes.size,
        )
    }

    fun requireClientSocketsToLoopbackPort(remotePort: Int): ProbeResult.Sample =
        when (val result = sampleClientSocketsToLoopbackPort(remotePort)) {
            is ProbeResult.Sample -> result
            is ProbeResult.Unverifiable -> throw AssertionError(
                "socket probe unverifiable (${result.reason}): ${result.detail}",
            )
        }

    fun awaitSocketsAtMost(
        remotePort: Int,
        maxCount: Int,
        timeoutMs: Long = 500L,
        pollIntervalMs: Long = 20L,
    ): ProbeResult {
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var snapshot = sampleClientSocketsToLoopbackPort(remotePort)
        while (
            snapshot is ProbeResult.Sample &&
            snapshot.sockets.size > maxCount &&
            System.nanoTime() < deadlineNanos
        ) {
            Thread.sleep(pollIntervalMs)
            snapshot = sampleClientSocketsToLoopbackPort(remotePort)
        }
        return snapshot
    }

    fun requireSocketsAtMost(
        remotePort: Int,
        maxCount: Int,
        timeoutMs: Long = 500L,
        pollIntervalMs: Long = 20L,
    ): ProbeResult.Sample = when (val result = awaitSocketsAtMost(remotePort, maxCount, timeoutMs, pollIntervalMs)) {
        is ProbeResult.Sample -> result
        is ProbeResult.Unverifiable -> throw AssertionError(
            "socket probe unverifiable during await (${result.reason}): ${result.detail}",
        )
    }

    private fun readOwnedSocketInodes(): FdReadResult {
        val inodes = HashSet<Long>()
        val error = try {
            Files.newDirectoryStream(fdDir).use { stream ->
                scanFdEntries(stream, inodes)
            }
        } catch (e: IOException) {
            ProbeResult.Unverifiable(ProbeFailureReason.FD_DIR_UNREADABLE, e.javaClass.simpleName)
        } catch (e: SecurityException) {
            ProbeResult.Unverifiable(ProbeFailureReason.FD_DIR_UNREADABLE, e.javaClass.simpleName)
        }
        return if (error != null) FdReadResult.Failed(error) else FdReadResult.Ok(inodes)
    }

    private sealed interface FdLinkOutcome {
        data class Target(val value: String) : FdLinkOutcome
        data object Vanished : FdLinkOutcome
        data class Failed(val error: ProbeResult.Unverifiable) : FdLinkOutcome
    }

    private fun readFdLink(fdPath: Path): FdLinkOutcome = try {
        FdLinkOutcome.Target(readSymbolicLink(fdPath).toString())
    } catch (_: NoSuchFileException) {
        FdLinkOutcome.Vanished
    } catch (e: IOException) {
        FdLinkOutcome.Failed(ProbeResult.Unverifiable(ProbeFailureReason.FD_LINK_UNREADABLE, e.javaClass.simpleName))
    } catch (e: SecurityException) {
        FdLinkOutcome.Failed(ProbeResult.Unverifiable(ProbeFailureReason.FD_LINK_UNREADABLE, e.javaClass.simpleName))
    }

    private fun scanFdEntries(stream: Iterable<Path>, inodes: MutableSet<Long>): ProbeResult.Unverifiable? {
        var failure: ProbeResult.Unverifiable? = null
        for (fdPath in stream) {
            when (val outcome = readFdLink(fdPath)) {
                is FdLinkOutcome.Target -> {
                    val target = outcome.value
                    if (target.startsWith("socket:[") && target.endsWith("]")) {
                        target.substring(8, target.length - 1).toLongOrNull()?.let(inodes::add)
                    }
                }
                FdLinkOutcome.Vanished -> Unit
                is FdLinkOutcome.Failed -> {
                    failure = outcome.error
                    break
                }
            }
        }
        return failure
    }

    private fun collectMatches(
        table: ProcTable,
        expectedRemotePortHex: String,
        ownedInodes: Set<Long>,
        out: MutableList<ProcNetSocketProbe.SocketEntry>,
    ): ProbeResult.Unverifiable? {
        val lines = try {
            Files.readAllLines(table.path)
        } catch (e: IOException) {
            return ProbeResult.Unverifiable(table.failureReason, e.javaClass.simpleName)
        } catch (e: SecurityException) {
            return ProbeResult.Unverifiable(table.failureReason, e.javaClass.simpleName)
        }
        if (lines.isEmpty()) {
            return ProbeResult.Unverifiable(ProbeFailureReason.TCP_TABLE_EMPTY, "${table.name} has no header")
        }
        for (index in 1 until lines.size) {
            parseEntry(lines[index], table, expectedRemotePortHex, ownedInodes)?.let(out::add)
        }
        return null
    }

    private fun parseEntry(
        line: String,
        table: ProcTable,
        expectedRemotePortHex: String,
        ownedInodes: Set<Long>,
    ): ProcNetSocketProbe.SocketEntry? {
        val parts = line.trim().split(WHITESPACE)
        val stateHex = parts.getOrNull(3)?.uppercase(Locale.ROOT)
        val inode = parts.getOrNull(9)?.toLongOrNull()
        val remote = parts.getOrNull(2).orEmpty()
        val colon = remote.indexOf(':')
        val hasFields = parts.size >= 10 && inode != null && inode in ownedInodes
        val hasRemote = stateHex != null && stateHex != STATE_LISTEN && colon > 0
        return if (hasFields && hasRemote) {
            val remIp = remote.substring(0, colon).uppercase(Locale.ROOT)
            val remPort = remote.substring(colon + 1).uppercase(Locale.ROOT)
            if (remPort == expectedRemotePortHex && remIp in table.allowedRemoteIps) {
                ProcNetSocketProbe.SocketEntry(inode = inode, stateHex = stateHex, table = table.name)
            } else {
                null
            }
        } else {
            null
        }
    }

    companion object {
        private const val STATE_LISTEN = "0A"
        private val LOOPBACK_IPV4_HEX = setOf("0100007F", "7F000001")
        private val LOOPBACK_IPV6_HEX = setOf(
            "0000000000000000FFFF00000100007F",
            "00000000000000000000FFFF7F000001",
            "00000000000000000000000001000000",
            "00000000000000000000000000000001",
        )
        private val WHITESPACE = Regex("\\s+")
    }
}

internal object ProcNetSocketProbe {

    private val defaultSampler = ProcNetSocketSampler()

    data class SocketEntry(
        val inode: Long,
        val stateHex: String,
        val table: String,
    )

    fun sampleClientSocketsToLoopbackPort(remotePort: Int): ProbeResult =
        defaultSampler.sampleClientSocketsToLoopbackPort(remotePort)

    fun requireClientSocketsToLoopbackPort(remotePort: Int): ProbeResult.Sample =
        defaultSampler.requireClientSocketsToLoopbackPort(remotePort)

    fun awaitSocketsAtMost(
        remotePort: Int,
        maxCount: Int,
        timeoutMs: Long = 500L,
        pollIntervalMs: Long = 20L,
    ): ProbeResult = defaultSampler.awaitSocketsAtMost(remotePort, maxCount, timeoutMs, pollIntervalMs)

    fun requireSocketsAtMost(
        remotePort: Int,
        maxCount: Int,
        timeoutMs: Long = 500L,
        pollIntervalMs: Long = 20L,
    ): ProbeResult.Sample = defaultSampler.requireSocketsAtMost(remotePort, maxCount, timeoutMs, pollIntervalMs)
}
