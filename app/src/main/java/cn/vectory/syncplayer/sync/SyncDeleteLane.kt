package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncFailureItem
import cn.vectory.syncplayer.debug.DebugLogger
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val CONNECT_RETRY_ATTEMPTS = 3
private const val CONNECT_RETRY_BASE_DELAY_MS = 1_000L
private const val LANE_CLOSE_LABEL = "DELETE_BOTH lane close"

private val DELETE_CONNECT_RETRYABLE_CODES: Set<SyncErrorCode> = setOf(
    SyncErrorCode.TIMEOUT,
    SyncErrorCode.CONNECTION_REFUSED,
    SyncErrorCode.UNKNOWN_HOST,
    SyncErrorCode.NETWORK_UNAVAILABLE,
    SyncErrorCode.UNKNOWN,
)

private val STAGE_UNRECOVERABLE_ACTION_CODES: Set<SyncErrorCode> = setOf(
    SyncErrorCode.SCAN_QUARANTINE_BLOCKED,
    SyncErrorCode.AUTHENTICATION_FAILED,
    SyncErrorCode.HOST_KEY_MISMATCH,
)

private val STAGE_UNRECOVERABLE_CONNECT_CODES: Set<SyncErrorCode> = setOf(
    SyncErrorCode.AUTHENTICATION_FAILED,
    SyncErrorCode.HOST_KEY_MISMATCH,
    SyncErrorCode.PATH_NOT_FOUND,
    SyncErrorCode.ACCESS_DENIED,
    SyncErrorCode.SCAN_QUARANTINE_BLOCKED,
)

internal class DeleteLane(
    val laneIndex: Int,
    private val session: DeleteRunSession,
) {
    private var ownedClient: RemoteFileClient? = null
    private var prepared: Boolean = false

    val isReady: Boolean get() = prepared

    /**
     * 阶段 A（只读共同准备）：完成连接建立（lane 0 复用执行器既有连接，兄弟 lane 走重试建连）与
     * 根隔离区递归只读校验（不 mkdir / rename / delete）。全部通过后才由 lane 0 创建本轮子目录。
     */
    suspend fun prepare(prepareScope: CoroutineScope) {
        if (laneIndex != 0 && session.state.halted.get()) return
        var bodyFailure: Throwable? = null
        try {
            runCatching {
                val client = if (laneIndex == 0) session.lane0Client else openSiblingClient()
                if (client == null || session.state.halted.get()) return@runCatching
                verifyQuarantineClean(client)
                if (!session.state.halted.get()) prepared = true
            }.getOrElse { failure ->
                if (shouldRethrowPrepareFailure(laneIndex, failure, prepareScope, session.state)) {
                    bodyFailure = failure
                    throw failure
                }
            }
        } finally {
            if (!prepared) closeOwnedClient(bodyFailure)
        }
    }

    /** 阶段 A 通过、子目录创建完成后，每条就绪 lane 在进入消费前复核自己的隔离子目录为空。 */
    suspend fun verifyOwnQuarantineLaneEmpty(verifyScope: CoroutineScope) {
        if (session.state.halted.get()) return
        val client = if (laneIndex == 0) session.lane0Client else (ownedClient ?: return)
        val remote = client as? QuarantinedRemoteDelete ?: return
        val start = System.nanoTime()
        try {
            remote.verifyDeleteQuarantineLaneEmpty(session.runId, laneIndex)
        } catch (e: CancellationException) {
            verifyScope.cancel(e)
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            currentCoroutineContext().ensureActive()
            val mapped = (e as? SyncException)
                ?: SyncException(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, SyncOperation.DELETE, cause = e)
            session.state.halt(mapped.code)
            throw mapped
        } finally {
            session.metrics.sessionInitNanos.addAndGet(System.nanoTime() - start)
        }
    }

    /** 阶段 B（派发与消费）：仅对准备通过的 lane 启动动作消费，兄弟 lane 消费完毕立即释放自有连接。 */
    suspend fun consumePrepared(workerScope: CoroutineScope, channel: Channel<SyncAction>) {
        if (laneIndex == 0) {
            try {
                consumeLoop(session.lane0Client, workerScope, channel)
            } catch (e: CancellationException) {
                workerScope.cancel(e)
                throw e
            }
            return
        }
        val client = ownedClient ?: return
        var bodyFailure: Throwable? = null
        try {
            runCatching {
                consumeLoop(client, workerScope, channel)
            }.getOrElse { failure ->
                bodyFailure = failure
                if (failure is CancellationException) workerScope.cancel(failure)
                throw failure
            }
        } finally {
            closeOwnedClient(bodyFailure)
        }
    }

    suspend fun closeOwnedClient(bodyFailure: Throwable?) {
        val closing = ownedClient ?: return
        ownedClient = null
        val close: suspend () -> Unit = {
            if (!session.abortedRetryDisconnects.remove(closing)) {
                releaseDeleteClient { closing.disconnect() }
            }
        }
        if (bodyFailure != null) {
            CleanupBoundary.finish(bodyFailure, LANE_CLOSE_LABEL, close)
            return
        }
        // 工作体已正常结束：兄弟 lane 收尾断开抛 CE/Error 不取消 workerScope，
        // 避免打断仍在 rename→rm 的其它 lane；异常记录并交给外层收尾合流规则。
        val closeFailure = runCatching {
            CleanupBoundary.finish(null, LANE_CLOSE_LABEL, close)
        }.exceptionOrNull()
        if (closeFailure != null) {
            session.recordSiblingCloseFailure(closeFailure)
        }
    }

    /** 仅负责兄弟 lane 建连（含重试与耗时统计）；隔离区前置校验由阶段 A [prepare] 统一调度。 */
    private suspend fun openSiblingClient(): RemoteFileClient? {
        currentCoroutineContext().ensureActive()
        if (session.state.halted.get()) return null
        val client = session.ports.remoteFileClientFactory.create(session.target.source.protocol)
        ownedClient = client
        val connectStart = System.nanoTime()
        val connected = try {
            connectWithRetry(client)
        } finally {
            session.metrics.connectNanos.addAndGet(System.nanoTime() - connectStart)
        }
        return client.takeIf { connected && !session.state.halted.get() }
    }

    private suspend fun verifyQuarantineClean(client: RemoteFileClient) {
        val remote = client as? QuarantinedRemoteDelete ?: return
        val start = System.nanoTime()
        try {
            remote.verifyDeleteQuarantineClean()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            currentCoroutineContext().ensureActive()
            throw (e as? SyncException)
                ?: SyncException(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, SyncOperation.DELETE, cause = e)
        } finally {
            session.metrics.sessionInitNanos.addAndGet(System.nanoTime() - start)
        }
    }

    private suspend fun connectWithRetry(client: RemoteFileClient): Boolean {
        var attempt = 0
        var connected = false
        var retryAborted = false
        while (!connected && !retryAborted) {
            attempt++
            currentCoroutineContext().ensureActive()
            if (session.state.halted.get() || session.state.remainingActions.get() <= 0) break
            try {
                client.connect(session.target.source, session.target.relation.remotePath)
                connected = true
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                if (!isRetryableDeleteConnect(e) || attempt >= CONNECT_RETRY_ATTEMPTS) throw e
                session.abortedRetryDisconnects.add(client)
                val closeErr = runCatching {
                    CleanupBoundary.finish(null, "DELETE_BOTH connect retry disconnect") {
                        releaseDeleteClient { client.disconnect() }
                    }
                }.exceptionOrNull()
                if (closeErr != null) {
                    session.recordSiblingCloseFailure(closeErr)
                    retryAborted = true
                } else {
                    session.abortedRetryDisconnects.remove(client)
                    delay(CONNECT_RETRY_BASE_DELAY_MS * attempt)
                }
            }
        }
        return connected
    }

    private suspend fun consumeLoop(
        client: RemoteFileClient,
        workerScope: CoroutineScope,
        channel: Channel<SyncAction>,
    ) {
        while (!session.state.halted.get()) {
            currentCoroutineContext().ensureActive()
            val action = channel.tryReceive().getOrNull() ?: break
            session.state.remainingActions.decrementAndGet()
            if (!session.state.halted.get()) {
                try {
                    processAction(client, action)
                } catch (e: CancellationException) {
                    workerScope.cancel(e)
                    throw e
                }
            }
        }
    }

    private suspend fun processAction(client: RemoteFileClient, action: SyncAction) {
        val fileName = action.relativePath.substringAfterLast("/")
        session.ports.progressPublisher.beginDelete(
            action.relativePath,
            fileName,
            session.state.completed.get(),
            session.state.overallTotalFiles,
            session.state.totalActions,
        )
        try {
            val authorization = session.ports.deleteAuthorizations.consume(action)
            val remotePath = runRemotePhase(client, action, authorization, fileName) ?: return
            runLocalPhase(action, checkNotNull(authorization), remotePath, fileName)
        } finally {
            session.ports.progressPublisher.endDelete(
                action.relativePath,
                session.state.completed.get(),
                session.state.failed.get(),
                session.state.uncertain.get(),
                session.state.overallTotalFiles,
            )
        }
    }

    private suspend fun runRemotePhase(
        client: RemoteFileClient,
        action: SyncAction,
        authorization: DeleteAuthorization?,
        fileName: String,
    ): String? {
        var remoteAttempt: RemoteDeleteAttempt? = null
        return try {
            val (remote, remotePath) = requireAuthorizedRemoteTarget(session, client, action, authorization)
            val attempt = RemoteDeleteAttempt()
            val laneQuarantineDir = quarantineLaneRelativeDir(session.runId, laneIndex)
            try {
                withContext(attempt) {
                    // Publish the attempt only once we are actually about to call the transport,
                    // so a cancellation while still parked never counts as a rename that may
                    // have run (the transport itself declares `renameMayHaveRun = false` first).
                    currentCoroutineContext().ensureActive()
                    remoteAttempt = attempt
                    remote.quarantineAndDelete(
                        remotePath,
                        RemoteDownloadVersion(action.fileSize, action.remoteModifiedTime),
                        checkNotNull(authorization).scanId,
                        quarantineLaneDir = laneQuarantineDir,
                        stillAuthorized = { session.verifyLocalAuthorization(action, authorization) },
                    )
                }
            } finally {
                session.metrics.recordAttempt(attempt)
            }
            remotePath
        } catch (e: CancellationException) {
            recordRemoteCancellation(session, action, fileName, remoteAttempt)
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            recordRemoteFailure(session, action, fileName, remoteAttempt, e)
            null
        } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
            if (remoteAttempt?.renameMayHaveRun == true) {
                recordUncertainFatalError(session, action, fileName, e)
            }
            throw e
        }
    }

    private suspend fun runLocalPhase(
        action: SyncAction,
        authorization: DeleteAuthorization,
        remotePath: String,
        fileName: String,
    ) {
        val localStart = System.nanoTime()
        val error = try {
            val stillValid = session.verifyLocalAuthorization(action, authorization) &&
                isConfirmedRemoteDeleteCurrent(remotePath)
            if (stillValid) {
                removeSyncLocalCopy(
                    session.ports.storagePort,
                    session.ports.videoRepository,
                    authorization.local.id,
                    RemovalIntent.BothEnds,
                )
            } else {
                SyncErrorCode.REMOTE_DELETE_FAILED
            }
        } finally {
            session.metrics.localNanos.addAndGet(System.nanoTime() - localStart)
        }
        if (error != null) {
            session.state.failed.incrementAndGet()
            session.ports.progressPublisher.recordFailure(SyncFailureItem(fileName, error, action.type))
            DebugLogger.w(DELETE_LOG_TAG, "DELETE_BOTH local failed: code=$error")
            session.auditBuffer.enqueue(action, "FAILED", SyncException(error, SyncOperation.DELETE))
            return
        }
        session.state.completed.incrementAndGet()
        session.ports.progressPublisher.markDeleted(action.relativePath)
        session.auditBuffer.enqueue(action, "SUCCESS")
    }
}

private suspend fun requireAuthorizedRemoteTarget(
    session: DeleteRunSession,
    client: RemoteFileClient,
    action: SyncAction,
    authorization: DeleteAuthorization?,
): Pair<QuarantinedRemoteDelete, String> {
    val remote = client as? QuarantinedRemoteDelete
    val authorized = authorization != null && remote != null &&
        session.verifyLocalAuthorization(action, authorization)
    val remotePath = if (authorized) {
        session.ports.storagePaths.toPathUnderBase(session.target.relation.localBasePath, action.relativePath)
    } else {
        null
    }
    if (remote == null || remotePath == null || remotePath != authorization?.remotePath) {
        throw SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)
    }
    return remote to remotePath
}

private fun recordRemoteCancellation(
    session: DeleteRunSession,
    action: SyncAction,
    fileName: String,
    remoteAttempt: RemoteDeleteAttempt?,
) {
    if (remoteAttempt?.renameMayHaveRun != true) return
    session.state.uncertain.incrementAndGet()
    session.state.recordReviewCode(SyncErrorCode.REMOTE_DELETE_FAILED)
    session.ports.progressPublisher.recordFailure(
        SyncFailureItem(fileName, SyncErrorCode.REMOTE_DELETE_FAILED, action.type),
    )
}

private suspend fun recordRemoteFailure(
    session: DeleteRunSession,
    action: SyncAction,
    fileName: String,
    remoteAttempt: RemoteDeleteAttempt?,
    error: Exception,
) {
    val uncertain = remoteAttempt?.renameMayHaveRun == true
    val rawCode = (error as? SyncException)?.code ?: SyncErrorCode.REMOTE_DELETE_FAILED
    val effectiveCode = if (uncertain) SyncErrorCode.REMOTE_DELETE_FAILED else rawCode
    if (uncertain) {
        session.state.uncertain.incrementAndGet()
        session.state.halt(SyncErrorCode.REMOTE_DELETE_FAILED)
    } else {
        session.state.failed.incrementAndGet()
        if (rawCode in STAGE_UNRECOVERABLE_ACTION_CODES) {
            session.state.halt(rawCode)
        }
    }
    session.ports.progressPublisher.recordFailure(SyncFailureItem(fileName, effectiveCode, action.type))
    // 复审红线：不拼 remote path、不传原始 Throwable——操作+错误码+异常类别。
    DebugLogger.w(DELETE_LOG_TAG, SyncSafeLog.failure("DELETE_BOTH remote", error))
    session.auditBuffer.enqueue(action, "FAILED", error)
}

private fun recordUncertainFatalError(
    session: DeleteRunSession,
    action: SyncAction,
    fileName: String,
    error: Throwable,
) {
    session.state.uncertain.incrementAndGet()
    session.state.halt(SyncErrorCode.REMOTE_DELETE_FAILED)
    val failure = SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)
    runCatching {
        session.ports.progressPublisher.recordFailure(SyncFailureItem(fileName, failure.code, action.type))
    }.onFailure { secondary ->
        if (secondary !== error) runCatching { error.addSuppressed(secondary) }
    }
    runCatching { session.auditBuffer.enqueueDeferred(action, "FAILED", failure) }.onFailure { secondary ->
        if (secondary !== error) runCatching { error.addSuppressed(secondary) }
    }
}

private fun shouldRethrowPrepareFailure(
    laneIndex: Int,
    failure: Throwable,
    prepareScope: CoroutineScope,
    state: DeleteRunState,
): Boolean {
    if (failure is CancellationException) {
        prepareScope.cancel(failure)
        return true
    }
    val unrecoverable = failure is SyncException && failure.code in STAGE_UNRECOVERABLE_CONNECT_CODES
    if (unrecoverable) state.halt(failure.code)
    if (laneIndex == 0 || unrecoverable || failure !is Exception) return true
    DebugLogger.w(DELETE_LOG_TAG, SyncSafeLog.failure("DELETE_BOTH lane prepare", failure))
    return false
}

private fun isRetryableDeleteConnect(e: Throwable): Boolean {
    val code = (e as? SyncException)?.code ?: return true
    return code in DELETE_CONNECT_RETRYABLE_CODES
}

private suspend fun releaseDeleteClient(release: suspend () -> Unit) {
    withContext(NonCancellable) { runCatching { release() } }.getOrThrow()
}
