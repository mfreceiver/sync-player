package cn.vectory.syncplayer.sync.smb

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
import cn.vectory.syncplayer.sync.quarantineLaneRelativeDir
import cn.vectory.syncplayer.sync.quarantineRunRelativeDir
import cn.vectory.syncplayer.sync.requireEmptyDeleteQuarantine
import cn.vectory.syncplayer.sync.requireValidQuarantineLaneDir
import cn.vectory.syncplayer.sync.quarantinePath
import cn.vectory.syncplayer.sync.RemotePresence
import cn.vectory.syncplayer.sync.isCanonicalSyncPath
import cn.vectory.syncplayer.sync.isConfirmedRemoteDeleteCurrent
import cn.vectory.syncplayer.sync.syncMediaKind
import cn.vectory.syncplayer.sync.SyncSafeLog
import cn.vectory.syncplayer.sync.RemoteFileClient
import cn.vectory.syncplayer.sync.RemoteDownloadVersion
import cn.vectory.syncplayer.sync.RemoteDownloadReviewRequired
import cn.vectory.syncplayer.sync.requireDownloadVersion
import cn.vectory.syncplayer.sync.RemoteScanIncompleteException
import cn.vectory.syncplayer.sync.RemoteScanQuarantineBlockedException
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.domain.sync.normalizeSmbPath
import cn.vectory.syncplayer.sync.checkNetworkAvailable
import jcifs.SmbConstants
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbAuthException
import jcifs.smb.SmbException
import jcifs.smb.SmbFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.Properties

/**
 * Test seam only — production callers construct real [SmbFile] instances from
 * url + context (identical behavior).
 */
internal fun interface SmbFileFactory {
    fun create(url: String, context: jcifs.CIFSContext): SmbFile
}

/**
 * Per-connect credentialed CIFS context factory. Production callers build [SmbConnectContext]
 * (same properties and authenticator, plus per-context tracking to close sockets left open by
 * failed/cancelled negotiation when closed; ADR-034 / ADR-037); tests may inject a recording
 * or fake factory. The returned context is the one [SmbFileClient.connect] hands to
 * [SmbFileFactory]: after a successful handshake [SmbFileClient.disconnect] closes it, and
 * after a failed or cancelled one [SmbFileClient.connect] closes it itself.
 */
internal fun interface SmbContextFactory {
    fun create(properties: Properties, credentials: NtlmPasswordAuthenticator): jcifs.CIFSContext
}

private fun browseDirectorySegment(rawName: String): String? {
    val segment = rawName.removeSuffix("/")
    if (segment.isEmpty() || '/' in segment) return null
    return segment.takeIf { normalizeSmbPath(it) == it }
}

class SmbFileClient internal constructor(
    private val context: Context,
    private val smbFileFactory: SmbFileFactory = SmbFileFactory { url, ctx -> SmbFile(url, ctx) },
    private val smbContextFactory: SmbContextFactory = SmbContextFactory { props, authenticator ->
        SmbConnectContext.create(props).withCredentials(authenticator)
    },
    // AND-090: injectable dispatcher — same rationale as SftpFileClient.
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : RemoteFileClient, BatchedRemoteScan, QuarantinedRemoteDelete {

    private companion object {
        const val TAG = "SmbFileClient"
        /** Cause-chain walk bound for [classifySmbException] (aligned with SftpFileClient). */
        private const val MAX_CAUSE_DEPTH = 16
        private const val DEFAULT_SMB_PORT = 445

        /** `SmbTransportImpl.ensureConnected()`: `"Failed to connect:" + address` (jcifs-ng 2.1.10). */
        private const val NEGOTIATE_WRAPPER_PREFIX = "failed to connect:"

        /**
         * `SmbTransportImpl.negotiatePeek()` EOF message (jcifs-ng 2.1.10). Required by
         * [isNegotiateDisconnect] because payload-size validation in the same method raises a bare
         * `IOException("Invalid payload size:...")` of the exact same class.
         */
        private const val NEGOTIATE_CLOSED_MESSAGE = "transport closed in negotiate"
    }

    private var cifsContext: jcifs.CIFSContext? = null
    private var currentHost: String = ""
    private var currentAuthority: String = ""
    private var currentPort: Int = DEFAULT_SMB_PORT
    private var shareName: String = ""
    private var subPath: String = ""

    private fun smbUrl(authority: String, relative: String = ""): String = "smb://$authority/$relative"

    private fun shareRootUrl(): String {
        val base = if (subPath.isNotEmpty()) "$subPath/" else ""
        return smbUrl(currentAuthority, "$shareName/$base")
    }

    private fun classifyByTypeOrStatus(e: Throwable): SyncErrorCode? = when (e) {
        is SmbAuthException -> SyncErrorCode.AUTHENTICATION_FAILED
        is SmbException -> when (e.ntStatus) {
            jcifs.smb.NtStatus.NT_STATUS_ACCESS_DENIED,
            jcifs.smb.NtStatus.NT_STATUS_NETWORK_ACCESS_DENIED -> SyncErrorCode.ACCESS_DENIED
            jcifs.smb.NtStatus.NT_STATUS_BAD_NETWORK_NAME,
            jcifs.smb.NtStatus.NT_STATUS_OBJECT_NAME_NOT_FOUND,
            jcifs.smb.NtStatus.NT_STATUS_OBJECT_PATH_NOT_FOUND,
            jcifs.smb.NtStatus.NT_STATUS_NO_SUCH_FILE,
            jcifs.smb.NtStatus.NT_STATUS_NOT_FOUND -> SyncErrorCode.PATH_NOT_FOUND
            jcifs.smb.NtStatus.NT_STATUS_LOGON_FAILURE -> SyncErrorCode.AUTHENTICATION_FAILED
            else -> null
        }
        is jcifs.util.transport.ConnectionTimeoutException,
        is java.net.SocketTimeoutException -> SyncErrorCode.TIMEOUT
        is java.net.UnknownHostException -> SyncErrorCode.UNKNOWN_HOST
        is java.net.ConnectException -> SyncErrorCode.CONNECTION_REFUSED
        else -> null
    }

    private fun classifySmbMessageFallback(e: Throwable): SyncErrorCode = if (e !is SmbException) {
        SyncErrorCode.UNKNOWN
    } else {
        // 英文关键字匹配仅回退给最外层 String-ctor 异常（ntStatus = NT_STATUS_UNSUCCESSFUL）。
        val msg = e.message.orEmpty().lowercase()
        when {
            msg.contains("bad network name") ||
                msg.contains("no such file") ||
                msg.contains("not found") -> SyncErrorCode.PATH_NOT_FOUND
            msg.contains("access denied") ||
                msg.contains("access is denied") -> SyncErrorCode.ACCESS_DENIED
            msg.contains("logon failure") -> SyncErrorCode.AUTHENTICATION_FAILED
            // 类型、NT 状态及最外层旧状态短语均未命中，最后检查 NEGOTIATE 断开。
            // 此处仍未命中才取 UNKNOWN。见 docs/specs/sync.md「Known Residual Risks」第 2 条。
            msg.startsWith(NEGOTIATE_WRAPPER_PREFIX) && isNegotiateDisconnect(e) ->
                SyncErrorCode.CONNECTION_REFUSED
            else -> SyncErrorCode.UNKNOWN
        }
    }

    /**
     * [classifySmbMessageFallback] 在既有优先规则落空且外层前缀匹配后调用。
     * 只核验 NEGOTIATE 断开证据，错误码由调用方决定。
     * 见 docs/specs/sync.md「Known Residual Risks」第 2 条。
     */
    private fun isNegotiateDisconnect(e: SmbException): Boolean {
        val inner = (e.cause as? jcifs.util.transport.TransportException)?.cause ?: return false
        return when (inner.javaClass) {
            java.io.IOException::class.java -> inner.message == NEGOTIATE_CLOSED_MESSAGE
            java.net.SocketException::class.java -> inner.message?.contains("reset", ignoreCase = true) == true
            else -> false
        }
    }

    /**
     * 沿 cause 链从外向内最多查 [MAX_CAUSE_DEPTH] 个节点，首个类型或 NT 状态匹配优先。
     * 遍历落空后由 [classifySmbMessageFallback] 先查最外层旧状态短语，再查 NEGOTIATE
     * 断开证据。全部未命中才取 [SyncErrorCode.UNKNOWN]，下载出口再将其转为下载失败。
     * 见 docs/specs/sync.md「Known Residual Risks」第 2 条。
     */
    private fun classifySmbException(e: Throwable): SyncErrorCode {
        var current: Throwable? = e
        var matched: SyncErrorCode? = null
        repeat(MAX_CAUSE_DEPTH) {
            val node = current
            if (matched == null && node != null) {
                matched = classifyByTypeOrStatus(node)
                val next = node.cause
                current = if (next === node) null else next
            }
        }
        return matched ?: classifySmbMessageFallback(e)
    }

    /** Session state produced by a fully successful handshake, published only on success. */
    private data class SmbSession(
        val cifsContext: jcifs.CIFSContext,
        val host: String,
        val authority: String,
        val port: Int,
        val shareName: String,
        val subPath: String
    )

    /**
     * 连接探测（AND-010）：不枚举根/共享目录项（避免 O(目录项数) 网络 IO）。
     * - 根路径（`/`）：jcifs-ng 对根 URL 的 `exists()` 不建 TCP 连接且另走名称查询，
     *   改为直接以 `root.connect()` 的 `IPC$` 树连接完成建连、协商与认证，不再二次 `exists()`。
     * - 共享/子目录路径：`dir.exists()` 会先建立树连接再查询路径属性。
     * 探测失败时 [creds] 尚未发布，由 [connect] 释放（ADR-034）。
     */
    private suspend fun probeSession(
        endpoint: SmbEndpoint,
        remotePath: String,
        creds: jcifs.CIFSContext
    ): SmbSession {
        val trimmedPath = remotePath.trim('/').ifEmpty { "/" }
        return if (trimmedPath == "/") {
            val root = smbFileFactory.create(smbUrl(endpoint.authority), creds)
            currentCoroutineContext().ensureActive()
            root.connect()
            SmbSession(creds, endpoint.host, endpoint.authority, endpoint.port, "", "")
        } else {
            val pathParts = trimmedPath.split("/")
            val shareName = pathParts.firstOrNull() ?: ""
            val subPath = pathParts.drop(1).joinToString("/")
            val url = if (subPath.isNotEmpty()) {
                smbUrl(endpoint.authority, "$shareName/$subPath/")
            } else {
                smbUrl(endpoint.authority, "$shareName/")
            }
            val dir = smbFileFactory.create(url, creds)
            if (!dir.exists()) throw SyncException(
                SyncErrorCode.PATH_NOT_FOUND, SyncOperation.CONNECT, host = endpoint.host
            )
            SmbSession(creds, endpoint.host, endpoint.authority, endpoint.port, shareName, subPath)
        }
    }

    override suspend fun connect(source: SyncSource, remotePath: String) {
        // 握手可直接抛 CE，也可能在阻塞调用正常结束后的 withContext 回程交付取消。
        // 把 catch 放在 withContext 外，待它正常返回后才发布会话字段。
        var pendingContext: jcifs.CIFSContext? = null
        var validatedHost: String? = null
        suspend fun cleanupPending(clearSession: Boolean = true) {
            // 先取走并清空 pending，同一个未发布句柄至多尝试关闭一次。
            // 清理及 WARN 的传播见 docs/specs/sync.md「适配器的半建连」胜者表。
            val pending = pendingContext
            pendingContext = null
            try {
                if (pending != null) {
                    // CIFSContext.close() 可能阻塞，经 ioDispatcher 执行。外层 NonCancellable 保护释放及其回程；
                    // 内层用 Result 带回失败，在调用方帧取出，避免异常跨调度器时的栈恢复影响对象身份。
                    val released = withContext(NonCancellable) {
                        withContext(ioDispatcher) { runCatching { pending.close() } }
                    }
                    released.getOrThrow()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, SyncSafeLog.failure("SMB partial connection cleanup", e))
            } finally {
                if (clearSession) {
                    cifsContext = null
                }
            }
        }
        runCatching {
            try {
                val session = withContext(ioDispatcher) {
                    val authority = authority(source.host, source.port)
                    validatedHost = authority.host
                    val normalizedPath = normalizeSmbPath(remotePath)
                        ?: throw SyncException(SyncErrorCode.UNKNOWN, SyncOperation.CONNECT)
                    try {
                        checkNetworkAvailable(context)
                    } catch (e: SyncException) {
                        currentCoroutineContext().ensureActive()
                        throw e
                    }
                    val props = Properties()
                    props.setProperty("jcifs.smb.client.minVersion", "SMB202")
                    props.setProperty("jcifs.smb.client.maxVersion", "SMB311")
                    val timeoutMs = "5000"
                    props.setProperty("jcifs.smb.client.responseTimeout", timeoutMs)
                    props.setProperty("jcifs.smb.client.soTimeout", timeoutMs)
                    val authenticator = NtlmPasswordAuthenticator(null, source.username, source.password)
                    val creds = smbContextFactory.create(props, authenticator)
                    // E4：先登记工厂交回的 context，探测期间由本次 connect 负责。
                    pendingContext = creds
                    probeSession(authority, normalizedPath, creds)
                }
                // 发布字段前再判活，确保阻塞探测期间发生的取消不被吞，也不发布已取消会话。
                currentCoroutineContext().ensureActive()
                cifsContext = session.cifsContext
                currentHost = session.host
                currentAuthority = session.authority
                currentPort = session.port
                shareName = session.shareName
                subPath = session.subPath
                // 发布完成：这个 context 从现在起归 disconnect() 负责，不再是待释放句柄。
                pendingContext = null
            } catch (e: CancellationException) {
                // 取消出口先清理本次 pending 并清空 cifsContext，后续浏览据此检查连接状态。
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
                throw SyncException(
                    classifySmbException(e), SyncOperation.CONNECT, host = validatedHost, cause = e
                )
            }
        }.getOrElse { escaping ->
            // 兜底只处理尚未取走的 pending，并保留先前发布的 cifsContext 供 disconnect() 使用。
            // 异常合流见 docs/specs/sync.md「适配器的半建连」胜者表。
            if (pendingContext != null) CleanupBoundary.handling(escaping) { cleanupPending(clearSession = false) }
            throw escaping
        }
    }

    override suspend fun disconnect() {
        withContext(ioDispatcher + NonCancellable) {
            try {
                cifsContext?.close()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, SyncSafeLog.failure("SMB disconnect", e))
            } finally {
                cifsContext = null
            }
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
            val ctx = cifsContext ?: throw SyncException(SyncErrorCode.NOT_CONNECTED, SyncOperation.BROWSE)
            val normalized = normalizeSmbPath(path) ?: throw RemoteScanIncompleteException()
            val pathParts = normalized.trim('/').split("/")
            val share = pathParts.firstOrNull() ?: ""
            val remoteSubPath = pathParts.drop(1).joinToString("/")
            // E8: 空 share = root 扫描。root 之下条目的相对路径在本客户端模型中不可构造
            // （URL 无 share 段），任何"成功"输出（空列表/垃圾路径）都会让 dryRun 推导
            // DELETE_LOCAL —— 必须在枚举之前失败，绝不返回快照。
            if (share.isEmpty()) throw RemoteScanIncompleteException()
            val url = if (remoteSubPath.isNotEmpty()) {
                smbUrl(currentAuthority, "$share/$remoteSubPath/")
            } else {
                smbUrl(currentAuthority, "$share/")
            }
            val dir = smbFileFactory.create(url, ctx)
            if (!dir.exists() || !dir.isDirectory) throw SyncException(
                SyncErrorCode.PATH_NOT_FOUND, SyncOperation.BROWSE, path = path
            )
            val batch = ArrayList<RemoteFile>(BatchedRemoteScan.BATCH_SIZE)
            val emit: suspend (RemoteFile) -> Unit = { file ->
                batch.add(file)
                if (batch.size == BatchedRemoteScan.BATCH_SIZE) {
                    onBatch(batch.toList())
                    batch.clear()
                }
            }
            listFilesRecursive(dir, share, remoteSubPath, emit)
            if (batch.isNotEmpty()) onBatch(batch.toList())
        }

    suspend fun listShares(): List<RemoteFile> = withContext(ioDispatcher) {
        val ctx = cifsContext ?: throw SyncException(SyncErrorCode.NOT_CONNECTED, SyncOperation.BROWSE)
        if (currentPort != DEFAULT_SMB_PORT) {
            throw SyncException(SyncErrorCode.UNKNOWN, SyncOperation.BROWSE, host = currentHost)
        }
        val result = mutableListOf<RemoteFile>()
        val smbFile = smbFileFactory.create(smbUrl(currentAuthority), ctx)
        val shares = try {
            // jcifs-ng 语义查证（SmbEnumerationUtil.listFiles, 2.1.10）：内部聚合
            // ArrayList 后 toArray 返回，实现上**不会返回 null**——空目录 = 空数组，
            // IO/权限失败 = 抛 SmbException。null 分支仅作防御：null 不可能表示
            // "空"，一旦出现即按枚举失败处理（与 listFilesRecursive 中
            // null → RemoteScanIncompleteException 的判据一致）。
            smbFile.listFiles() ?: throw SyncException(
                SyncErrorCode.UNKNOWN, SyncOperation.BROWSE, host = currentHost
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: SyncException) {
            throw e
        } catch (e: Exception) {
            // CQ-001: 已取消则终结为 CE，不包装成 SyncException。
            currentCoroutineContext().ensureActive()
            Log.w(TAG, SyncSafeLog.failure("SMB share listing", e))
            // listDirectories 契约：枚举失败 fail-loud（根路径浏览经此委托），
            // 不降级为空列表（否则共享枚举被拒被误报为"空目录"）。
            throw SyncException(
                classifySmbException(e), SyncOperation.BROWSE, host = currentHost, cause = e
            )
        }
        for (share in shares) {
            try {
                val name = if (share.isDirectory) browseDirectorySegment(share.name) else null
                if (name != null) {
                    result.add(
                        RemoteFile(
                            path = name,
                            name = name,
                            isDirectory = true,
                            size = 0,
                            lastModified = share.lastModified
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // CQ-001: 已取消则终结为 CE，不再 continue 访问后续 share 条目。
                currentCoroutineContext().ensureActive()
                Log.w(TAG, SyncSafeLog.failure("SMB share entry", e))
            }
        }
        result
    }

    override suspend fun listDirectories(path: String): List<RemoteFile> = withContext(ioDispatcher) {
        val ctx = cifsContext ?: throw SyncException(SyncErrorCode.NOT_CONNECTED, SyncOperation.BROWSE)

        val normalized = normalizeSmbPath(path)
            ?: throw SyncException(SyncErrorCode.UNKNOWN, SyncOperation.BROWSE)
        val trimmedPath = normalized.trim('/')
        if (trimmedPath.isEmpty()) {
            return@withContext listShares()
        }

        val result = mutableListOf<RemoteFile>()
        val pathParts = trimmedPath.split("/")
        val share = pathParts.firstOrNull() ?: ""
        val remoteSubPath = pathParts.drop(1).joinToString("/")
        val url = if (remoteSubPath.isNotEmpty()) {
            smbUrl(currentAuthority, "$share/$remoteSubPath/")
        } else {
            smbUrl(currentAuthority, "$share/")
        }
        val dir = smbFileFactory.create(url, ctx)
        if (!dir.exists() || !dir.isDirectory) throw SyncException(
            SyncErrorCode.PATH_NOT_FOUND, SyncOperation.BROWSE, path = path
        )
        val children = try {
            // null 语义同 listShares：jcifs-ng 不会返回 null，防御性 null 按枚举失败处理。
            dir.listFiles() ?: throw SyncException(
                SyncErrorCode.UNKNOWN, SyncOperation.BROWSE, path = path
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: SyncException) {
            throw e
        } catch (e: Exception) {
            // CQ-001: 已取消则终结为 CE，不包装成 SyncException。
            currentCoroutineContext().ensureActive()
            Log.w(TAG, SyncSafeLog.failure("SMB directory listing", e))
            // listDirectories 契约：枚举失败 fail-loud，不降级为空列表
            // （否则 ACCESS_DENIED/传输故障被浏览 UI 与 testRemotePath 误报为"空目录/可访问"）。
            throw SyncException(classifySmbException(e), SyncOperation.BROWSE, path = path, cause = e)
        }
        for (child in children) {
            try {
                val name = if (child.isDirectory) browseDirectorySegment(child.name) else null
                if (name != null) {
                    val relPath = extractRelativePath(child.url.toString(), share, remoteSubPath)
                    result.add(
                        RemoteFile(
                            path = relPath,
                            name = name,
                            isDirectory = true,
                            size = child.length(),
                            lastModified = child.lastModified
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // CQ-001: 已取消则终结为 CE，不再 continue 访问后续目录条目。
                currentCoroutineContext().ensureActive()
                Log.w(TAG, SyncSafeLog.failure("SMB directory entry", e))
            }
        }
        result
    }

    /**
     * E8 递归枚举（不可恢复失败语义不变）+ R1 取消检查点。
     *
     * R1 注意：jcifs 底层阻塞调用本身不可中断——checkpoint 只能让取消在**下一个
     * 条目/目录边界**生效（跳过剩余遍历、不再发起后续 listFiles，减少无用功）；
     * 正在进行的网络调用仍会跑完。与 [SftpFileClient] 每目录入口检查点（CQ-001）对齐。
     */
    private suspend fun listFilesRecursive(
        dir: SmbFile,
        share: String,
        remoteBasePath: String,
        emit: suspend (RemoteFile) -> Unit
    ) {
        // R1: 递归入口检查点——已取消则立即以 CE 终结（CE 必须穿透，不得被吞）。
        currentCoroutineContext().ensureActive()
        // E8 (a): 列目录异常直接上抛，不得吞掉（原子树静默丢失会触发误删）。
        // listFiles() 返回 null 同样视为不可恢复的不完整。
        val children = dir.listFiles() ?: throw RemoteScanIncompleteException(remotePath = dir.path)

        for (child in children) {
            // R1: 条目边界检查点——取消在下一个条目生效，不再处理/枚举后续条目。
            currentCoroutineContext().ensureActive()
            // E8 (c): 单条目属性读取异常（length/lastModified/isDirectory 等）直接上抛，
            // 不再 Log.w 后跳过——静默跳过单文件同样会产生残缺快照。
            val name = child.name.trimEnd('/')
            if (name.equals(QUARANTINE_DIRECTORY, ignoreCase = true)) {
                try {
                    if (!child.isDirectory || !SmbQuarantineOps.isDirClean(child)) {
                        throw RemoteScanQuarantineBlockedException(remotePath = dir.path)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (e is RemoteScanQuarantineBlockedException) throw e
                    throw RemoteScanQuarantineBlockedException(remotePath = dir.path, cause = e)
                }
                continue
            }
            if (child.isDirectory) {
                listFilesRecursive(child, share, remoteBasePath, emit)
            } else if (syncMediaKind(name) != MediaKind.OTHER) {
                val relPath = extractRelativePath(child.url.toString(), share, remoteBasePath)
                emit(
                    RemoteFile(
                        path = relPath,
                        name = name,
                        isDirectory = false,
                        size = child.length(),
                        lastModified = child.lastModified
                    )
                )
            }
        }
    }

    private fun extractRelativePath(smbUrl: String, share: String, remoteBasePath: String): String {
        val marker = if (remoteBasePath.isNotEmpty()) {
            "$share/$remoteBasePath/"
        } else {
            "$share/"
        }
        val anchoredPrefix = smbUrl(currentAuthority, marker)
        // 锚定校验：URL 必须以 smb://authority/share/base/ 开头。share 为空（root 扫描）或任何
        // 结构意外（URL 不在扫描根之下）都判为快照不可信 → E8 失败路径，绝不产出垃圾路径。
        if (!smbUrl.startsWith(anchoredPrefix)) throw RemoteScanIncompleteException()
        val rel = smbUrl.substring(anchoredPrefix.length).trimEnd('/')
        if (rel.isEmpty()) throw RemoteScanIncompleteException()
        return rel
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

    private fun downloadUrl(remotePath: String): String = shareRootUrl() + remotePath

    private suspend fun verifyDownloadVersion(smbUrl: String, ctx: jcifs.CIFSContext?, expected: RemoteDownloadVersion) {
        requireDownloadVersion {
            ctx != null && smbFileFactory.create(smbUrl, ctx).use { it.matches(expected) }
        }
    }

    override suspend fun verifyDownloadVersion(remotePath: String, expected: RemoteDownloadVersion) =
        withContext(ioDispatcher) { verifyDownloadVersion(downloadUrl(remotePath), cifsContext, expected) }

    private suspend fun download(
        remotePath: String,
        sink: java.io.OutputStream,
        onProgress: ((transferred: Long, total: Long) -> Unit)?,
        expected: RemoteDownloadVersion?,
    ): Boolean = withContext(ioDispatcher) {
        val ctx = cifsContext ?: throw SyncException(SyncErrorCode.NOT_CONNECTED, SyncOperation.DOWNLOAD)
        try {
            val smbUrl = downloadUrl(remotePath)
            val smbFile = smbFileFactory.create(smbUrl, ctx)
            if (expected != null) requireDownloadVersion { smbFile.matches(expected) }
            if (expected == null && !smbFile.exists()) throw SyncException(
                SyncErrorCode.PATH_NOT_FOUND, SyncOperation.DOWNLOAD, path = remotePath
            )
            val totalSize = expected?.size ?: smbFile.length()
            val buffer = ByteArray(64 * 1024)
            var transferred = 0L
            // Hold a read-only share while checking fresh path attributes and reading the file.
            val input = if (expected == null) smbFile.inputStream else smbFile.openInputStream(SmbConstants.FILE_SHARE_READ)
            input.use {
                if (expected != null) verifyDownloadVersion(smbUrl, ctx, expected)
                var read: Int
                var zeroReadRetries = 0
                while (true) {
                    read = input.read(buffer)
                    if (read == -1) break
                    if (read == 0) {
                        zeroReadRetries++
                        if (zeroReadRetries > 5) {
                            throw SyncException(
                                SyncErrorCode.DOWNLOAD_FAILED, SyncOperation.DOWNLOAD,
                                path = remotePath, cause = java.io.IOException("SMB stream stalled (0 bytes repeated)")
                            )
                        }
                        // Brief yield to avoid busy spin
                        kotlinx.coroutines.yield()
                        continue
                    }
                    zeroReadRetries = 0
                    sink.write(buffer, 0, read)
                    transferred += read
                    onProgress?.invoke(transferred, totalSize)
                    currentCoroutineContext().ensureActive()
                }
                if (transferred < totalSize) {
                    throw SyncException(
                        SyncErrorCode.DOWNLOAD_FAILED, SyncOperation.DOWNLOAD,
                        path = remotePath, expectedBytes = totalSize, actualBytes = transferred,
                        cause = java.io.IOException("SMB download truncated")
                    )
                }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: SyncException) {
            throw e
        } catch (e: Exception) {
            // CQ-001: 已取消则终结为 CE，不进入错误重分类/包装。
            currentCoroutineContext().ensureActive()
            // Re-classify the underlying cause (e.g. SmbAuthException → AUTHENTICATION_FAILED)
            // so the user gets an accurate message; default to DOWNLOAD_FAILED for download scope.
            val code = classifySmbException(e).let {
                if (it == SyncErrorCode.UNKNOWN) SyncErrorCode.DOWNLOAD_FAILED else it
            }
            if (expected != null && code == SyncErrorCode.PATH_NOT_FOUND) throw RemoteDownloadReviewRequired(e)
            throw SyncException(code, SyncOperation.DOWNLOAD, path = remotePath, cause = e)
        }
    }

    private fun quarantineContext(): SmbQuarantineContext {
        val ctx = cifsContext ?: throw SyncException(SyncErrorCode.NOT_CONNECTED, SyncOperation.DELETE)
        return SmbQuarantineContext(smbFileFactory, shareRootUrl(), ctx)
    }

    /** 阶段 A（只读）：递归校验根隔离目录及其全部子目录不含任何文件（不 mkdir / rename / delete）。 */
    override suspend fun verifyDeleteQuarantineClean() = withContext(ioDispatcher) {
        SmbQuarantineOps.verifyClean(quarantineContext())
    }

    override suspend fun ensureDeleteQuarantineLanes(runId: String, laneIndices: List<Int>) =
        withContext(ioDispatcher) {
            SmbQuarantineOps.ensureLanes(quarantineContext(), runId, laneIndices) {
                classifySmbException(it)
            }
        }

    override suspend fun verifyDeleteQuarantineLaneEmpty(runId: String, laneIndex: Int) =
        withContext(ioDispatcher) {
            SmbQuarantineOps.verifyLaneEmpty(quarantineContext(), runId, laneIndex)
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
        smbQuarantineAndDeleteOnIo(path, expected, scanId, quarantineLaneDir, stillAuthorized)
    }

    private suspend fun smbQuarantineAndDeleteOnIo(
        path: String,
        expected: RemoteDownloadVersion,
        scanId: String,
        quarantineLaneDir: String?,
        stillAuthorized: suspend () -> Boolean,
    ): Unit = withContext(ioDispatcher) {
        val attempt = currentCoroutineContext()[RemoteDeleteAttempt]
        val smb = quarantineContext()
        val laneDir = quarantineLaneDir?.also(::requireValidQuarantineLaneDir)
        val targetDir = laneDir ?: QUARANTINE_DIRECTORY
        val request = SmbQuarantineRequest(
            smb = smb,
            path = path,
            isolatedPath = quarantinePath(path, scanId, targetDir),
            quarantineDirUrl = "${smb.root}$targetDir/",
            isLaneScoped = laneDir != null,
            expected = expected,
            attempt = attempt,
        )
        SmbQuarantineOps.quarantineAndDelete(request, stillAuthorized)
    }

    override suspend fun probePresence(remotePath: String): RemotePresence = withContext(ioDispatcher) {
        val ctx = cifsContext ?: return@withContext RemotePresence.Unknown(SyncErrorCode.NOT_CONNECTED)
        if (!remotePath.isCanonicalSyncPath() || shareName.isEmpty() ||
            remotePath.any { it in "%?#" } || subPath.any { it in "%?#" }
        ) return@withContext RemotePresence.Unknown(SyncErrorCode.SCAN_INCOMPLETE)
        val root = shareRootUrl()
        try {
            try {
                // jcifs exists() also returns false after a DNS failure. A read-only
                // open preserves the server's status without downloading any bytes.
                smbFileFactory.create(root + remotePath, ctx).inputStream.use {}
                return@withContext RemotePresence.Present
            } catch (e: SmbException) {
                when (e.ntStatus) {
                    jcifs.smb.NtStatus.NT_STATUS_OBJECT_NAME_NOT_FOUND,
                    jcifs.smb.NtStatus.NT_STATUS_OBJECT_PATH_NOT_FOUND,
                    jcifs.smb.NtStatus.NT_STATUS_NO_SUCH_FILE -> Unit
                    else -> throw e
                }
            }
            val directory = smbFileFactory.create(root, ctx)
            if (!directory.exists() || !directory.isDirectory) {
                return@withContext RemotePresence.Unknown(SyncErrorCode.PATH_NOT_FOUND)
            }
            try {
                val quarantine = directory.listFiles(QUARANTINE_DIRECTORY)
                if (quarantine == null || quarantine.any { entry ->
                        entry.use { !it.isDirectory || !SmbQuarantineOps.isDirClean(it) }
                    }
                ) {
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
            RemotePresence.Unknown(classifySmbException(e))
        }
    }

    override suspend fun deleteFile(remotePath: String): Boolean = withContext(ioDispatcher) {
        val ctx = cifsContext ?: throw SyncException(SyncErrorCode.NOT_CONNECTED, SyncOperation.DELETE)
        try {
            val smbFile = smbFileFactory.create(downloadUrl(remotePath), ctx)
            if (!smbFile.exists()) return@withContext false
            smbFile.delete()
            true
        } catch (e: CancellationException) {
            throw e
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

private fun SmbFile.matches(expected: RemoteDownloadVersion): Boolean =
    isFile && length() == expected.size && lastModified == expected.modifiedTime

private data class SmbQuarantineContext(
    val factory: SmbFileFactory,
    val root: String,
    val ctx: jcifs.CIFSContext,
)

private data class SmbQuarantineRequest(
    val smb: SmbQuarantineContext,
    val path: String,
    val isolatedPath: String,
    val quarantineDirUrl: String,
    val isLaneScoped: Boolean,
    val expected: RemoteDownloadVersion,
    val attempt: RemoteDeleteAttempt?,
)

private object SmbQuarantineOps {
    suspend fun verifyClean(smb: SmbQuarantineContext) {
        requireEmptyDeleteQuarantine {
            smb.factory.create("${smb.root}$QUARANTINE_DIRECTORY/", smb.ctx).use { dir ->
                if (dir.exists()) return@use dir.isDirectory && isDirClean(dir)
                // `exists()` swallows UnknownHostException and reports false on transport failures,
                // so a false result is not proof of absence. Confirm via the share root listing:
                // jcifs returns an empty array for zero matches (never null), throws on a failed
                // query, and closes the matched entries itself. Any exception escalates to blocked.
                smb.factory.create(smb.root, smb.ctx).use { root ->
                    root.listFiles(QUARANTINE_DIRECTORY).isEmpty()
                }
            }
        }
    }

    suspend fun ensureLanes(
        smb: SmbQuarantineContext,
        runId: String,
        laneIndices: List<Int>,
        classify: (Throwable) -> SyncErrorCode,
    ) {
        try {
            ensureDirExists(smb, "${smb.root}$QUARANTINE_DIRECTORY/")
            ensureDirExists(smb, "${smb.root}${quarantineRunRelativeDir(runId)}/")
            for (laneIndex in laneIndices) {
                currentCoroutineContext().ensureActive()
                ensureDirExists(smb, "${smb.root}${quarantineLaneRelativeDir(runId, laneIndex)}/")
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

    suspend fun verifyLaneEmpty(smb: SmbQuarantineContext, runId: String, laneIndex: Int) {
        val dirUrl = "${smb.root}${quarantineLaneRelativeDir(runId, laneIndex)}/"
        requireEmptyDeleteQuarantine { isLaneEmpty(smb, dirUrl) }
    }

    suspend fun quarantineAndDelete(request: SmbQuarantineRequest, stillAuthorized: suspend () -> Boolean) {
        try {
            renameOriginalToQuarantine(request, stillAuthorized)
            deleteIsolatedFromQuarantine(request, stillAuthorized)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            currentCoroutineContext().ensureActive()
            throw (e as? SyncException)
                ?: SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE, cause = e)
        }
    }

    suspend fun isDirClean(dir: SmbFile, depth: Int = 0): Boolean {
        currentCoroutineContext().ensureActive()
        val entries = if (depth > MAX_QUARANTINE_SCAN_DEPTH) null else completeEntries(dir)
        return entries != null && entries.all { child ->
            currentCoroutineContext().ensureActive()
            child.use { entry -> entry.isDirectory && isDirClean(entry, depth + 1) }
        }
    }

    /**
     * jcifs swallows mid-pagination `CIFSException`s and silently ends the enumeration
     * (`DirFileEntryEnumIteratorBase.next()`), so a single listing cannot prove completeness.
     * Enumerate twice through two independent queries and require the same name set;
     * any mismatch or failure fails closed.
     */
    private suspend fun completeEntries(dir: SmbFile): List<SmbFile>? {
        val entries = dir.listFiles() ?: return null
        currentCoroutineContext().ensureActive()
        val names = dir.list() ?: return null
        return entries.takeIf { listed -> listed.map { it.name }.toSet() == names.toSet() }?.toList()
    }

    private fun ensureDirExists(smb: SmbQuarantineContext, dirUrl: String) {
        smb.factory.create(dirUrl, smb.ctx).use { dir ->
            if (!dir.exists()) dir.mkdir()
            if (dir.isDirectory) return@use
            // A confirmed existing non-directory is a quarantine anomaly; a probe/mkdir failure is
            // a transport problem and must not be reported as leftovers needing manual review.
            val code = if (dir.exists()) SyncErrorCode.SCAN_QUARANTINE_BLOCKED else SyncErrorCode.REMOTE_DELETE_FAILED
            throw SyncException(code, SyncOperation.DELETE)
        }
    }

    private fun isLaneEmpty(smb: SmbQuarantineContext, dirUrl: String): Boolean =
        smb.factory.create(dirUrl, smb.ctx).use { dir ->
            dir.exists() && dir.isDirectory && dir.listFiles()?.isEmpty() == true
        }

    private suspend fun isStandaloneEmpty(smb: SmbQuarantineContext, dirUrl: String): Boolean =
        smb.factory.create(dirUrl, smb.ctx).use { dir ->
            if (!dir.exists()) dir.mkdir()
            dir.isDirectory && isDirClean(dir)
        }

    private suspend fun renameOriginalToQuarantine(
        request: SmbQuarantineRequest,
        stillAuthorized: suspend () -> Boolean,
    ) {
        request.smb.factory.create(request.smb.root + request.path, request.smb.ctx).use { original ->
            val preStart = System.nanoTime()
            val preMatches = original.matches(request.expected)
            request.attempt?.let { it.preStatNanos += System.nanoTime() - preStart }
            if (!preMatches || !stillAuthorized() || !isConfirmedRemoteDeleteCurrent(request.path)) {
                throw SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)
            }
            // 逐文件空目录校验（fail-closed）：lane 模式下仅校验本 lane 独立子目录，不触碰共享根。
            request.smb.factory.create(request.smb.root + request.isolatedPath, request.smb.ctx).use { destination ->
                requireEmptyDeleteQuarantine {
                    if (request.isLaneScoped) {
                        isLaneEmpty(request.smb, request.quarantineDirUrl)
                    } else {
                        isStandaloneEmpty(request.smb, request.quarantineDirUrl)
                    }
                }
                currentCoroutineContext().ensureActive()
                request.attempt?.renameMayHaveRun = true
                val renameStart = System.nanoTime()
                original.renameTo(destination, false)
                request.attempt?.let { it.renameNanos += System.nanoTime() - renameStart }
            }
        }
    }

    private suspend fun deleteIsolatedFromQuarantine(
        request: SmbQuarantineRequest,
        stillAuthorized: suspend () -> Boolean,
    ) {
        request.smb.factory.create(request.smb.root + request.isolatedPath, request.smb.ctx).use { isolated ->
            val postStart = System.nanoTime()
            val postMatches = isolated.matches(request.expected)
            request.attempt?.let { it.postStatNanos += System.nanoTime() - postStart }
            if (!postMatches || !stillAuthorized() || !isConfirmedRemoteDeleteCurrent(request.path)) {
                throw SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)
            }
            currentCoroutineContext().ensureActive()
            val rmStart = System.nanoTime()
            isolated.delete()
            request.attempt?.let { it.rmNanos += System.nanoTime() - rmStart }
        }
    }
}
