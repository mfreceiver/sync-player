package cn.vectory.syncplayer.browser

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.util.Log
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.model.FolderStats
import cn.vectory.syncplayer.data.model.SyncRelationWithSource
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.domain.sync.SyncConfigurationGate
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.domain.coroutines.IoDispatcher
import cn.vectory.syncplayer.provider.MediaUris
import cn.vectory.syncplayer.sync.DeleteOutcome
import cn.vectory.syncplayer.sync.RemovalIntent
import cn.vectory.syncplayer.storage.StorageState
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.domain.sync.safeErrorDetail
import cn.vectory.syncplayer.sync.SyncEngine
import cn.vectory.syncplayer.sync.SyncStoragePort
import cn.vectory.syncplayer.sync.syncErrorMessage
import cn.vectory.syncplayer.ui.util.getMimeType
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** Outcome of deleting one media id (file + DB). */
sealed class DeleteMediaResult {
    data class Success(val id: Long) : DeleteMediaResult()
    data class SkippedNotFound(val id: Long) : DeleteMediaResult()
    data class Failed(val id: Long, val error: SyncException) : DeleteMediaResult()
}

/**
 * Outcome of a base-path-guarded trash-toggle.
 *
 * - [Success]: toggle applied; caller may record undo state and surface success.
 * - [NotAllowed]: item is missing or not under any provided base path; caller surfaces the
 *   "only base dir" message.
 * - [Failed]: a real error occurred (DB / IO); caller surfaces the resolved message.
 *
 * CancellationException is NEVER represented here — it always propagates verbatim so structured
 * concurrency is preserved (caller scope cancellation actually cancels in-flight toggles).
 */
internal sealed class ToggleTrashResult {
    data object Success : ToggleTrashResult()
    data object NotAllowed : ToggleTrashResult()
    data class Failed(val error: SyncException) : ToggleTrashResult()
}

data class FolderDeleteSummary(
    val success: Int = 0,
    val skipped: Int = 0,
    val failed: Int = 0,
    val failures: List<Pair<Long, SyncException>> = emptyList(),
)

internal data class BatchFileResult(val succeeded: Set<Long>, val failed: Set<Long>)

@Singleton
class FileOperationsUseCase @Inject constructor(
    private val videoRepository: VideoRepository,
    private val playbackRepository: PlaybackRepository,
    private val syncRelationRepository: SyncRelationRepository,
    private val gate: SyncConfigurationGate,
    private val syncEngine: SyncEngine,
    // 外部 SD v2：经存储端口做卷感知文件/缩略图操作（由 DI 绑定，必填；测试显式传入）。
    private val storagePort: SyncStoragePort,
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    internal suspend fun setBatchTrashed(
        ids: Collection<Long>, basePaths: List<SyncRelationWithSource>, trashed: Boolean
    ): BatchFileResult = batchFiles(ids) { id ->
        val video = videoRepository.getById(id)
        if (video == null || !isFileInBaseDir(video.relativePath, basePaths)) false
        else {
            playbackRepository.setTrashedCreatingRecord(id, trashed)
            true
        }
    }

    internal suspend fun setBatchStar(ids: Collection<Long>, star: Int): BatchFileResult {
        require(star in 0..5)
        return batchFiles(ids) { id -> videoRepository.rateReadyItem(id, star) }
    }

    private suspend fun batchFiles(ids: Collection<Long>, action: suspend (Long) -> Boolean): BatchFileResult {
        val succeeded = mutableSetOf<Long>()
        val failed = mutableSetOf<Long>()
        for (id in ids.toSet()) {
            try {
                if (action(id)) succeeded.add(id) else failed.add(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Batch file operation failed: ${safeErrorDetail(e)}")
                failed.add(id)
            }
        }
        return BatchFileResult(succeeded, failed)
    }
    companion object {
        private const val TAG = "FileOperations"
    }

    fun isFileInBaseDir(relativePath: String, basePaths: List<SyncRelationWithSource>): Boolean {
        val protection = RemovalRoots.from(basePaths.map { it.relation.localBasePath })
            ?.protection(relativePath) ?: return false
        return protection.isBase || protection.inBase
    }

    fun updateStar(
        videoItemId: Long, star: Int,
        scope: CoroutineScope,
        errorFlow: MutableStateFlow<String?>,
        onSuccess: () -> Unit = {}
    ) = updateStar(videoItemId, star, scope, { errorFlow.value = it }, onSuccess)

    fun updateStar(
        videoItemId: Long, star: Int,
        scope: CoroutineScope,
        onError: (String) -> Unit,
        onSuccess: () -> Unit = {}
    ) {
        scope.launch {
            try {
                videoRepository.updateStar(videoItemId, star)
                onSuccess()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to update star: ${safeErrorDetail(e)}")
                onError(syncErrorMessage(e, context))
            }
        }
    }

    fun toggleTrashed(
        videoItemId: Long,
        basePaths: List<SyncRelationWithSource>,
        scope: CoroutineScope,
        errorFlow: MutableStateFlow<String?>,
        onSuccess: () -> Unit = {}
    ) = toggleTrashed(videoItemId, basePaths, scope, { errorFlow.value = it }, onSuccess)

    fun toggleTrashed(
        videoItemId: Long,
        basePaths: List<SyncRelationWithSource>,
        scope: CoroutineScope,
        onError: (String) -> Unit,
        onSuccess: () -> Unit = {}
    ) {
        scope.launch {
            when (val result = toggleTrashedChecked(videoItemId, basePaths)) {
                is ToggleTrashResult.Success -> onSuccess()
                is ToggleTrashResult.NotAllowed ->
                    onError(context.getString(R.string.error_only_base_dir_trash))
                is ToggleTrashResult.Failed ->
                    onError(syncErrorMessage(result.error, context))
            }
        }
    }

    /**
     * Suspend, base-path-guarded trash toggle.
     *
     * Returns a typed [ToggleTrashResult]. [CancellationException] is rethrown (never swallowed
     * into Failed) so the caller's structured-concurrency cancellation actually cancels the
     * in-flight toggle. [Mutex] serialization across concurrent toggles of the same id is the
     * caller's responsibility (see [UndoDeleteUseCase]).
     */
    /**
     * Suspend, base-path-guarded trash toggle.
     *
     * Returns a typed [ToggleTrashResult]. [CancellationException] is rethrown (never swallowed
     * into Failed) so the caller's structured-concurrency cancellation actually cancels the
     * in-flight toggle. [Mutex] serialization across concurrent toggles of the same id is the
     * caller's responsibility (see [UndoDeleteUseCase]).
     */
    internal suspend fun toggleTrashedChecked(
        videoItemId: Long,
        basePaths: List<SyncRelationWithSource>
    ): ToggleTrashResult {
        return try {
            val video = videoRepository.getById(videoItemId)
            if (video == null || !isFileInBaseDir(video.relativePath, basePaths)) {
                return ToggleTrashResult.NotAllowed
            }
            playbackRepository.toggleTrashed(videoItemId)
            ToggleTrashResult.Success
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to toggle trashed: ${safeErrorDetail(e)}")
            ToggleTrashResult.Failed(
                SyncException(SyncErrorCode.UNKNOWN, SyncOperation.DELETE, cause = e)
            )
        }
    }

    fun deleteFile(
        videoItemId: Long,
        scope: CoroutineScope,
        errorFlow: MutableStateFlow<String?>,
        onSuccess: () -> Unit = {}
    ) = deleteFile(videoItemId, scope, { errorFlow.value = it }, onSuccess)

    fun deleteFile(
        videoItemId: Long,
        scope: CoroutineScope,
        onError: (String) -> Unit,
        onSuccess: () -> Unit = {}
    ) {
        scope.launch {
            try {
                val result = deleteMediaById(videoItemId)
                when (result) {
                    is DeleteMediaResult.Success, is DeleteMediaResult.SkippedNotFound -> onSuccess()
                    is DeleteMediaResult.Failed -> {
                        onError(removalErrorMessage(result.error, context))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to delete file: ${safeErrorDetail(e)}")
                onError(removalErrorMessage(e, context))
            }
        }
    }

    /** Builds a read-only send intent only if every selected READY item can be opened. */
    suspend fun buildShareIntent(videoItemId: Long): Intent? = buildShareIntent(listOf(videoItemId))

    suspend fun buildShareIntent(videoItemIds: List<Long>): Intent? = try {
        withContext(ioDispatcher) {
            val ids = videoItemIds.distinct()
            if (ids.isEmpty()) return@withContext null
            val items = ids.map { id ->
                val item = videoRepository.getById(id) ?: return@withContext null
                if (item.storageState != StorageState.READY.name) return@withContext null
                val uri = MediaUris.mediaUri(item.id, item.fileName)
                if (context.contentResolver.openFileDescriptor(uri, "r")?.use { true } != true) {
                    return@withContext null
                }
                item to uri
            }
            val mime = shareMimeType(items.map { getMimeType(it.first.fileName) })
            val uris = ArrayList(items.map { it.second })
            Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
                type = mime
                if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris.single())
                else putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                clipData = ClipData.newRawUri(null, uris.first()).apply {
                    uris.drop(1).forEach { addItem(ClipData.Item(it)) }
                }
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "buildShareIntent failed: ${safeErrorDetail(e)}")
        null
    }

    fun markFolderRead(
        folderPath: String, read: Boolean,
        scope: CoroutineScope,
        errorFlow: MutableStateFlow<String?>,
        onSuccess: () -> Unit = {}
    ) = markFolderRead(folderPath, read, scope, { errorFlow.value = it }, onSuccess)

    fun markFolderRead(
        folderPath: String, read: Boolean,
        scope: CoroutineScope,
        onError: (String) -> Unit,
        onSuccess: () -> Unit = {}
    ) {
        scope.launch {
            try {
                playbackRepository.markFolderCompleted(folderPath, read)
                onSuccess()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to mark folder read: ${safeErrorDetail(e)}")
                onError(syncErrorMessage(e, context))
            }
        }
    }

    fun deleteFolder(
        path: String,
        basePaths: List<SyncRelationWithSource>,
        scope: CoroutineScope,
        errorFlow: MutableStateFlow<String?>,
        onSuccess: () -> Unit = {}
    ) = deleteFolder(path, basePaths, scope, { errorFlow.value = it }, onSuccess)

    @Suppress("UNUSED_PARAMETER")
    fun deleteFolder(
        path: String,
        basePaths: List<SyncRelationWithSource>,
        scope: CoroutineScope,
        onError: (String) -> Unit,
        onSuccess: () -> Unit = {}
    ) = launchFolderRemoval(scope, onError, onSuccess) { prepareFolderRemoval(path) }

    fun deleteFolder(
        snapshot: FolderRemovalSnapshot,
        scope: CoroutineScope,
        onError: (String) -> Unit,
        onSuccess: () -> Unit = {}
    ) = launchFolderRemoval(scope, onError, onSuccess) { snapshot }

    private fun launchFolderRemoval(
        scope: CoroutineScope,
        onError: (String) -> Unit,
        onSuccess: () -> Unit,
        prepare: suspend () -> FolderRemovalSnapshot,
    ) {
        scope.launch {
            try {
                val summary = commitFolderRemoval(prepare())
                if (summary.failed > 0) {
                    onError(context.getString(
                        R.string.error_folder_delete_partial,
                        summary.success, summary.skipped, summary.failed
                    ))
                } else {
                    onSuccess()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to delete folder: ${safeErrorDetail(e)}")
                onError(removalErrorMessage(e, context))
            }
        }
    }

    suspend fun prepareFolderRemoval(path: String): FolderRemovalSnapshot = withStorageLock {
        val (revision, roots) = gate.mutex.withLock {
            gate.revision to readRemovalRoots()
        }
        val folder = standaloneFolderKey(path, roots)
        val items = videoRepository.getByPathPrefix(path.trimEnd('/'))
        // An empty result is a verified no-op, not an ownership change: keep it distinct so the
        // menu can say there is nothing to delete instead of claiming the scope vanished.
        if (items.any {
                !isInsideRemovalFolder(it.relativePath, folder) || !it.isStandalone(roots)
            }
        ) throw RemovalScopeChanged()
        gate.mutex.withLock {
            if (revision != gate.revision) {
                standaloneFolderKey(path, readRemovalRoots())
            }
        }
        FolderRemovalSnapshot(path, items.map(::ManualRemovalTarget))
    }

    internal suspend fun commitFolderRemoval(snapshot: FolderRemovalSnapshot): FolderDeleteSummary =
        withStorageLock {
            val (initialRevision, initialRoots) = gate.mutex.withLock {
                gate.revision to readRemovalRoots()
            }
            var revision = initialRevision
            var roots = initialRoots
            val folder = standaloneFolderKey(snapshot.path, roots)

            suspend fun verifyTarget(target: ManualRemovalTarget) {
                val row = videoRepository.getById(target.id) ?: throw RemovalScopeChanged()
                if (!target.matches(row) || !isInsideRemovalFolder(row.relativePath, folder) ||
                    !row.isStandalone(roots)
                ) throw RemovalScopeChanged()
            }

            // Preflight the whole confirmed set before touching files. Recheck each target
            // under the configuration mutex immediately before its file and DB operations.
            for (target in snapshot.targets) verifyTarget(target)

            var success = 0
            var skipped = 0
            val failures = mutableListOf<Pair<Long, SyncException>>()
            for (target in snapshot.targets) {
                val result = gate.mutex.withLock {
                    if (revision != gate.revision) {
                        roots = readRemovalRoots()
                        standaloneFolderKey(snapshot.path, roots)
                        revision = gate.revision
                    }
                    verifyTarget(target)
                    removeVerifiedLocalCopy(target.id)
                }
                when (result) {
                    is DeleteMediaResult.Success -> success++
                    is DeleteMediaResult.SkippedNotFound -> skipped++
                    is DeleteMediaResult.Failed -> failures.add(target.id to result.error)
                }
            }
            FolderDeleteSummary(success, skipped, failures.size, failures)
        }

    private fun standaloneFolderKey(path: String, roots: RemovalRoots): String {
        val folder = canonicalRemovalPath(path)
        if (folder.isNullOrBlank() || roots.scope(path).ownership != RemovalOwnership.Standalone) {
            throw RemovalScopeChanged()
        }
        return folder
    }

    internal suspend fun prepareManualFileRemoval(
        id: Long,
        expectedPath: String? = null,
    ): ManualRemovalTarget = withRemovalLocks {
        val row = videoRepository.getById(id) ?: throw RemovalScopeChanged()
        if (row.id != id || (expectedPath != null && row.relativePath != expectedPath) ||
            !row.isStandalone(readRemovalRoots())
        ) throw RemovalScopeChanged()
        ManualRemovalTarget(row)
    }

    internal suspend fun commitManualFileRemoval(target: ManualRemovalTarget): DeleteMediaResult =
        withContext(ioDispatcher) {
            syncEngine.storageOperationMutex.withLock { deleteManualFileLocked(target.id, target) }
        }

    /** Immediate manual removal; both authorization and use happen under the same lock. */
    suspend fun deleteMediaById(id: Long): DeleteMediaResult = withContext(ioDispatcher) {
        syncEngine.storageOperationMutex.withLock { deleteMediaByIdLocked(id) }
    }

    /** Called only while [SyncEngine.storageOperationMutex] is held by a parent workflow. */
    internal suspend fun deleteMediaByIdLocked(id: Long): DeleteMediaResult =
        deleteManualFileLocked(id, expected = null)

    private suspend fun deleteManualFileLocked(id: Long, expected: ManualRemovalTarget?): DeleteMediaResult =
        gate.mutex.withLock {
            val guardFailure = try {
                val row = videoRepository.getById(id)
                    ?: return@withLock DeleteMediaResult.SkippedNotFound(id)
                val roots = readRemovalRoots()
                when {
                    row.id != id || expected?.matches(row) == false -> RemovalScopeChanged()
                    row.storageState != StorageState.READY.name ->
                        SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.DELETE)
                    !row.isStandalone(roots) -> RemovalScopeChanged()
                    else -> null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to verify removal ownership: ${safeErrorDetail(e)}")
                RemovalScopeChanged()
            }
            if (guardFailure != null) DeleteMediaResult.Failed(id, guardFailure)
            else removeVerifiedLocalCopy(id)
        }

    private suspend fun readRemovalRoots(): RemovalRoots =
        RemovalRoots.from(syncRelationRepository.getAllBasePaths()) ?: throw RemovalScopeChanged()

    private suspend fun <T> withRemovalLocks(block: suspend () -> T): T = withStorageLock {
        gate.mutex.withLock { block() }
    }

    private suspend fun <T> withStorageLock(block: suspend () -> T): T = withContext(ioDispatcher) {
        syncEngine.storageOperationMutex.withLock { block() }
    }

    /** Shared filesystem primitive, reached only after the manual authorization above. */
    private suspend fun removeVerifiedLocalCopy(id: Long): DeleteMediaResult {
        val outcome = storagePort.removeLocalFiles(id, RemovalIntent.LocalCopy)
        when (outcome) {
            DeleteOutcome.NoRow -> return DeleteMediaResult.SkippedNotFound(id)
            is DeleteOutcome.Failed -> return DeleteMediaResult.Failed(id, SyncException(outcome.code, SyncOperation.DELETE))
            DeleteOutcome.Changed -> return DeleteMediaResult.Failed(id, SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.DELETE))
            DeleteOutcome.Removed, DeleteOutcome.AlreadyMissing -> Unit
        }

        return try {
            videoRepository.deleteMediaRecord(id)
            if (outcome == DeleteOutcome.AlreadyMissing) DeleteMediaResult.SkippedNotFound(id)
            else DeleteMediaResult.Success(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Local copy removal failed: code=DATABASE_ERROR")
            DeleteMediaResult.Failed(id, SyncException(SyncErrorCode.DATABASE_ERROR, SyncOperation.DELETE, cause = e))
        }
    }

    suspend fun getRecursiveFolderStats(folderPath: String): FolderStats =
        videoRepository.getRecursiveFolderStats(folderPath)
}

private fun shareMimeType(mimeTypes: List<String>): String {
    val types = mimeTypes.distinct()
    return when {
        types.size == 1 -> types.single()
        types.map { it.substringBefore('/') }.distinct().size == 1 ->
            types.first().substringBefore('/') + "/*"
        else -> "*/*"
    }
}
