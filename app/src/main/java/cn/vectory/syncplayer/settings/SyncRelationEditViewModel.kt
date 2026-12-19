package cn.vectory.syncplayer.settings

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.model.RemoteFile
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncRelation
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.data.repository.SyncSourceRepository
import cn.vectory.syncplayer.data.repository.UserPreferencesRepository
import cn.vectory.syncplayer.data.repository.SyncSourceCredentialUncertainException
import cn.vectory.syncplayer.sync.CleanupBoundary
import cn.vectory.syncplayer.sync.RemoteFileClient
import cn.vectory.syncplayer.domain.coroutines.IoDispatcher
import cn.vectory.syncplayer.storage.StoragePaths
import cn.vectory.syncplayer.sync.VOLUME_ID_INTERNAL
import cn.vectory.syncplayer.sync.RemoteFileClientFactory
import cn.vectory.syncplayer.sync.classifyRemoteError
import cn.vectory.syncplayer.sync.RemoteBrowseError
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.sync.syncErrorMessage
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class StorageInfo(
    val typeLabel: String,
    val pathLabel: String,  // The screen uses this slot for the format label.
)

/**
 * F09: typed test-drive outcome for the remote-path check. The ViewModel only carries
 * the type (+ structured [SyncErrorCode]); display strings are mapped at the Screen via
 * stringResource against existing entries — the ViewModel never produces copy.
 */
sealed interface RelationTestResult {
    data object CredentialsRequired : RelationTestResult
    /** 远端目录可访问（唯一成功态）。 */
    data object DirAccessible : RelationTestResult

    /** 前置条件不满足，未发起网络访问。 */
    data class PreconditionFailed(val reason: Reason) : RelationTestResult {
        enum class Reason { NO_SOURCE, NO_PATH }
    }

    /** 访问失败；[code] 为结构化错误码（对非 SyncException 的回退分类镜像 syncErrorMessage）。 */
    data class AccessFailed(val code: SyncErrorCode) : RelationTestResult
}

enum class RelationEditLoadState { LOADING, READY, FAILED }

/** F09: typed save/delete outcome — 颜色与导航（仅 Saved 返回列表）由类型分支驱动。 */
sealed interface RelationSaveResult {
    data object Saved : RelationSaveResult
    data object Deleted : RelationSaveResult
    data object DeleteFailed : RelationSaveResult
}

/**
 * Protocol-aware remote path normalization for the save entry (L4-1).
 *
 * SMB and SFTP deliberately diverge on anchoring semantics:
 *  - SMB strips a leading `/` (share-root-relative model); the bare server root `/`
 *    (no share name) is REJECTED, while a share root such as `media` is allowed and
 *    saved as `media`. The scanner's E8 guard rejects an empty share at scan time;
 *    this check only moves that failure to save time.
 *  - SFTP PRESERVES a leading `/` (absolute anchoring; stripping it would flip an
 *    absolute scan to server-cwd-relative). SFTP root `/` stays a legal sync target.
 *  - Bare `.` is REJECTED for both protocols: it is cwd-relative and drifting;
 *    rewriting it to `/` would flip the anchoring and scan the wrong directory.
 *  - `..` segments are REJECTED for both (sync roots must be canonical stable paths).
 *  - SMB rejects empty and dot segments; SFTP collapses them.
 *    Dots inside a name (`shows/v2.0`) stay as-is.
 *
 * Returns null when the input must be rejected. Pure function: no logging, no echo
 * of the input (red line #6).
 */
internal fun normalizeRemotePath(raw: String, protocol: SyncProtocol): String? {
    if (protocol == SyncProtocol.SMB) {
        return cn.vectory.syncplayer.domain.sync.normalizeSmbPath(raw.trim())?.takeUnless { it == "/" }
    }
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val absolute = protocol == SyncProtocol.SFTP && trimmed.startsWith("/")
    val segments = mutableListOf<String>()
    for (segment in trimmed.split('/')) {
        when {
            segment.isEmpty() || segment == "." -> Unit // collapse empty / dot-only segments
            segment == ".." -> return null              // traversal rejected for both protocols
            else -> segments.add(segment)
        }
    }
    if (segments.isEmpty()) {
        // Path consists solely of separators and `.` segments.
        return when {
            absolute -> "/"  // explicit SFTP absolute root — existing legal sync target
            else -> null     // bare `.` (cwd-relative) and SMB root — both rejected
        }
    }
    return (if (absolute) "/" else "") + segments.joinToString("/")
}

private fun normalizeSmbPreviewPath(raw: String): String? {
    val normalized = cn.vectory.syncplayer.domain.sync.normalizeSmbPath(raw) ?: return null
    return if (raw.startsWith("/") && normalized != "/") "/$normalized" else normalized
}

@HiltViewModel
class SyncRelationEditViewModel @Inject constructor(
    private val syncRelationRepository: SyncRelationRepository,
    private val syncSourceRepository: SyncSourceRepository,
    private val remoteFileClientFactory: RemoteFileClientFactory,
    private val storagePaths: StoragePaths,
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    savedStateHandle: SavedStateHandle,
    private val userPreferences: UserPreferencesRepository,
) : ViewModel() {

    private val _hasUnsavedChanges = MutableStateFlow(false)
    val hasUnsavedChanges = _hasUnsavedChanges.asStateFlow()
    private data class FormSnapshot(val name: String, val sourceId: Long, val remote: String, val local: String)
    private var initialForm = FormSnapshot("", 0L, "", "")
    private fun currentForm() = FormSnapshot(
        _name.value, _selectedSourceId.value, _remotePath.value, _localBasePath.value
    )
    private fun updateUnsaved() {
        _hasUnsavedChanges.value = _loadState.value == RelationEditLoadState.READY && !_isSaving.value &&
            _saveResult.value != RelationSaveResult.Saved && currentForm() != initialForm
    }

    val relationId: Long = savedStateHandle.get<Long>("relationId") ?: 0L

    private val _name = MutableStateFlow("")
    val name = _name.asStateFlow()

    private val _selectedSourceId = MutableStateFlow(0L)
    val selectedSourceId = _selectedSourceId.asStateFlow()

    private val _remotePath = MutableStateFlow("")
    val remotePath = _remotePath.asStateFlow()

    private val _localBasePath = MutableStateFlow("")
    val localBasePath = _localBasePath.asStateFlow()

    private val _availableSources = MutableStateFlow<List<SyncSource>>(emptyList())
    val availableSources = _availableSources.asStateFlow()

    private val _remoteDirectories = MutableStateFlow<List<RemoteFile>>(emptyList())
    val remoteDirectories = _remoteDirectories.asStateFlow()

    private val _currentRemoteBrowsePath = MutableStateFlow("/")
    val currentRemoteBrowsePath = _currentRemoteBrowsePath.asStateFlow()

    private val _isSaving = MutableStateFlow(false)
    val isSaving = _isSaving.asStateFlow()

    private val _saveResult = MutableStateFlow<RelationSaveResult?>(null)
    val saveResult = _saveResult.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()

    private val _browseError = MutableStateFlow<RemoteBrowseError?>(null)
    val browseError = _browseError.asStateFlow()

    private val _isBrowsing = MutableStateFlow(false)
    val isBrowsing = _isBrowsing.asStateFlow()

    private val _isTesting = MutableStateFlow(false)
    val isTesting = _isTesting.asStateFlow()

    private val _testResult = MutableStateFlow<RelationTestResult?>(null)
    val testResult = _testResult.asStateFlow()

    private val _storageInfo = MutableStateFlow<StorageInfo?>(null)
    val storageInfo: StateFlow<StorageInfo?> = _storageInfo.asStateFlow()
    private val _loadState = MutableStateFlow(RelationEditLoadState.LOADING)
    val loadState = _loadState.asStateFlow()
    private val _credentialsRequired = MutableStateFlow(false)
    val credentialsRequired = _credentialsRequired.asStateFlow()
    private val _canSelectRemotePath = MutableStateFlow(false)
    val canSelectRemotePath = _canSelectRemotePath.asStateFlow()
    private var loadGeneration = 0L
    private var loadJob: Job? = null
    private var remoteGeneration = 0L
    private var browseGeneration = 0L
    private var browseJob: Job? = null
    private var testJob: Job? = null
    private data class RemoteRequest(
        val sourceId: Long,
        val path: String,
        val generation: Long,
        val browseGeneration: Long = 0L,
    )
    private var validatedDirectory: RemoteRequest? = null

    private fun invalidateRemote() {
        // Invalidate BEFORE cancellation: old catches/finally must not own new UI state.
        remoteGeneration++
        browseGeneration++
        browseJob?.cancel()
        testJob?.cancel()
        validatedDirectory = null
        _canSelectRemotePath.value = false
        _remoteDirectories.value = emptyList()
        _browseError.value = null
        _error.value = null
        _credentialsRequired.value = false
        _testResult.value = null
        _isBrowsing.value = false
        _isTesting.value = false
    }

    private fun isCurrent(request: RemoteRequest, browsing: Boolean): Boolean =
        request.generation == remoteGeneration && request.sourceId == _selectedSourceId.value &&
            request.path == (if (browsing) _currentRemoteBrowsePath.value else _remotePath.value.trim())

    private fun isCurrentBrowse(request: RemoteRequest): Boolean =
        request.browseGeneration == browseGeneration && isCurrent(request, true)

    private fun nextBrowseRequest(): RemoteRequest = RemoteRequest(
        sourceId = _selectedSourceId.value,
        path = _currentRemoteBrowsePath.value,
        generation = remoteGeneration,
        browseGeneration = ++browseGeneration,
    )

    init {
        retryLoad()
        loadStorageInfo()
    }

    fun retryLoad(): Job {
        if (_loadState.value == RelationEditLoadState.READY || _isSaving.value) return Job().apply { complete() }
        val generation = ++loadGeneration
        loadJob?.cancel()
        invalidateRemote()
        _loadState.value = RelationEditLoadState.LOADING
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val sources = syncSourceRepository.getAll()
                if (generation != loadGeneration) return@launch
                val relation = if (relationId > 0) syncRelationRepository.getById(relationId) else null
                if (generation != loadGeneration) return@launch
                if (relationId > 0) checkNotNull(relation) { "Relation missing" }
                _availableSources.value = sources
                if (relation != null) {
                    _name.value = relation.name
                    _selectedSourceId.value = relation.syncSourceId
                    _remotePath.value = relation.remotePath
                    _localBasePath.value = relation.localBasePath
                    _currentRemoteBrowsePath.value = relation.remotePath
                }
                initialForm = currentForm()
                _loadState.value = RelationEditLoadState.READY
                updateUnsaved()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (generation == loadGeneration) _loadState.value = RelationEditLoadState.FAILED
            }
        }
        loadJob = job
        job.start()
        return job
    }

    private fun loadStorageInfo() {
        viewModelScope.launch {
            userPreferences.defaultWriteVolume.catch {
                if (it !is Exception || it is CancellationException) throw it
                _storageInfo.value = null
            }.collect { volumeId ->
                val internal = volumeId == VOLUME_ID_INTERNAL
                _storageInfo.value = StorageInfo(
                    typeLabel = context.getString(
                        if (internal) R.string.storage_current_internal else R.string.storage_current_external
                    ),
                    pathLabel = context.getString(
                        if (internal) R.string.storage_format_plain else R.string.storage_format_encrypted
                    ),
                )
            }
        }
    }

    fun setName(value: String) { if (!_isSaving.value) { _name.value = value; updateUnsaved() } }
    fun setRemotePath(value: String) {
        if (_isSaving.value || _remotePath.value == value) return
        invalidateRemote()
        _remotePath.value = value
        _currentRemoteBrowsePath.value = value
        updateUnsaved()
    }
    fun setLocalBasePath(value: String) { if (!_isSaving.value) { _localBasePath.value = value; updateUnsaved() } }
    fun selectSource(id: Long) {
        if (_isSaving.value || _selectedSourceId.value == id) return
        invalidateRemote()
        _selectedSourceId.value = id
        _currentRemoteBrowsePath.value = "/"
        updateUnsaved()
    }

    // Local base path is a pure logical path string (encrypted volume has no browsable plaintext dirs).
    // Directory materializes on first sync under MediaFileStore.

    // --- Remote directory browsing ---

    fun browseRemote() {
        if (_isSaving.value || _loadState.value != RelationEditLoadState.READY || _isBrowsing.value) return
        invalidateRemote()
        val request = nextBrowseRequest()
        val source = _availableSources.value.find { it.id == request.sourceId }
        if (source == null) {
            _error.value = context.getString(R.string.relation_select_source_first)
            return
        }
        val browsePath = if (source.protocol == SyncProtocol.SMB) {
            normalizeSmbPreviewPath(request.path) ?: run {
                _browseError.value = RemoteBrowseError.OTHER
                return
            }
        } else request.path
        _isBrowsing.value = true
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            var client: RemoteFileClient? = null
            try {
                // 主体与失败处理分支都跑在收尾边界内（[CleanupBoundary.withCleanup]，不变量 14）：
                // 主体逃出的异常原样交给 catch 分支，收尾断开失败只挂在它下面。
                CleanupBoundary.withCleanup("RELATION_BROWSE disconnect", { client?.disconnect() }) browse@{
                    try {
                        val loaded = syncSourceRepository.getById(request.sourceId)
                        if (!isCurrentBrowse(request)) return@browse
                        val credentials = checkNotNull(loaded) { "Source missing" }
                        val connection = remoteFileClientFactory.create(credentials.protocol)
                        client = connection
                        connection.connect(credentials, browsePath)
                        if (!isCurrentBrowse(request)) return@browse
                        val directories = connection.listDirectories(browsePath)
                        if (!isCurrentBrowse(request)) return@browse
                        _remoteDirectories.value = directories
                        validatedDirectory = request
                    } catch (e: CancellationException) {
                        // 整个处理分支包在 [CleanupBoundary.handling] 里：块正常返回后重抛原取消。
                        CleanupBoundary.handling(e) {
                            if (isCurrentBrowse(request)) validatedDirectory = null
                        }
                    } catch (e: SyncSourceCredentialUncertainException) {
                        CleanupBoundary.handling(e) {
                            if (isCurrentBrowse(request)) _credentialsRequired.value = true
                        }
                    } catch (e: Exception) {
                        CleanupBoundary.handling(e) {
                            if (isCurrentBrowse(request)) _browseError.value = classifyRemoteError(e)
                        }
                    }
                }
            } catch (e: CancellationException) {
                // 主体自己的取消已在上面使验证失效；这里补上收尾断开自己的取消。
                if (isCurrentBrowse(request)) validatedDirectory = null
                throw e
            } finally {
                // 状态复位保持最外层：收尾之后仍然执行。
                if (isCurrentBrowse(request)) {
                    _isBrowsing.value = false
                    _canSelectRemotePath.value = validatedDirectory == request &&
                        !_credentialsRequired.value && _browseError.value == null && _error.value == null
                }
            }
        }
        browseJob = job
        job.start()
    }

    fun cancelRemoteBrowse() {
        // Advance browse ownership BEFORE cancellation so a late or non-cancellable browse job
        // becomes a no-op without bumping remoteGeneration or touching testRemotePath().
        browseGeneration++
        browseJob?.cancel()
        validatedDirectory = null
        _canSelectRemotePath.value = false
        _remoteDirectories.value = emptyList()
        _browseError.value = null
        _isBrowsing.value = false
    }

    fun clearBrowseError() {
        _browseError.value = null
    }

    fun testRemotePath() {
        if (_isSaving.value || _loadState.value != RelationEditLoadState.READY || _isTesting.value) return
        invalidateRemote()
        val request = RemoteRequest(_selectedSourceId.value, _remotePath.value.trim(), remoteGeneration)
        val source = _availableSources.value.find { it.id == request.sourceId }
        val rawPath = request.path
        val path = if (source?.protocol == SyncProtocol.SMB) {
            normalizeSmbPreviewPath(rawPath)
        } else rawPath
        if (source == null || rawPath.isBlank() || path == null) {
            _testResult.value = when {
                source == null -> RelationTestResult.PreconditionFailed(
                    RelationTestResult.PreconditionFailed.Reason.NO_SOURCE
                )
                rawPath.isBlank() -> RelationTestResult.PreconditionFailed(
                    RelationTestResult.PreconditionFailed.Reason.NO_PATH
                )
                else -> RelationTestResult.AccessFailed(SyncErrorCode.UNKNOWN)
            }
            return
        }
        _isTesting.value = true
        _testResult.value = null
        _credentialsRequired.value = false
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            var client: RemoteFileClient? = null
            try {
                // 主体与失败处理分支都跑在收尾边界内（[CleanupBoundary.withCleanup]，不变量 14）：
                // 主体逃出的异常原样交给 catch 分支，收尾断开失败只挂在它下面。
                CleanupBoundary.withCleanup("RELATION_TEST_PATH disconnect", { client?.disconnect() }) testPath@{
                    try {
                        val loaded = syncSourceRepository.getById(request.sourceId)
                        if (!isCurrent(request, false)) return@testPath
                        val credentials = checkNotNull(loaded) { "Source missing" }
                        val connection = remoteFileClientFactory.create(credentials.protocol)
                        client = connection
                        connection.connect(credentials, path)
                        if (!isCurrent(request, false)) return@testPath
                        connection.listDirectories(path)
                        if (!isCurrent(request, false)) return@testPath
                        _testResult.value = RelationTestResult.DirAccessible
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: SyncSourceCredentialUncertainException) {
                        CleanupBoundary.handling(e) {
                            if (isCurrent(request, false)) {
                                _credentialsRequired.value = true
                                _testResult.value = RelationTestResult.CredentialsRequired
                            }
                        }
                    } catch (e: Exception) {
                        // F09: 只携带结构化码，展示由 Screen 映射。对非 SyncException 的回退
                        // 分类镜像 syncErrorMessage（SocketTimeout/UnknownHost→超时族、
                        // ConnectException→CONNECTION_REFUSED、其余→UNKNOWN）。
                        // 整个处理分支包在 [CleanupBoundary.handling] 里：写 UI 状态时逃出的异常
                        // 与原失败合流后抛出，原失败不被替换。
                        CleanupBoundary.handling(e) {
                            if (isCurrent(request, false)) _testResult.value = RelationTestResult.AccessFailed(
                                (e as? SyncException)?.code ?: when (e) {
                                    is SocketTimeoutException -> SyncErrorCode.TIMEOUT
                                    is UnknownHostException -> SyncErrorCode.UNKNOWN_HOST
                                    is ConnectException -> SyncErrorCode.CONNECTION_REFUSED
                                    else -> SyncErrorCode.UNKNOWN
                                }
                            )
                        }
                    }
                }
            } finally {
                // 状态复位保持最外层：收尾之后仍然执行。
                if (isCurrent(request, false)) _isTesting.value = false
            }
        }
        testJob = job
        job.start()
    }

    fun navigateRemoteUp() {
        if (_isSaving.value) return
        if (_isBrowsing.value || _isTesting.value || _loadState.value != RelationEditLoadState.READY) return
        val current = _currentRemoteBrowsePath.value
        if (current.isEmpty() || current == "/") return
        val lastSlash = current.trimEnd('/').lastIndexOf('/')
        _currentRemoteBrowsePath.value = if (lastSlash > 0) current.substring(0, lastSlash) else "/"
        browseRemote()
    }

    fun navigateRemoteInto(dirName: String) {
        if (_isSaving.value) return
        if (_isBrowsing.value || _isTesting.value || !_canSelectRemotePath.value ||
            _loadState.value != RelationEditLoadState.READY) return
        if (_remoteDirectories.value.none { it.name == dirName }) return
        val base = _currentRemoteBrowsePath.value.trimEnd('/')
        _currentRemoteBrowsePath.value = if (base == "/") "/$dirName" else "$base/$dirName"
        browseRemote()
    }

    fun selectRemotePath(): Boolean {
        // An empty successful directory is valid; an empty failed listing is not.
        if (_isSaving.value) return false
        val validated = validatedDirectory ?: return false
        if (!isCurrent(validated, true) || _isBrowsing.value || _isTesting.value ||
            !_canSelectRemotePath.value || _credentialsRequired.value ||
            _browseError.value != null || _error.value != null) return false
        _remotePath.value = validated.path
        updateUnsaved()
        return true
    }

    // --- Save ---

    fun save() {
        if (_loadState.value != RelationEditLoadState.READY || _isSaving.value) return
        invalidateRemote()
        _saveResult.value = null

        val name = _name.value.trim()
        val sourceId = _selectedSourceId.value
        val remotePath = _remotePath.value
        val localBasePath = _localBasePath.value
        val source = _availableSources.value.find { it.id == sourceId }
        if (name.isEmpty() || sourceId == 0L || remotePath.isBlank() || localBasePath.isBlank()) {
            _error.value = context.getString(R.string.relation_complete_fields)
            return
        }
        val normalizedRemotePath = source?.let { normalizeRemotePath(remotePath, it.protocol) }
        if (normalizedRemotePath == null) {
            _error.value = context.getString(R.string.relation_invalid_remote_path)
            return
        }

        val id = relationId.coerceAtLeast(0L)
        _isSaving.value = true
        updateUnsaved()
        viewModelScope.launch {
            try {
                val normalizedBasePath = try {
                    withContext(ioDispatcher) { storagePaths.normalizeAndValidateRelativePath(localBasePath) }
                } catch (_: SecurityException) {
                    _error.value = context.getString(R.string.relation_invalid_base_path)
                    return@launch
                }
                if (syncRelationRepository.checkBasePathConflict(normalizedBasePath, id).isNotEmpty()) {
                    _error.value = context.getString(R.string.relation_base_dir_conflict)
                    return@launch
                }
                syncRelationRepository.save(
                    SyncRelation(
                        id = id,
                        name = name,
                        syncSourceId = sourceId,
                        remotePath = normalizedRemotePath,
                        localBasePath = normalizedBasePath
                    )
                )
                _saveResult.value = RelationSaveResult.Saved
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _error.value = context.getString(R.string.relation_save_failed, syncErrorMessage(e, context))
            } finally {
                _isSaving.value = false
                updateUnsaved()
            }
        }
    }

    fun deleteRelation() {
        if (relationId <= 0 || _isSaving.value) return
        _isSaving.value = true
        updateUnsaved()
        viewModelScope.launch {
            _saveResult.value = null
            try {
                syncRelationRepository.delete(relationId)
                _saveResult.value = RelationSaveResult.Deleted
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _saveResult.value = RelationSaveResult.DeleteFailed
            } finally {
                _isSaving.value = false
                updateUnsaved()
            }
        }
    }
}
