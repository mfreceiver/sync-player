package cn.vectory.syncplayer.imageviewer

import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.syncplayer.ui.state.ErrorEvent
import cn.vectory.syncplayer.playback.actions.PlaybackUndo
import cn.vectory.syncplayer.playback.actions.UndoResult
import cn.vectory.syncplayer.domain.sync.safeErrorDetail
import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.domain.coroutines.IoDispatcher
import cn.vectory.syncplayer.playback.queue.ImageQueue
import cn.vectory.syncplayer.playback.queue.SAVED_IMAGE_IDS_KEY
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

sealed class ImageOverlay {
    data object Previous : ImageOverlay()
    data object Next : ImageOverlay()
    data object NoPrevious : ImageOverlay()
    data object NoNext : ImageOverlay()
    data class TrashAction(val isIn: Boolean) : ImageOverlay()
}

enum class ImageLoadStatus { LOADING, READY, FAILED }

data class ImageLoadRequest(val imageId: Long, val generation: Long)

data class ImageViewerUiState(
    val currentImage: VideoItemEntity? = null,
    val playbackRecord: PlaybackRecordEntity? = null,
    val controlsVisible: Boolean = true,
    val currentOverlay: ImageOverlay? = null,
    val loadRequest: ImageLoadRequest? = null,
    val loadStatus: ImageLoadStatus = ImageLoadStatus.LOADING,
)

@HiltViewModel
class ImageViewerViewModel @Inject constructor(
    private val savedStateHandle: SavedStateHandle,
    private val videoRepository: VideoRepository,
    private val playbackRepository: PlaybackRepository,
    private val imageQueue: ImageQueue,
    private val playbackUndo: PlaybackUndo,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {

    @Inject lateinit var fileOperations: cn.vectory.syncplayer.ui.util.MediaShareBuilder

    suspend fun buildShareIntent(id: Long): android.content.Intent? = fileOperations.buildShareIntent(id)

    private val _uiState = MutableStateFlow(ImageViewerUiState())
    val uiState: StateFlow<ImageViewerUiState> = _uiState.asStateFlow()

    private val _allImageIds = MutableStateFlow<List<Long>>(emptyList())
    val allImageIds: StateFlow<List<Long>> = _allImageIds.asStateFlow()

    private val savedImageIdsFlow: StateFlow<String?> =
        savedStateHandle.getStateFlow(SAVED_IMAGE_IDS_KEY, null)

    private val errorSeq = AtomicLong(0L)

    /** Error flow for undo/delete operations — surfaced via Snackbar in the UI. */
    private val _imageErrorFlow = MutableStateFlow<ErrorEvent?>(null)

    /** Read-only view of [_imageErrorFlow] for the UI to collect. */
    val imageError: StateFlow<ErrorEvent?> = _imageErrorFlow.asStateFlow()

    /** Surface an error event with an incremented sequence number (AND-030). */
    fun showError(message: String) {
        _imageErrorFlow.update { ErrorEvent(message, errorSeq.incrementAndGet()) }
    }

    /** Clear the image error after the UI has shown it. */
    fun clearError(expectedSeq: Long? = null) {
        // AND-068: seq-guarded clear — see BrowserViewModel.clearError.
        _imageErrorFlow.update { if (expectedSeq == null || it?.seq == expectedSeq) null else it }
    }

    /**
     * Adapter required by [UndoDeleteUseCase]'s existing String-based error callback API.
     * The use case assigns to [MutableStateFlow.value]; intercept that assignment so identical
     * consecutive messages still become distinct [ErrorEvent]s rather than being conflated by
     * the String state flow.
     */
    private val undoDeleteErrorState = MutableStateFlow<String?>(null)
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private val undoDeleteErrorFlow = object : MutableStateFlow<String?> by undoDeleteErrorState {
        override var value: String?
            get() = undoDeleteErrorState.value
            set(value) {
                undoDeleteErrorState.value = value
                value?.let(::showError)
            }
    }

    private var overlayHideJob: Job? = null

    init {
        loadImageIds()
    }

    private fun loadImageIds() {
        // AND-071: anchored consume — see PlayerViewModel.loadFolderVideoIds.
        val anchorId = savedStateHandle.get<Long>("imageItemId") ?: 0L
        val queueIds = imageQueue.consumeIds(anchorId)
        if (queueIds.isNotEmpty()) {
            _allImageIds.value = queueIds
            return
        }
        viewModelScope.launch {
            savedImageIdsFlow.collect { idsStr ->
                val ids = idsStr
                    ?.takeIf { it.isNotBlank() }
                    ?.split(",")
                    ?.mapNotNull { it.trim().toLongOrNull() }
                    ?: emptyList()
                if (ids.isNotEmpty()) {
                    _allImageIds.value = ids
                }
            }
        }
    }

    // BUG-015 pattern: load request generation — a stale request resuming after ANY
    // suspension point must never overwrite a newer request's committed state.
    private val loadGeneration = AtomicLong(0L)

    fun loadImage(imageItemId: Long) {
        val request = ImageLoadRequest(imageItemId, loadGeneration.incrementAndGet())
        _uiState.update {
            it.copy(
                currentImage = null,
                playbackRecord = null,
                loadRequest = request,
                loadStatus = ImageLoadStatus.LOADING,
            )
        }
        viewModelScope.launch {
            try {
                if (_uiState.value.loadRequest != request) return@launch
                val image = videoRepository.getById(imageItemId)
                if (image != null) {
                    val record = playbackRepository.getByVideoId(image.id)
                    if (_uiState.value.loadRequest != request) return@launch
                    _uiState.update { it.copy(
                        currentImage = image,
                        playbackRecord = record,
                        currentOverlay = null
                    ) }
                    markCompleted(image.id)
                } else {
                    completeImageLoad(request, success = false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load image: ${safeErrorDetail(e)}")
                completeImageLoad(request, success = false)
            }
        }
    }

    fun completeImageLoad(request: ImageLoadRequest, success: Boolean) {
        _uiState.update {
            if (it.loadRequest != request || it.loadStatus == ImageLoadStatus.FAILED) it
            else it.copy(loadStatus = if (success) ImageLoadStatus.READY else ImageLoadStatus.FAILED)
        }
    }

    fun retryImage() {
        val state = _uiState.value
        if (state.loadStatus == ImageLoadStatus.FAILED) {
            state.loadRequest?.let { loadImage(it.imageId) }
        }
    }

    fun getPrevImageId(): Long? {
        val ids = _allImageIds.value
        val currentId = _uiState.value.loadRequest?.imageId ?: return null
        val idx = ids.indexOf(currentId)
        return if (idx > 0) ids[idx - 1] else null
    }

    fun getNextImageId(): Long? {
        val ids = _allImageIds.value
        val currentId = _uiState.value.loadRequest?.imageId ?: return null
        val idx = ids.indexOf(currentId)
        return if (idx >= 0 && idx < ids.size - 1) ids[idx + 1] else null
    }

    fun currentExitMediaId(fallbackId: Long): Long =
        uiState.value.loadRequest?.imageId ?: uiState.value.currentImage?.id ?: fallbackId

    fun currentExitMediaItem(): VideoItemEntity? {
        val image = uiState.value.currentImage ?: return null
        val activeId = uiState.value.loadRequest?.imageId ?: image.id
        return image.takeIf { it.id == activeId }
    }

    /**
     * Toggle trashed flag with undo support. [onSuccess] receives the image id captured at
     * call time — the caller uses it as the undo Snackbar's `expectedId` so a stale Snackbar
     * (after switching to the next image) never undoes a newer toggle on the new media.
     *
     * The playback-record refresh is launched separately in `viewModelScope` and only updates
     * `state.playbackRecord` if the currently-loaded image still matches [imageId] — switching
     * to the next item before the refresh completes will NOT overwrite the new item's record.
     *
     * A failed toggle sets [_imageErrorFlow] and never invokes [onSuccess].
     * CancellationException is propagated, never swallowed.
     */
    fun toggleTrashed(onSuccess: (Long) -> Unit = {}) {
        val imageId = _uiState.value.currentImage?.id ?: return
        playbackUndo.performTrashToggleNoGuard(imageId, viewModelScope, undoDeleteErrorFlow) {
            // Refresh the playback record only if the user is still on this image.
            viewModelScope.launch {
                try {
                    val record = playbackRepository.getByVideoId(imageId)
                    _uiState.update { state ->
                        if (state.currentImage?.id == imageId) {
                            state.copy(playbackRecord = record)
                        } else {
                            // Switched to another image — do NOT overwrite the new item's record.
                            state
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to refresh playback record after toggle id=$imageId", e)
                }
            }
            // Surface the captured id (NOT the current state's id) so a stale Snackbar can never
            // undo a newer toggle on a different image.
            onSuccess(imageId)
        }
    }

    /**
     * Undo the most recent delete operation (trash toggle).
     * @param expectedId If provided, only undo if the current pending operation matches this id.
     * Returns the result so the caller can show appropriate feedback.
     */
    suspend fun undoDelete(expectedId: Long? = null): UndoResult = playbackUndo.undo(expectedId)

    fun toggleControls() {
        _uiState.update { it.copy(controlsVisible = !it.controlsVisible) }
    }

    fun showOverlay(overlay: ImageOverlay) {
        _uiState.update { it.copy(currentOverlay = overlay) }
        overlayHideJob?.cancel()
        overlayHideJob = viewModelScope.launch {
            delay(750L)
            _uiState.update { it.copy(currentOverlay = null) }
        }
    }

    fun hideOverlay() {
        overlayHideJob?.cancel()
        _uiState.update { it.copy(currentOverlay = null) }
    }

    /**
     * Dedicated independent scope for saving playback progress (AND-031).
     * Mirrored from PlayerViewModel.progressSaveScope so recents-swipe teardown
     * doesn't cancel in-flight saves when viewModelScope is cancelled.
     * This scope is deliberately independent of the ViewModel lifecycle (and intentionally
     * not cancelled in onCleared) so a just-launched save always completes.
     *
     * Each save is bounded by [saveTimeoutMs]: a permanently-hung repository call is
     * abandoned (logged) instead of leaking a coroutine — and the ViewModel reference
     * it captures — for the lifetime of the process.
     */
    private val progressSaveScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    /**
     * Upper bound for a single progress save, read at each save's execution time.
     * Instance-level (not const) so tests can inject a small value.
     */
    @Volatile
    @VisibleForTesting
    internal var saveTimeoutMs: Long = 5_000L

    /** Number of progress saves currently in flight on [progressSaveScope]. */
    @get:VisibleForTesting
    internal val activeProgressSaveCount: Int
        get() = progressSaveScope.coroutineContext.job.children.count()

    private fun markCompleted(imageId: Long) {
        progressSaveScope.launch {
            try {
                // Unit-returning call: a null result means the timeout fired and the
                // hung save was abandoned. External (scope/job) cancellation is not
                // swallowed by withTimeoutOrNull — it rethrows, handled below.
                val saved = withTimeoutOrNull(saveTimeoutMs) {
                    playbackRepository.saveProgress(imageId, 1L, 1L)
                }
                if (saved == null) {
                    // Fixed text only — no paths or underlying messages (red line #4).
                    Log.w(TAG, "Progress save timed out after ${saveTimeoutMs}ms (imageId=$imageId)")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to mark image completed: ${safeErrorDetail(e)}")
            }
        }
    }

    companion object {
        private const val TAG = "ImageViewerViewModel"
    }
}
