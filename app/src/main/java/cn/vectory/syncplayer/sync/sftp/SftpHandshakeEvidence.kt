package cn.vectory.syncplayer.sync.sftp

import kotlinx.coroutines.CancellationException
import net.schmizz.sshj.DefaultSecurityProviderConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.DisconnectReason
import net.schmizz.sshj.common.SSHException
import net.schmizz.sshj.transport.TransportException
import java.io.FilterInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import javax.net.SocketFactory

internal enum class IdentPhase { BEFORE, PARSED, UNDETERMINED }

internal data class HandshakeEvidence(val phase: IdentPhase, val eof: Boolean)

internal enum class HandshakeCloseShape {
    NONE,
    EOF_CANDIDATE,
    SOCKET_RESET,
}

/**
 * 透传底层输入流，仅在实际读到 `-1`（EOF）时记录一位观测标记。
 * 不多读、不缓存内容、不改写异常、不接管关闭。
 */
internal class EofObservingInputStream(
    delegate: InputStream,
    private val onEof: () -> Unit,
) : FilterInputStream(delegate) {

    override fun read(): Int {
        val value = `in`.read()
        if (value == -1) onEof()
        return value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val count = `in`.read(b, off, len)
        if (count == -1) onEof()
        return count
    }
}

/**
 * 仅包装输入流以观测 EOF 的 [Socket] 子类；输出流、超时、地址解析与连接顺序保持原样。
 */
internal open class EofTrackingSocket : Socket {
    constructor() : super()
    constructor(host: String, port: Int) : super(host, port)
    constructor(host: String, port: Int, localAddr: InetAddress, localPort: Int) :
        super(host, port, localAddr, localPort)
    constructor(address: InetAddress, port: Int) : super(address, port)
    constructor(address: InetAddress, port: Int, localAddr: InetAddress, localPort: Int) :
        super(address, port, localAddr, localPort)

    private val inputLock = Any()

    @Volatile
    private var eofObserved = false

    @Volatile
    private var cachedInput: InputStream? = null

    open val sawEof: Boolean
        get() = eofObserved

    override fun getInputStream(): InputStream = cachedInput ?: synchronized(inputLock) {
        cachedInput ?: EofObservingInputStream(super.getInputStream()) {
            eofObserved = true
        }.also { cachedInput = it }
    }
}

/**
 * 每次建连返回独立的 [EofTrackingSocket]，覆盖全部 [SocketFactory.createSocket] 重载。
 */
internal class EofTrackingSocketFactory : SocketFactory() {
    override fun createSocket(): Socket = EofTrackingSocket()

    override fun createSocket(host: String, port: Int): Socket =
        EofTrackingSocket(host, port)

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        EofTrackingSocket(host, port, localHost, localPort)

    override fun createSocket(host: InetAddress, port: Int): Socket =
        EofTrackingSocket(host, port)

    override fun createSocket(
        address: InetAddress,
        port: Int,
        localAddress: InetAddress,
        localPort: Int,
    ): Socket = EofTrackingSocket(address, port, localAddress, localPort)
}

/** 生产默认工厂及同包回环测试共用的真实 [SSHClient] 构造入口。 */
internal fun createDefaultSshClient(): SSHClient =
    SSHClient(DefaultSecurityProviderConfig()).apply {
        socketFactory = EofTrackingSocketFactory()
    }

/**
 * 读取本次 sshj 0.41.2 建连的服务端 identification 解析阶段。
 * 判据与异常边界见 docs/specs/sync.md「重试白名单」SFTP 段。
 */
internal fun readIdentPhase(client: SSHClient): IdentPhase = try {
    val transport = client.transport
    try {
        val version: String? = transport.serverVersion
        if (version == null) IdentPhase.BEFORE else IdentPhase.PARSED
    } catch (@Suppress("SwallowedException") _: StringIndexOutOfBoundsException) {
        IdentPhase.BEFORE
    }
} catch (ce: CancellationException) {
    throw ce
} catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") _: Exception) {
    IdentPhase.UNDETERMINED
}

internal fun readObservedEof(client: SSHClient): Boolean = try {
    (client.socket as? EofTrackingSocket)?.sawEof == true
} catch (ce: CancellationException) {
    throw ce
} catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") _: Exception) {
    false
}

internal fun classifyHandshakeCloseShape(e: TransportException): HandshakeCloseShape {
    if (!hasNoDisconnectReason(e)) return HandshakeCloseShape.NONE
    val cause = e.cause
    return when {
        cause is TransportException && hasNoDisconnectReason(cause) && cause.cause == null ->
            HandshakeCloseShape.EOF_CANDIDATE
        cause is SocketException -> HandshakeCloseShape.SOCKET_RESET
        else -> HandshakeCloseShape.NONE
    }
}

/**
 * 仅在 `SSHClient.connect()` 失败回调内调用一次，为候选形状采集阶段与 EOF 快照。
 * 原取消与探测取消均立即传播；探测普通异常折返为不可判定或无 EOF 证据，不替换原异常。
 */
internal fun snapshotHandshakeEvidence(client: SSHClient, failure: Throwable): HandshakeEvidence? {
    if (failure is CancellationException) throw failure
    val shape = (failure as? TransportException)?.let(::classifyHandshakeCloseShape)
        ?: HandshakeCloseShape.NONE
    return if (shape == HandshakeCloseShape.NONE) {
        null
    } else {
        val phase = readIdentPhase(client)
        val eof = if (phase == IdentPhase.BEFORE && shape == HandshakeCloseShape.EOF_CANDIDATE) {
            readObservedEof(client)
        } else {
            false
        }
        HandshakeEvidence(phase = phase, eof = eof)
    }
}

/**
 * 由 `SftpFileClient.classifySftpException` 在确认尚未解析服务端 identification 时调用，
 * 仅核对断开形状与输入流 EOF 证据；认证、开通道及已发布会话不进入此分支。
 * 阶段与判据见 docs/specs/sync.md「重试白名单」SFTP 段。
 */
internal fun isHandshakeClose(e: TransportException, eof: Boolean): Boolean =
    when (classifyHandshakeCloseShape(e)) {
        HandshakeCloseShape.EOF_CANDIDATE -> eof
        HandshakeCloseShape.SOCKET_RESET -> true
        HandshakeCloseShape.NONE -> false
    }

/** 无断开原因：sshj 0.41.2 的单参构造一律填 UNKNOWN；null 是防御性等价（仅显式传入 null 才会出现）。 */
private fun hasNoDisconnectReason(e: SSHException): Boolean =
    e.disconnectReason.let { it == null || it == DisconnectReason.UNKNOWN }
