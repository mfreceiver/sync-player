package cn.vectory.syncplayer.imageviewer

import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.syncplayer.ui.state.ErrorEvent
import cn.vectory.syncplayer.ui.state.ErrorEventPublisher
import cn.vectory.syncplayer.ui.state.TransientFeedback
import cn.vectory.syncplayer.playback.queue.MediaQueueSnapshot
import cn.vectory.syncplayer.playback.queue.QueueDirection
import cn.vectory.syncplayer.playback.queue.parseSavedQueueIds
import cn.vectory.syncplayer.playback.session.MediaRequestGate
import cn.vectory.syncplayer.playback.session.MediaRequestKey
import cn.vectory.syncplayer.playback.actions.MediaActionGuard
import cn.vectory.syncplayer.playback.actions.RefreshTicket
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

sealed class ImageOverlay {
    data object Previous : ImageOverlay()
    data object Next : ImageOverlay()
    data object NoPrevious : ImageOverlay()
    data object NoNext : ImageOverlay()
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
    val hasThumbnail: Boolean = false,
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

    private val errors = ErrorEventPublisher()
    val imageError: StateFlow<ErrorEvent?> = errors.events

    fun showError(message: String) = errors.show(message)
    fun clearError(expectedSeq: Long? = null) = errors.clear(expectedSeq)

    private val feedback = TransientFeedback<ImageOverlay>(viewModelScope) { overlay ->
        _uiState.update { it.copy(currentOverlay = overlay) }
    }
    private val gate = MediaRequestGate()
    private val actionGuard = MediaActionGuard()
    private val metadataJobs = mutableMapOf<ImageSlotKey, Job>()
    private var queue = MediaQueueSnapshot.empty()
    private var slotGeneration = 0L
    private var decodeRevision = 0L
    private enum class ThumbnailState { Loading, Ready, Failed }
    private data class ThumbnailEntry(val key: ViewerDecodeKey, val state: ThumbnailState)

    private val thumbnails = mutableMapOf<ImageSlotKey, ThumbnailEntry>()
    private var completedVisit = false
    private val _window = MutableStateFlow<ViewerWindow?>(null)
    internal val window: StateFlow<ViewerWindow?> = _window.asStateFlow()

    init {
        loadImageIds()
    }

    private fun loadImageIds() {
        val anchorId = savedStateHandle.get<Long>("imageItemId") ?: 0L
        val queueIds = imageQueue.consumeIds(anchorId)
        if (queueIds.isNotEmpty()) {
            updateQueue(queueIds)
            return
        }
        viewModelScope.launch {
            savedImageIdsFlow.collect { raw ->
                val ids = parseSavedQueueIds(raw)
                if (ids.isNotEmpty()) updateQueue(ids)
            }
        }
    }

    private fun updateQueue(ids: List<Long>) {
        val updated = queue.updated(ids)
        if (updated === queue) return
        queue = updated
        _allImageIds.value = queue.ids
        val old = _window.value ?: return
        val neighbors = queue.neighbors(old.current.key.imageId)
        val previous = neighbors.previousId?.let { id -> reuseOrCreateSlot(id, old) }
        val next = neighbors.nextId?.let { id -> reuseOrCreateSlot(id, old) }
        val newWindow = ViewerWindow(queue.revision, previous, old.current, next)
        _window.value = newWindow
        syncWindowResources(newWindow)
        previous?.takeIf { it.metadata == MetadataState.Loading }?.let(::loadMetadata)
        next?.takeIf { it.metadata == MetadataState.Loading }?.let(::loadMetadata)
    }

    private fun reuseOrCreateSlot(id: Long, old: ViewerWindow): ImageSlot =
        old.allSlots().firstOrNull { it.key.imageId == id } ?: newSlot(id)

    private fun syncWindowResources(window: ViewerWindow) {
        val keys = window.allSlots().map { it.key }.toSet()
        thumbnails.keys.retainAll(keys)
        val evicted = metadataJobs.keys.filter { it !in keys }
        evicted.forEach { key -> metadataJobs.remove(key)?.cancel() }
    }

    private fun newSlot(id: Long): ImageSlot = ImageSlot(
        ImageSlotKey(id, ++slotGeneration), null, MetadataState.Loading,
        DecodeState.Empty, null, null,
    )

    fun loadImage(imageItemId: Long) {
        val request = gate.begin(imageItemId)
        completedVisit = false
        thumbnails.clear()
        val neighbors = queue.neighbors(imageItemId)
        val previous = neighbors.previousId?.let(::newSlot)
        val current = newSlot(imageItemId)
        val next = neighbors.nextId?.let(::newSlot)
        val window = ViewerWindow(queue.revision, previous, current, next)
        _window.value = window
        syncWindowResources(window)
        projectCurrent(request, clearRecord = true)
        loadMetadata(current)
        previous?.let(::loadMetadata)
        next?.let(::loadMetadata)
        loadRecord(request)
    }

    private fun projectCurrent(request: MediaRequestKey? = gate.current, clearRecord: Boolean = false) {
        val current = _window.value?.current ?: return
        val status = when {
            current.metadata == MetadataState.Failed || current.decode == DecodeState.Failed -> ImageLoadStatus.FAILED
            current.decode == DecodeState.Ready -> ImageLoadStatus.READY
            else -> ImageLoadStatus.LOADING
        }
        val hasThumbnail = thumbnails[current.key]?.state == ThumbnailState.Ready
        _uiState.update {
            it.copy(
                currentImage = current.entity,
                playbackRecord = if (clearRecord) null else it.playbackRecord,
                loadRequest = request?.let { key -> ImageLoadRequest(key.mediaId, key.generation) },
                loadStatus = status,
                hasThumbnail = hasThumbnail,
            )
        }
    }

    private fun updateSlot(key: ImageSlotKey, change: (ImageSlot) -> ImageSlot): Boolean {
        val old = _window.value ?: return false
        val updated = when (key) {
            old.current.key -> old.copy(current = change(old.current))
            old.previous?.key -> old.copy(previous = change(requireNotNull(old.previous)))
            old.next?.key -> old.copy(next = change(requireNotNull(old.next)))
            else -> return false
        }
        _window.value = updated
        if (updated.current.key == key) projectCurrent()
        return true
    }

    private fun loadMetadata(slot: ImageSlot) {
        if (metadataJobs[slot.key]?.isActive == true) return
        val job = viewModelScope.launch {
            try {
                val image = videoRepository.getById(slot.key.imageId)
                updateSlot(slot.key) {
                    if (image == null) it.copy(metadata = MetadataState.Failed, decode = DecodeState.Failed)
                    else it.copy(entity = image, metadata = MetadataState.Ready)
                }
                maybeMarkCompleted()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load image: ${safeErrorDetail(e)}")
                updateSlot(slot.key) { it.copy(metadata = MetadataState.Failed, decode = DecodeState.Failed) }
            }
        }
        metadataJobs[slot.key] = job
        job.invokeOnCompletion {
            if (metadataJobs[slot.key] === job) metadataJobs.remove(slot.key)
        }
    }

    private fun loadRecord(request: MediaRequestKey) {
        val ticket = actionGuard.nextRefresh(request.mediaId, request.generation)
        viewModelScope.launch {
            refreshPlaybackRecord(ticket)
        }
    }

    internal fun beginDecode(
        slot: ImageSlotKey,
        widthPx: Int,
        heightPx: Int,
        kind: ImageRequestKind,
    ): ViewerDecodeKey? {
        val image = _window.value?.allSlots()?.firstOrNull { it.key == slot } ?: return null
        val old = if (kind == ImageRequestKind.Full) {
            image.decodeKey?.takeIf { it.widthPx == widthPx && it.heightPx == heightPx }
        } else {
            thumbnails[slot]?.takeIf {
                it.state != ThumbnailState.Failed &&
                    it.key.widthPx == widthPx &&
                    it.key.heightPx == heightPx
            }?.key
        }
        if (old != null) return old
        val key = ViewerDecodeKey(slot, ++decodeRevision, widthPx, heightPx, kind)
        if (kind == ImageRequestKind.Thumbnail) {
            thumbnails[slot] = ThumbnailEntry(key, ThumbnailState.Loading)
            if (_window.value?.current?.key == slot) projectCurrent()
        } else {
            updateSlot(slot) { it.copy(decodeKey = key, decode = DecodeState.Loading, intrinsic = null) }
        }
        return key
    }

    internal fun completeDecode(key: ViewerDecodeKey, success: Boolean, intrinsic: GestureSize?): Boolean {
        val slot = _window.value?.allSlots()?.firstOrNull { it.key == key.slot }
        return when {
            slot == null -> false
            key.kind == ImageRequestKind.Thumbnail -> completeThumbnailDecode(key, success)
            else -> completeFullDecode(slot, key, success, intrinsic)
        }
    }

    private fun completeThumbnailDecode(key: ViewerDecodeKey, success: Boolean): Boolean {
        val entry = thumbnails[key.slot]
        if (entry?.key != key || entry.state != ThumbnailState.Loading) return false
        val nextState = if (success) ThumbnailState.Ready else ThumbnailState.Failed
        thumbnails[key.slot] = entry.copy(state = nextState)
        if (_window.value?.current?.key == key.slot) projectCurrent()
        return true
    }

    private fun completeFullDecode(
        slot: ImageSlot,
        key: ViewerDecodeKey,
        success: Boolean,
        intrinsic: GestureSize?,
    ): Boolean {
        if (slot.decodeKey != key || slot.decode != DecodeState.Loading) return false
        updateSlot(key.slot) {
            it.copy(
                decode = if (success) DecodeState.Ready else DecodeState.Failed,
                intrinsic = if (success) intrinsic else null,
            )
        }
        maybeMarkCompleted()
        return true
    }

    private fun maybeMarkCompleted() {
        val current = _window.value?.current ?: return
        if (!completedVisit && current.metadata == MetadataState.Ready && current.decode == DecodeState.Ready) {
            completedVisit = true
            markCompleted(current.key.imageId)
        }
    }

    fun completeImageLoad(request: ImageLoadRequest, success: Boolean) {
        if (_uiState.value.loadRequest != request) return
        val slot = _window.value?.current ?: return
        if (slot.decode == DecodeState.Failed || slot.decode == DecodeState.Ready) return
        val key = slot.decodeKey ?: beginDecode(slot.key, 0, 0, ImageRequestKind.Full) ?: return
        completeDecode(key, success, null)
    }

    fun retryImage() {
        if (_uiState.value.loadStatus == ImageLoadStatus.FAILED) {
            _window.value?.current?.key?.imageId?.let(::loadImage)
        }
    }

    internal fun commitTurn(transition: PageTransition): Boolean {
        val old = _window.value ?: return false
        val target = old.slot(transition.direction) ?: return false
        val queueDirection = if (transition.direction == PageDirection.Next) {
            QueueDirection.Next
        } else {
            QueueDirection.Previous
        }
        val valid = transition.queueRevision == old.revision &&
            old.current.key == transition.source &&
            target.key == transition.target &&
            queue.isAdjacent(old.current.key.imageId, target.key.imageId, queueDirection)
        if (!valid) return false
        val neighbors = queue.neighbors(target.key.imageId)
        val previous = neighbors.previousId?.let { id -> reuseOrCreateSlot(id, old) }
        val next = neighbors.nextId?.let { id -> reuseOrCreateSlot(id, old) }
        val newWindow = ViewerWindow(old.revision, previous, target, next)
        _window.value = newWindow
        syncWindowResources(newWindow)
        val request = gate.begin(target.key.imageId)
        completedVisit = false
        projectCurrent(request, clearRecord = true)
        maybeMarkCompleted()
        previous?.takeIf { it.metadata == MetadataState.Loading }?.let(::loadMetadata)
        next?.takeIf { it.metadata == MetadataState.Loading }?.let(::loadMetadata)
        loadRecord(request)
        return true
    }

    fun getPrevImageId(): Long? =
        _window.value?.current?.key?.imageId?.let { queue.adjacent(it, QueueDirection.Previous) }
    fun getNextImageId(): Long? = _window.value?.current?.key?.imageId?.let { queue.adjacent(it, QueueDirection.Next) }

    fun currentExitMediaId(fallbackId: Long): Long =
        uiState.value.loadRequest?.imageId ?: uiState.value.currentImage?.id ?: fallbackId

    fun currentExitMediaItem(): VideoItemEntity? {
        val image = uiState.value.currentImage ?: return null
        val activeId = uiState.value.loadRequest?.imageId ?: image.id
        return image.takeIf { it.id == activeId }
    }

    /** Returns whether the toggle for the captured image was accepted. */
    fun toggleTrashed(onSuccess: (Long) -> Unit = {}): Boolean {
        val request = gate.current ?: return false
        val imageId = request.mediaId
        if (_uiState.value.currentImage?.id != imageId || !actionGuard.tryBegin(imageId)) return false
        val generation = request.generation
        viewModelScope.launch {
            try {
                coroutineScope {
                    playbackUndo.performTrashToggleNoGuard(imageId, this, errors.legacyFlow) {
                        val ticket = actionGuard.nextRefresh(imageId, generation)
                        viewModelScope.launch { refreshPlaybackRecord(ticket) }
                        onSuccess(imageId)
                    }
                }
            } finally {
                actionGuard.finish(imageId)
            }
        }
        return true
    }

    private suspend fun refreshPlaybackRecord(ticket: RefreshTicket) {
        try {
            val record = playbackRepository.getByVideoId(ticket.mediaId)
            if (_window.value?.current?.key?.imageId == ticket.mediaId &&
                gate.current?.generation == ticket.loadGeneration && actionGuard.isLatest(ticket)
            ) {
                _uiState.update { it.copy(playbackRecord = record) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to refresh playback record after trash operation: ${safeErrorDetail(e)}")
        } finally {
            actionGuard.retire(ticket)
        }
    }

    /** Undo the pending delete and refresh its record only after a successful undo. */
    suspend fun undoDelete(expectedId: Long? = null): UndoResult {
        val targetId = expectedId ?: _window.value?.current?.key?.imageId
        val capturedGeneration = gate.current?.generation
        val result = playbackUndo.undo(expectedId)
        if (result == UndoResult.Success && isCapturedVisitCurrent(targetId, capturedGeneration)) {
            refreshPlaybackRecord(actionGuard.nextRefresh(requireNotNull(targetId), requireNotNull(capturedGeneration)))
        }
        return result
    }

    private fun isCapturedVisitCurrent(targetId: Long?, capturedGeneration: Long?): Boolean {
        if (targetId == null || capturedGeneration == null) return false
        return _window.value?.current?.key?.imageId == targetId &&
            gate.current?.generation == capturedGeneration
    }

    fun toggleControls() {
        _uiState.update { it.copy(controlsVisible = !it.controlsVisible) }
    }

    fun showOverlay(overlay: ImageOverlay) {
        feedback.show(overlay)
    }

    fun hideOverlay() = feedback.clear()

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
                    Log.w(TAG, "Progress save timed out after ${saveTimeoutMs}ms")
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
