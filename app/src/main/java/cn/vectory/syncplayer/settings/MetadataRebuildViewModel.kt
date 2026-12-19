package cn.vectory.syncplayer.settings

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.domain.coroutines.IoDispatcher
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.storage.MediaExistence
import cn.vectory.syncplayer.sync.DeleteOutcome
import cn.vectory.syncplayer.sync.RefResolution
import cn.vectory.syncplayer.sync.RemovalIntent
import cn.vectory.syncplayer.sync.RemovalSnapshot
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.sync.ImageMetadataExtractor
import cn.vectory.syncplayer.sync.VideoMetadataExtractor
import cn.vectory.syncplayer.sync.SyncEngine
import cn.vectory.syncplayer.sync.SyncStoragePort
import cn.vectory.syncplayer.sync.syncErrorMessage
import cn.vectory.syncplayer.ui.util.isImageFile
import cn.vectory.syncplayer.ui.util.isVideoFile
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class DiscoveryResult(
    /** 发现时正文确定缺失的引用，提交前须复查。 */
    val orphanedRecords: List<RemovalSnapshot>,
    /** 元数据缺失（duration/width 等），可经 content:// 重新提取。 */
    val incompleteRecords: List<VideoItemEntity>,
)

data class CleanupSummary(
    val success: Int = 0,
    val failed: Int = 0,
    val failures: List<Pair<Long, String>> = emptyList(),
)

@HiltViewModel
class MetadataRebuildViewModel @Inject constructor(
    private val videoRepository: VideoRepository,
    private val videoMetadataExtractor: VideoMetadataExtractor,
    private val imageMetadataExtractor: ImageMetadataExtractor,
    private val syncEngine: SyncEngine,
    // 外部 SD v2：经存储端口做卷感知存在性探测（legacy 端口委托内部卷 store）。
    private val storagePort: SyncStoragePort,
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {

    private val _discoveryResult = MutableStateFlow<DiscoveryResult?>(null)
    val discoveryResult = _discoveryResult.asStateFlow()

    private val _isDiscovering = MutableStateFlow(false)
    val isDiscovering = _isDiscovering.asStateFlow()

    private val _isRebuilding = MutableStateFlow(false)
    val isRebuilding = _isRebuilding.asStateFlow()

    private val _isComplete = MutableStateFlow(false)
    val isComplete = _isComplete.asStateFlow()

    private val _completedCount = MutableStateFlow(0)
    val completedCount = _completedCount.asStateFlow()

    private val _totalCount = MutableStateFlow(0)
    val totalCount = _totalCount.asStateFlow()

    private val _currentFile = MutableStateFlow<String?>(null)
    val currentFile = _currentFile.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()

    private val _cleanupSummary = MutableStateFlow<CleanupSummary?>(null)
    val cleanupSummary = _cleanupSummary.asStateFlow()

    private var rebuildJob: Job? = null
    private var discoverJob: Job? = null

    fun discover() {
        if (_isDiscovering.value) return
        discoverJob = viewModelScope.launch {
            _isDiscovering.value = true
            _error.value = null
            _isComplete.value = false
            _discoveryResult.value = null
            _totalCount.value = 0
            _cleanupSummary.value = null
            try {
                withContext(ioDispatcher) {
                    syncEngine.storageOperationMutex.withLock {
                        val dbRecords = videoRepository.getAll()
                        val orphanedRecords = mutableListOf<RemovalSnapshot>()
                        val incompleteRecords = mutableListOf<VideoItemEntity>()

                        for (record in dbRecords) {
                            val snapshot = when (val ref = storagePort.resolveRemovalRef(record.id)) {
                                is RefResolution.Ready -> ref.snapshot
                                is RefResolution.Invalid -> throw SyncException(ref.code, SyncOperation.SCAN)
                                is RefResolution.Pending, RefResolution.NoRow -> continue
                            }
                            when (storagePort.probeRemoval(snapshot)) {
                                MediaExistence.EXISTS -> {
                                    val incomplete = when {
                                        isVideoFile(record.fileName) -> record.duration == null
                                        isImageFile(record.fileName) -> record.width == null
                                        else -> false
                                    }
                                    if (incomplete) incompleteRecords.add(record)
                                }
                                MediaExistence.NOT_FOUND -> orphanedRecords.add(snapshot)
                                is MediaExistence.IO_ERROR -> throw SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.SCAN)
                            }
                        }

                        _discoveryResult.value = DiscoveryResult(orphanedRecords, incompleteRecords)
                        _totalCount.value = orphanedRecords.size + incompleteRecords.size
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _error.value = syncErrorMessage(e, context)
            } finally {
                _isDiscovering.value = false
                discoverJob = null
            }
        }
    }

    /** Rebuild orphans + incomplete. */
    fun startRebuild() {
        // Re-entrant taps must not queue a second pass: it would re-extract the incomplete
        // records and reset the progress counters of the run still holding the lock.
        if (_isRebuilding.value) return
        val result = _discoveryResult.value ?: return
        // Published synchronously: the guard must hold before the coroutine body runs on a
        // non-immediate dispatcher; the body's finally and cancelRebuild() clear it.
        _isRebuilding.value = true
        rebuildJob = viewModelScope.launch {
            _completedCount.value = 0
            _error.value = null
            _cleanupSummary.value = null

            try {
                withContext(ioDispatcher) {
                    syncEngine.storageOperationMutex.withLock {
                        var success = 0
                        val failures = mutableListOf<Pair<Long, String>>()
                        for (snapshot in result.orphanedRecords) {
                            val id = snapshot.ref.id
                            _currentFile.value = snapshot.relativePath.substringAfterLast('/')
                            val error = when (val outcome = storagePort.removeLocalFiles(id, RemovalIntent.Orphan(snapshot))) {
                                DeleteOutcome.AlreadyMissing -> try {
                                    videoRepository.deleteMediaRecord(id)
                                    success++
                                    null
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    SyncErrorCode.DATABASE_ERROR
                                }
                                DeleteOutcome.Changed, DeleteOutcome.NoRow -> null
                                is DeleteOutcome.Failed -> outcome.code
                                DeleteOutcome.Removed -> SyncErrorCode.STORAGE_ERROR
                            }
                            if (error != null) {
                                failures.add(id to syncErrorMessage(SyncException(error, SyncOperation.DELETE), context))
                            }
                            _completedCount.value++
                        }

                        for (record in result.incompleteRecords) {
                            _currentFile.value = record.fileName
                            val fresh = videoRepository.getById(record.id) ?: continue
                            try {
                                if (isImageFile(fresh.fileName)) imageMetadataExtractor.extractAndSave(fresh)
                                else videoMetadataExtractor.extractAndSave(fresh)
                                success++
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.w(TAG, "Failed to extract metadata: code=${(e as? SyncException)?.code ?: SyncErrorCode.UNKNOWN}")
                                failures.add(record.id to syncErrorMessage(e, context))
                            }
                            _completedCount.value++
                        }

                        if (failures.isNotEmpty()) {
                            _cleanupSummary.value = CleanupSummary(
                                success = success,
                                failed = failures.size,
                                failures = failures,
                            )
                        }
                    }
                }

                _discoveryResult.value = null
                _isComplete.value = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _error.value = syncErrorMessage(e, context)
            } finally {
                _isRebuilding.value = false
                _currentFile.value = null
            }
        }
    }

    fun cancelRebuild() {
        rebuildJob?.cancel()
        rebuildJob = null
        discoverJob?.cancel()
        discoverJob = null
        _isRebuilding.value = false
        _isDiscovering.value = false
        _currentFile.value = null
    }

    companion object {
        private const val TAG = "MetadataRebuildViewModel"
    }
}
