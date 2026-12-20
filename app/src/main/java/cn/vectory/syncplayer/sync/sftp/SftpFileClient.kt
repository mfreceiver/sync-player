package cn.vectory.syncplayer.sync.sftp

import android.content.Context
import android.util.Log
import cn.vectory.syncplayer.data.model.RemoteFile
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.domain.model.MediaKind
import cn.vectory.syncplayer.sync.BatchedRemoteScan
import cn.vectory.syncplayer.sync.CleanupBoundary
import cn.vectory.syncplayer.sync.MAX_QUARANTINE_SCAN_DEPTH
import cn.vectory.syncplayer.sync.QUARANTINE_DIRECTORY
import cn.vectory.syncplayer.sync.QuarantinedRemoteDelete
import cn.vectory.syncplayer.sync.RemoteDeleteAttempt
import cn.vectory.syncplayer.sync.RemoteScanIncompleteException
import cn.vectory.syncplayer.sync.quarantineLaneRelativeDir
import cn.vectory.syncplayer.sync.quarantineRunRelativeDir
import cn.vectory.syncplayer.sync.requireEmptyDeleteQuarantine
import cn.vectory.syncplayer.sync.requireValidQuarantineLaneDir
import cn.vectory.syncplayer.sync.quarantinePath
import cn.vectory.syncplayer.sync.RemotePresence
import cn.vectory.syncplayer.sync.isCanonicalSyncPath
import cn.vectory.syncplayer.sync.isConfirmedRemoteDeleteCurrent
import cn.vectory.syncplayer.sync.syncMediaKind
import cn.vectory.syncplayer.sync.RemoteScanQuarantineBlockedException
import cn.vectory.syncplayer.sync.SyncSafeLog
import cn.vectory.syncplayer.sync.RemoteFileClient
import cn.vectory.syncplayer.sync.RemoteDownloadVersion
import cn.vectory.syncplayer.sync.RemoteDownloadReviewRequired
import cn.vectory.syncplayer.sync.requireDownloadVersion
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.sync.checkNetworkAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.RemoteResourceInfo
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPException
import net.schmizz.sshj.userauth.UserAuthException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class SftpFileClient internal constructor(
    private val context: Context,
    // Test seam only — production callers use the defaults (real sshj SSHClient).
    private val sshClientFactory: () -> SSHClient = ::createDefaultSshClient,
    // AND-090: injectable dispatcher so tests can substitute a TestDispatcher;
    // production keeps Dispatchers.IO.
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : RemoteFileClient, BatchedRemoteScan, QuarantinedRemoteDelete {

    private companion object {
        const val TAG = "SftpFileClient"
        /** Cause-chain walk bound for [findSyncException]. */
        private const val MAX_CAUSE_DEPTH = 16
    }

    private var sshClient: SSHClient? = null
    private var sftpClient: SFTPClient? = null
    private var remoteBasePath: String = ""

    /**
     * 建连出口先取回已有的 [SyncException]。重新分类时，本地主机密钥拒绝和既有类型、
     * 状态规则优先。仅当 [handshake] 确认处于服务端 identification 解析前阶段时，
     * 才经 [isHandshakeClose] 检查握手断开证据；未命中时沿用原规则，无匹配才取
     * [SyncErrorCode.UNKNOWN]。阶段与判据见 docs/specs/sync.md「重试白名单」SFTP 段。
     *
     * @param handshake 仅在 SSHClient.connect() 自身抛错且命中候选形状时采集。
     */
    private fun classifySftpException(
        e: Throwable,
        locallyRejected: Boolean = false,
        handshake: HandshakeEvidence? = null,
    ): SyncErrorCode {
        if (locallyRejected && isHostKeyRejection(e)) return SyncErrorCode.HOST_KEY_MISMATCH
        return when (e) {
            is UserAuthException -> SyncErrorCode.AUTHENTICATION_FAILED
            is SFTPException -> when (e.statusCode) {
                // sshj 状态码直译：存在性/目录性否定 → PATH_NOT_FOUND；权限 → ACCESS_DENIED。
                Response.StatusCode.NO_SUCH_FILE,
                Response.StatusCode.NO_SUCH_PATH,
                Response.StatusCode.INVALID_FILENAME,
                Response.StatusCode.FILE_IS_A_DIRECTORY,
                Response.StatusCode.LINK_LOOP,
                Response.StatusCode.NOT_A_DIRECTORY -> SyncErrorCode.PATH_NOT_FOUND
                Response.StatusCode.PERMISSION_DENIED,
                Response.StatusCode.OP_UNSUPPORTED,
                Response.StatusCode.WRITE_PROTECT -> SyncErrorCode.ACCESS_DENIED
                Response.StatusCode.NO_CONNECTION,
                Response.StatusCode.CONNECITON_LOST -> SyncErrorCode.NETWORK_UNAVAILABLE
                else -> SyncErrorCode.UNKNOWN
            }
            is net.schmizz.sshj.transport.TransportException -> {
                // TransportException covers most connection-level SFTP failures.
                val cause = e.cause
                if (cause is SocketTimeoutException || cause is UnknownHostException) {
                    SyncErrorCode.TIMEOUT
                } else if (handshake?.phase == IdentPhase.BEFORE && isHandshakeClose(e, handshake.eof)) {
                    SyncErrorCode.CONNECTION_REFUSED
                } else {
                    SyncErrorCode.UNKNOWN
                }
            }
            is SocketTimeoutException -> SyncErrorCode.TIMEOUT
            is UnknownHostException -> SyncErrorCode.UNKNOWN_HOST
            is ConnectException -> SyncErrorCode.CONNECTION_REFUSED
            is net.schmizz.sshj.connection.ConnectionException -> SyncErrorCode.UNKNOWN
            else -> SyncErrorCode.UNKNOWN
        }
    }

    /**
     * The single bounded cause-chain walk of this adapter: at most [MAX_CAUSE_DEPTH] nodes
     * starting at [error] itself; chains may be cyclic, so the bound is not optional. Every
     * chain rule here — [findSyncException], [isHostKeyRejection] — goes through it and
     * nowhere else.
     */
    private inline fun findInChain(error: Throwable, matches: (Throwable) -> Boolean): Throwable? {
        var current: Throwable? = error
        repeat(MAX_CAUSE_DEPTH) {
            val node = current ?: return null
            if (matches(node)) return node
            current = node.cause
        }
        return null
    }

    /**
     * Verifier failures raised inside the handshake surface on SSHJ's reader thread, which
     * wraps them in `TransportException(SSHException(e))`. Recover the typed decision so a
     * rejected host key or an unwritable trust store keeps its code instead of being
     * classified as UNKNOWN and retried. Bounded walk: cause chains may be cyclic.
     */
    internal fun findSyncException(error: Throwable): SyncException? =
        findInChain(error) { it is SyncException } as SyncException?

    /**
     * sshj 0.41.2 reports a host key the verifier rejected as a bare
     * `TransportException(HOST_KEY_NOT_VERIFIABLE)`: there is no dedicated exception type and
     * no cause (verified against the library). The disconnect reason constant is
     * is also used for peer disconnects, so the caller additionally requires local rejection evidence.
     */
    private fun isHostKeyRejection(error: Throwable): Boolean = findInChain(error) {
        it is net.schmizz.sshj.transport.TransportException &&
            it.disconnectReason == net.schmizz.sshj.common.DisconnectReason.HOST_KEY_NOT_VERIFIABLE
    } != null

    private enum class AttemptState { OPEN, PUBLISHED, ABANDONED }

    private class ConnectAttempt(private val callerJob: Job) {
        val state = AtomicReference(AttemptState.OPEN)
        val locallyRejected = AtomicBoolean(false)
        var pendingClient: SSHClient? = null
        var handshakeEvidence: HandshakeEvidence? = null

        fun role(connectJob: Job): SyncPlayerHostKeyVerifier.AttemptRole = when (state.get()) {
            AttemptState.PUBLISHED -> SyncPlayerHostKeyVerifier.AttemptRole.PUBLISHED
            AttemptState.OPEN -> if (!connectJob.isCancelled && !callerJob.isCancelled) {
                SyncPlayerHostKeyVerifier.AttemptRole.UNPUBLISHED
            } else {
                SyncPlayerHostKeyVerifier.AttemptRole.INACTIVE
            }
            AttemptState.ABANDONED -> SyncPlayerHostKeyVerifier.AttemptRole.INACTIVE
        }
    }

    private fun establishSftpSession(
        source: SyncSource,
        connectJob: Job,
        session: ConnectAttempt,
    ): Pair<SSHClient, SFTPClient> = runCatching {
        checkNetworkAvailable(context)
        // E4：先登记工厂交回的 SSHClient，握手期间由本次 connect 负责。
        val client = sshClientFactory()
        session.pendingClient = client
        val verifier = SyncPlayerHostKeyVerifier(context)
        val attempt = verifier.openAttempt(source.host, source.port)
        // 协程取消不会打断底层阻塞；校验在信任库锁内区分未发布尝试与已发布会话：
        // 未发布尝试须 OPEN、块内与调用方 Job 均未取消且端点代次未变才进入信任库校验或首次信任；
        // 已发布会话在代次变化后按本会话已验指纹复核且不写库；仅真实异钥比较失败才置 locallyRejected。
        client.addHostKeyVerifier(object : net.schmizz.sshj.transport.verification.HostKeyVerifier {
            override fun verify(hostname: String, port: Int, key: java.security.PublicKey): Boolean {
                val outcome = attempt.verify(hostname, port, key) { session.role(connectJob) }
                if (outcome == SyncPlayerHostKeyVerifier.VerificationOutcome.KEY_MISMATCH) {
                    session.locallyRejected.set(true)
                }
                return outcome == SyncPlayerHostKeyVerifier.VerificationOutcome.ACCEPTED
            }

            override fun findExistingAlgorithms(hostname: String, port: Int): List<String> =
                verifier.findExistingAlgorithms(hostname, port)
        })
        val timeoutMs = 5000
        client.setConnectTimeout(timeoutMs)
        client.setTimeout(timeoutMs)
        runCatching { client.connect(source.host, source.port) }
            .onFailure { failure ->
                if (failure is CancellationException) throw failure
                session.handshakeEvidence = snapshotHandshakeEvidence(client, failure)
            }
            .getOrThrow()
        client.authPassword(source.username, source.password)
        val sftp = client.newSFTPClient()
        client to sftp
    }.onFailure {
        session.state.compareAndSet(AttemptState.OPEN, AttemptState.ABANDONED)
    }.getOrThrow()

    override suspend fun connect(source: SyncSource, remotePath: String) {
        // 握手可直接抛 CE，也可能在阻塞调用正常结束后的 withContext 回程交付取消。
        // 把 catch 放在 withContext 外，待它正常返回后才发布会话字段。
        val session = ConnectAttempt(currentCoroutineContext().job)
        suspend fun cleanupPending() {
            session.state.compareAndSet(AttemptState.OPEN, AttemptState.ABANDONED)
            // 先取走并清空 pending，同一个未发布句柄至多尝试断开一次。
            // 清理及 WARN 的传播见 docs/specs/sync.md「适配器的半建连」胜者表。
            val pending = session.pendingClient
            session.pendingClient = null
            try {
                if (pending != null) {
                    // SSHClient.disconnect() 涉及同步协议 I/O，经 ioDispatcher 执行。外层 NonCancellable 保护释放及其回程；
                    // 内层用 Result 带回失败，在调用方帧取出，避免异常跨调度器时的栈恢复影响对象身份。
                    val released = withContext(NonCancellable) {
                        withContext(ioDispatcher) { runCatching { pending.disconnect() } }
                    }
                    released.getOrThrow()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, SyncSafeLog.failure("SSH partial connection cleanup", e))
            } finally {
                sshClient = null
                sftpClient = null
            }
        }
        runCatching {
            try {
                val established = withContext(ioDispatcher) {
                    establishSftpSession(source, currentCoroutineContext().job, session)
                }
                sshClient = established.first
                sftpClient = established.second
                remoteBasePath = remotePath.trim()
                session.state.compareAndSet(AttemptState.OPEN, AttemptState.PUBLISHED)
            } catch (e: CancellationException) {
                // 取消出口先清理本次 pending，并重置两个连接字段。
                try {
                    cleanupPending()
                } catch (_: CancellationException) {
                    throw e
                }
                throw e
            } catch (e: SyncException) {
                // 已分类的握手失败在此进入清理阶段。
                cleanupPending()
                throw e
            } catch (e: Exception) {
                cleanupPending()
                // CQ-001: 协程已取消时底层调用以普通异常收场 —— 不得包装成 SyncException
                // （否则调用方的取消守卫被绕过，取消被误报为连接失败）。
                currentCoroutineContext().ensureActive()
                // 从 e 本身起查找已有的 SyncException，节点上限由 MAX_CAUSE_DEPTH 定义。
                findSyncException(e)?.let { throw it }
                throw SyncException(
                    classifySftpException(
                        e,
                        session.locallyRejected.get(),
                        handshake = session.handshakeEvidence,
                    ),
                    SyncOperation.CONNECT,
                    host = source.host,
                    cause = e
                )
            }
        }.getOrElse { escaping ->
            // 兜底只处理尚未取走的 pending，此处沿用 cleanupPending 对两个连接字段的清理。
            // 异常合流见 docs/specs/sync.md「适配器的半建连」胜者表。
            if (session.pendingClient != null) CleanupBoundary.handling(escaping) { cleanupPending() }
            throw escaping
        }
    }

    override suspend fun disconnect() {
        withContext(ioDispatcher + NonCancellable) {
            val sftp = sftpClient
            val ssh = sshClient
            sftpClient = null
            sshClient = null

            var cancellation: CancellationException? = null
            try {
                sftp?.close()
            } catch (e: CancellationException) {
                cancellation = e
            } catch (e: Exception) {
                Log.w(TAG, SyncSafeLog.failure("SFTP close", e))
            } finally {
                try {
                    ssh?.disconnect()
                } catch (e: CancellationException) {
                    if (cancellation == null) cancellation = e
                } catch (e: Exception) {
                    Log.w(TAG, SyncSafeLog.failure("SSH disconnect", e))
                }
            }
            cancellation?.let { throw it }
        }
    }

    override suspend fun close() {
        disconnect()
    }

    override suspend fun testConnection(source: SyncSource, remotePath: String): Boolean {
        try {
            connect(source, remotePath)
            disconnect()
            return true
        } catch (e: Exception) {
            disconnect()
            throw e
        }
    }

    override suspend fun listFiles(path: String): List<RemoteFile> {
        val files = mutableListOf<RemoteFile>()
        scanFiles(path) { files.addAll(it) }
        return files
    }

    override suspend fun scanFiles(path: String, onBatch: suspend (List<RemoteFile>) -> Unit) =
        withContext(ioDispatcher) {
            val sftp = sftpClient ?: throw SyncException(SyncErrorCode.NOT_CONNECTED, SyncOperation.BROWSE)
            // ADR-052：先复核扫描根确实是目录——根退化成普通文件时 ls 的结果会被误读成「远端已空」，
            // 进而把全部本地镜像推导成删除。stat 失败（路径不存在等）原样上抛，走既有失败路径。
            // 空根（用户主目录）按 "." 复核，与 probePresence 一致。
            if (sftp.stat(path.ifEmpty { "." }).type != FileMode.Type.DIRECTORY) {
                throw SyncException(SyncErrorCode.PATH_NOT_FOUND, SyncOperation.BROWSE, path = path)
            }
            val batch = ArrayList<RemoteFile>(BatchedRemoteScan.BATCH_SIZE)
            val emit: suspend (RemoteFile) -> Unit = { file ->
                batch.add(file)
                if (batch.size == BatchedRemoteScan.BATCH_SIZE) {
                    onBatch(batch.toList())
                    batch.clear()
                }
            }
            listFilesRecursive(sftp, path, path, emit)
            if (batch.isNotEmpty()) onBatch(batch.toList())
        }

    override suspend fun listDirectories(path: String): List<RemoteFile> = withContext(ioDispatcher) {
        val sftp = sftpClient ?: throw SyncException(SyncErrorCode.NOT_CONNECTED, SyncOperation.BROWSE)
        val result = mutableListOf<RemoteFile>()
        val entries = try {
            sftp.ls(path)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SyncException) {
            throw e
        } catch (e: Exception) {
            // CQ-001: 已取消则终结为 CE，不包装成 SyncException（那会让取消被吞掉）。
            currentCoroutineContext().ensureActive()
            // listDirectories 契约：枚举失败 fail-loud，不降级为空列表
            // （否则 PERMISSION_DENIED/传输故障被浏览 UI 与 testRemotePath 误报为"空目录/可访问"）。
            throw SyncException(classifySftpException(e), SyncOperation.BROWSE, path = path, cause = e)
        }
        for (entry in entries) {
            if (entry.name == "." || entry.name == "..") continue
            if (entry.isDirectory) {
                val fullPath = if (path.endsWith("/")) "$path${entry.name}" else "$path/${entry.name}"
                result.add(
                    RemoteFile(
                        path = fullPath.removePrefix(path).removePrefix("/"),
                        name = entry.name,
                        isDirectory = true,
                        size = entry.attributes.size,
                        lastModified = entry.attributes.mtime * 1000L
                    )
                )
            }
        }
        result
    }

    private suspend fun listFilesRecursive(
        sftp: SFTPClient,
        currentPath: String,
        rootPath: String,
        emit: suspend (RemoteFile) -> Unit
    ) {
        // CQ-001: 递归扫描是长阻塞循环，每个目录级入口先检查取消 ——
        // 取消后不得再访问后续目录（否则取消被推迟到整棵树扫完）。
        currentCoroutineContext().ensureActive()
        // E8 (a) + ADR-052：列目录异常直接上抛（原子树静默丢失会触发误删）；同一目录两次独立
        // 枚举的名字集合必须一致，任何缺失都按未完成处理。
        val entries = completeListing(sftp, currentPath)
        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            if (entry.name == "." || entry.name == "..") continue
            val fullPath = if (currentPath.endsWith("/")) {
                "$currentPath${entry.name}"
            } else {
                "$currentPath/${entry.name}"
            }
            if (entry.name.equals(QUARANTINE_DIRECTORY, ignoreCase = true)) {
                try {
                    if (!entry.isDirectory || !isSftpQuarantineDirClean(sftp, fullPath)) {
                        throw RemoteScanQuarantineBlockedException(remotePath = fullPath)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (e is RemoteScanQuarantineBlockedException) throw e
                    throw RemoteScanQuarantineBlockedException(remotePath = fullPath, cause = e)
                }
                continue
            }
            val mediaNamed = syncMediaKind(entry.name) != MediaKind.OTHER
            when {
                // ADR-052：与媒体文件同名的目录——本地同一个相对路径既可能是它、也可能是它下面的
                // 文件，无法从远端证明「这个路径下没有媒体」。记为阻断路径：不递归，也不当作文件。
                entry.isDirectory -> if (mediaNamed) {
                    emit(blockedSubtreeEntry(entry, fullPath, rootPath))
                } else {
                    listFilesRecursive(sftp, fullPath, rootPath, emit)
                }
                entry.isRegularFile && mediaNamed -> emit(
                    RemoteFile(
                        path = fullPath.removePrefix(rootPath).removePrefix("/"),
                        name = entry.name,
                        isDirectory = false,
                        size = entry.attributes.size,
                        lastModified = entry.attributes.mtime * 1000L
                    )
                )
                // ADR-052：不跟随的符号链接同样记为阻断路径（此前被静默跳过——链接指向的目录从未被枚举）。
                entry.attributes.type == FileMode.Type.SYMLINK -> emit(
                    blockedSubtreeEntry(entry, fullPath, rootPath)
                )
                // 既非目录 / 普通文件 / 链接的类型：条目形态不可判定，整次扫描按未完成处理。
                !entry.isRegularFile -> throw RemoteScanIncompleteException(remotePath = fullPath)
            }
        }
    }

    /** 未被枚举的子树（符号链接、媒体同名目录）：只登记路径，不登记属性。 */
    private fun blockedSubtreeEntry(entry: RemoteResourceInfo, fullPath: String, rootPath: String) = RemoteFile(
        path = fullPath.removePrefix(rootPath).removePrefix("/"),
        name = entry.name,
        isDirectory = true,
        lastModified = 0L,
        blockedSubtree = true,
    )

    /** 两次独立 `ls` 的名字集合必须一致；任何一次抛错原样上抛。 */
    private fun completeListing(sftp: SFTPClient, path: String): List<RemoteResourceInfo> {
        val first = sftp.ls(path)
        val second = sftp.ls(path)
        val names = first.asSequence().map { it.name }.toSet()
        if (first.size != second.size || names != second.asSequence().map { it.name }.toSet()) {
            throw RemoteScanIncompleteException(remotePath = path)
        }
        return first
    }

    override suspend fun downloadTo(
        remotePath: String,
        sink: java.io.OutputStream,
        onProgress: ((transferred: Long, total: Long) -> Unit)?
    ): Boolean = download(remotePath, sink, onProgress, expected = null)

    override suspend fun downloadConfirmedTo(
        remotePath: String,
        expected: RemoteDownloadVersion,
        sink: java.io.OutputStream,
        onProgress: ((transferred: Long, total: Long) -> Unit)?,
    ): Boolean = download(remotePath, sink, onProgress, expected)

    private fun downloadPath(remotePath: String): String =
        if (remoteBasePath.isEmpty()) remotePath else "${remoteBasePath.trimEnd('/')}/$remotePath"

    override suspend fun verifyDownloadVersion(remotePath: String, expected: RemoteDownloadVersion) =
        withContext(ioDispatcher) {
            requireDownloadVersion { sftpClient?.lstat(downloadPath(remotePath))?.matches(expected) == true }
        }

    private suspend fun download(
        remotePath: String,
        sink: java.io.OutputStream,
        onProgress: ((transferred: Long, total: Long) -> Unit)?,
        expected: RemoteDownloadVersion?,
    ): Boolean = withContext(ioDispatcher) {
        val sftp = sftpClient ?: throw SyncException(SyncErrorCode.NOT_CONNECTED, SyncOperation.DOWNLOAD)
        try {
            val fullRemotePath = downloadPath(remotePath)
            if (expected != null) requireDownloadVersion { sftp.lstat(fullRemotePath).matches(expected) }
            val totalSize = expected?.size ?: sftp.stat(fullRemotePath).size
            val buffer = ByteArray(64 * 1024)
            var transferred = 0L
            sftp.open(fullRemotePath).use { rf ->
                if (expected != null) requireDownloadVersion { rf.fetchAttributes().matches(expected) }
                var offset = 0L
                var zeroReadRetries = 0
                while (offset < totalSize) {
                    val len = minOf(buffer.size.toLong(), totalSize - offset).toInt()
                    val bytesRead = rf.read(offset, buffer, 0, len)
                    if (bytesRead < 0) break
                    if (bytesRead == 0) {
                        zeroReadRetries++
                        if (zeroReadRetries > 5) {
                            throw SyncException(
                                SyncErrorCode.DOWNLOAD_FAILED, SyncOperation.DOWNLOAD,
                                path = remotePath, cause = java.io.IOException("SFTP stream stalled (0 bytes repeated)")
                            )
                        }
                        // Brief yield to avoid busy spin
                        kotlinx.coroutines.yield()
                        continue
                    }
                    zeroReadRetries = 0
                    sink.write(buffer, 0, bytesRead)
                    offset += bytesRead
                    transferred += bytesRead
                    onProgress?.invoke(transferred, totalSize)
                    // Cooperative cancellation check after each chunk read
                    currentCoroutineContext().ensureActive()
                }
                if (offset < totalSize) {
                    throw SyncException(
                        SyncErrorCode.DOWNLOAD_FAILED, SyncOperation.DOWNLOAD,
                        path = remotePath, expectedBytes = totalSize, actualBytes = offset,
                        cause = java.io.IOException("SFTP download truncated")
                    )
                }
                if (expected != null) requireDownloadVersion { rf.fetchAttributes().matches(expected) }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: SyncException) {
            throw e
        } catch (e: Exception) {
            // CQ-001: 已取消则终结为 CE，不包装成 DOWNLOAD_FAILED。
            currentCoroutineContext().ensureActive()
            findSyncException(e)?.let { throw it }
            val code = classifySftpException(e).let {
                if (it == SyncErrorCode.UNKNOWN && e !is SFTPException) SyncErrorCode.DOWNLOAD_FAILED else it
            }
            if (expected != null && code == SyncErrorCode.PATH_NOT_FOUND) throw RemoteDownloadReviewRequired(e)
            throw SyncException(code, SyncOperation.DOWNLOAD, path = remotePath, cause = e)
        }
    }

    private fun quarantineRootPath(): String = downloadPath(QUARANTINE_DIRECTORY)

    override suspend fun verifyDeleteQuarantineClean() {
        withContext(ioDispatcher) {
            val sftp = sftpClient ?: throw SyncException(SyncErrorCode.NOT_CONNECTED, SyncOperation.DELETE)
            val dir = quarantineRootPath()
            requireEmptyDeleteQuarantine { isSftpQuarantineTreeClean(sftp, dir) }
        }
    }

    override suspend fun ensureDeleteQuarantineLanes(runId: String, laneIndices: List<Int>) {
        withContext(ioDispatcher) {
            val sftp = sftpClient ?: throw SyncException(SyncErrorCode.NOT_CONNECTED, SyncOperation.DELETE)
            ensureSftpQuarantineLanes(sftp, ::downloadPath, runId, laneIndices) {
                classifySftpException(it)
            }
        }
    }

    override suspend fun verifyDeleteQuarantineLaneEmpty(runId: String, laneIndex: Int) {
        withContext(ioDispatcher) {
            val sftp = sftpClient ?: throw SyncException(SyncErrorCode.NOT_CONNECTED, SyncOperation.DELETE)
            val laneDir = downloadPath(quarantineLaneRelativeDir(runId, laneIndex))
            requireEmptyDeleteQuarantine { isSftpDeleteQuarantineLaneEmpty(sftp, laneDir) }
        }
    }

    override suspend fun quarantineAndDelete(
        path: String,
        expected: RemoteDownloadVersion,
        scanId: String,
        quarantineLaneDir: String?,
        stillAuthorized: suspend () -> Boolean,
    ): Unit {
        // Fail-closed default stays `true`; declaring "no rename yet" must happen before the
        // dispatcher switch so a cancellation while still parked cannot be misread as uncertain.
        currentCoroutineContext()[RemoteDeleteAttempt]?.renameMayHaveRun = false
        sftpQuarantineAndDeleteOnIo(path, expected, scanId, quarantineLaneDir, stillAuthorized)
    }

    private suspend fun sftpQuarantineAndDeleteOnIo(
        path: String,
        expected: RemoteDownloadVersion,
        scanId: String,
        quarantineLaneDir: String?,
        stillAuthorized: suspend () -> Boolean,
    ): Unit = withContext(ioDispatcher) {
        val attempt = currentCoroutineContext()[RemoteDeleteAttempt]
        val sftp = sftpClient ?: throw SyncException(SyncErrorCode.NOT_CONNECTED, SyncOperation.DELETE)
        try {
            val laneDir = quarantineLaneDir?.also(::requireValidQuarantineLaneDir)
            val targetRelativeDir = laneDir ?: QUARANTINE_DIRECTORY
            val request = SftpQuarantineRequest(
                sftp = sftp,
                path = path,
                original = downloadPath(path),
                isolated = downloadPath(quarantinePath(path, scanId, targetRelativeDir)),
                quarantineDir = downloadPath(targetRelativeDir),
                isLaneScoped = laneDir != null,
                expected = expected,
                attempt = attempt,
            )
            sftpQuarantineRenameStep(request, stillAuthorized)
            sftpQuarantineDeleteStep(request, stillAuthorized)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SyncException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            throw SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE, cause = e)
        }
    }

    override suspend fun probePresence(remotePath: String): RemotePresence = withContext(ioDispatcher) {
        val sftp = sftpClient ?: return@withContext RemotePresence.Unknown(SyncErrorCode.NOT_CONNECTED)
        if (!remotePath.isCanonicalSyncPath()) {
            return@withContext RemotePresence.Unknown(SyncErrorCode.SCAN_INCOMPLETE)
        }
        val root = remoteBasePath.ifEmpty { "." }
        val prefix = root.trimEnd('/') + "/"
        try {
            try {
                sftp.lstat(prefix + remotePath)
                return@withContext RemotePresence.Present
            } catch (e: SFTPException) {
                if (e.statusCode != Response.StatusCode.NO_SUCH_FILE &&
                    e.statusCode != Response.StatusCode.NO_SUCH_PATH
                ) throw e
            }
            if (sftp.stat(root).type != FileMode.Type.DIRECTORY) {
                return@withContext RemotePresence.Unknown(SyncErrorCode.PATH_NOT_FOUND)
            }
            val quarantine = prefix + QUARANTINE_DIRECTORY
            try {
                if (!isSftpQuarantineTreeClean(sftp, quarantine)) {
                    return@withContext RemotePresence.Unknown(SyncErrorCode.SCAN_QUARANTINE_BLOCKED)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("SwallowedException") _: Exception) {
                currentCoroutineContext().ensureActive()
                return@withContext RemotePresence.Unknown(SyncErrorCode.SCAN_QUARANTINE_BLOCKED)
            }
            RemotePresence.ProvenAbsent
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            RemotePresence.Unknown(classifySftpException(e))
        }
    }

    override suspend fun deleteFile(remotePath: String): Boolean = withContext(ioDispatcher) {
        val sftp = sftpClient ?: throw SyncException(SyncErrorCode.NOT_CONNECTED, SyncOperation.DELETE)
        try {
            val fullRemotePath = if (remoteBasePath.isNotEmpty()) "$remoteBasePath/$remotePath" else remotePath
            sftp.rm(fullRemotePath)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: SFTPException) {
            // CQ-001: 已取消则终结为 CE，不包装成 REMOTE_DELETE_FAILED。
            currentCoroutineContext().ensureActive()
            if (e.statusCode == Response.StatusCode.NO_SUCH_FILE) {
                // BUG-009: 幂等——远端「本来就不存在」（TOCTOU：扫描时在、执行时已被并发方
                // 删除）按成功语义处理，与 SMB `!exists → false` 契约对齐；误报
                // REMOTE_DELETE_FAILED 会把可收敛动作计为失败（PARTIAL_FAILED 误报）。
                return@withContext false
            }
            // 仅 NO_SUCH_FILE 判幂等；PERMISSION_DENIED 等其余状态码仍是真失败（「删不掉」
            // 绝不能被吞成成功，否则远端泄漏成为 silent 垃圾）。
            throw SyncException(
                SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE,
                path = remotePath, cause = e
            )
        } catch (e: Exception) {
            // CQ-001: 已取消则终结为 CE，不包装成 REMOTE_DELETE_FAILED。
            currentCoroutineContext().ensureActive()
            throw SyncException(
                SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE,
                path = remotePath, cause = e
            )
        }
    }
}

private fun FileAttributes.matches(expected: RemoteDownloadVersion): Boolean =
    type == FileMode.Type.REGULAR && has(FileAttributes.Flag.SIZE) &&
        has(FileAttributes.Flag.ACMODTIME) && size == expected.size && mtime * 1000L == expected.modifiedTime

private data class SftpQuarantineRequest(
    val sftp: SFTPClient,
    val path: String,
    val original: String,
    val isolated: String,
    val quarantineDir: String,
    val isLaneScoped: Boolean,
    val expected: RemoteDownloadVersion,
    val attempt: RemoteDeleteAttempt?,
)

private suspend fun isSftpQuarantineTreeClean(sftp: SFTPClient, dir: String): Boolean {
    val attrs = try {
        sftp.lstat(dir)
    } catch (e: SFTPException) {
        if (e.statusCode == Response.StatusCode.NO_SUCH_FILE) return true
        throw e
    }
    return attrs.type == FileMode.Type.DIRECTORY && isSftpQuarantineDirClean(sftp, dir)
}

private suspend fun isSftpQuarantineDirClean(sftp: SFTPClient, dir: String, depth: Int = 0): Boolean {
    currentCoroutineContext().ensureActive()
    if (depth > MAX_QUARANTINE_SCAN_DEPTH) return false
    return sftp.ls(dir).all { entry ->
        currentCoroutineContext().ensureActive()
        when {
            entry.name == "." || entry.name == ".." -> true
            !entry.isDirectory -> false
            else -> {
                val childPath = if (dir.endsWith("/")) "$dir${entry.name}" else "$dir/${entry.name}"
                isSftpQuarantineDirClean(sftp, childPath, depth + 1)
            }
        }
    }
}

private suspend fun ensureSftpQuarantineLanes(
    sftp: SFTPClient,
    resolvePath: (String) -> String,
    runId: String,
    laneIndices: List<Int>,
    classify: (Throwable) -> SyncErrorCode,
) {
    try {
        ensureSftpDirExists(sftp, resolvePath(QUARANTINE_DIRECTORY))
        ensureSftpDirExists(sftp, resolvePath(quarantineRunRelativeDir(runId)))
        for (laneIndex in laneIndices) {
            currentCoroutineContext().ensureActive()
            ensureSftpDirExists(sftp, resolvePath(quarantineLaneRelativeDir(runId, laneIndex)))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        currentCoroutineContext().ensureActive()
        throw (e as? SyncException) ?: SyncException(
            classify(e).takeIf { it != SyncErrorCode.UNKNOWN } ?: SyncErrorCode.REMOTE_DELETE_FAILED,
            SyncOperation.DELETE,
            cause = e,
        )
    }
}

private fun ensureSftpDirExists(sftp: SFTPClient, dir: String) {
    val attrs = try {
        sftp.lstat(dir)
    } catch (e: SFTPException) {
        if (e.statusCode != Response.StatusCode.NO_SUCH_FILE) throw e
        sftp.mkdir(dir)
        sftp.lstat(dir)
    }
    if (attrs.type != FileMode.Type.DIRECTORY) {
        throw SyncException(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, SyncOperation.DELETE)
    }
}

private fun isSftpDeleteQuarantineLaneEmpty(sftp: SFTPClient, dir: String): Boolean {
    val attrs = sftp.lstat(dir)
    return attrs.type == FileMode.Type.DIRECTORY &&
        sftp.ls(dir).none { it.name != "." && it.name != ".." }
}

private suspend fun isSftpStandaloneQuarantineEmpty(sftp: SFTPClient, dir: String): Boolean {
    ensureSftpDirExists(sftp, dir)
    return isSftpQuarantineDirClean(sftp, dir)
}

private suspend fun sftpQuarantineRenameStep(
    request: SftpQuarantineRequest,
    stillAuthorized: suspend () -> Boolean,
) {
    val preStart = System.nanoTime()
    val preMatches = request.sftp.lstat(request.original).matches(request.expected)
    request.attempt?.let { it.preStatNanos += System.nanoTime() - preStart }
    if (!preMatches || !stillAuthorized() || !isConfirmedRemoteDeleteCurrent(request.path)) {
        throw SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)
    }
    requireEmptyDeleteQuarantine {
        if (request.isLaneScoped) {
            isSftpDeleteQuarantineLaneEmpty(request.sftp, request.quarantineDir)
        } else {
            isSftpStandaloneQuarantineEmpty(request.sftp, request.quarantineDir)
        }
    }
    currentCoroutineContext().ensureActive()
    request.attempt?.renameMayHaveRun = true
    val renameStart = System.nanoTime()
    request.sftp.rename(request.original, request.isolated)
    request.attempt?.let { it.renameNanos += System.nanoTime() - renameStart }
}

private suspend fun sftpQuarantineDeleteStep(
    request: SftpQuarantineRequest,
    stillAuthorized: suspend () -> Boolean,
) {
    val postStart = System.nanoTime()
    val postMatches = request.sftp.lstat(request.isolated).matches(request.expected)
    request.attempt?.let { it.postStatNanos += System.nanoTime() - postStart }
    if (!postMatches || !stillAuthorized() || !isConfirmedRemoteDeleteCurrent(request.path)) {
        throw SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)
    }
    currentCoroutineContext().ensureActive()
    val rmStart = System.nanoTime()
    request.sftp.rm(request.isolated)
    request.attempt?.let { it.rmNanos += System.nanoTime() - rmStart }
}
