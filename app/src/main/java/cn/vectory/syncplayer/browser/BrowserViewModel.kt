package cn.vectory.syncplayer.browser

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.syncplayer.data.model.BrowseItem
import cn.vectory.syncplayer.data.model.FolderStats
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.data.repository.SyncSourceRepository
import cn.vectory.syncplayer.data.repository.UserPreferencesRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.sync.syncErrorMessage
import cn.vectory.syncplayer.ui.state.ErrorEvent
import cn.vectory.syncplayer.ui.state.RetryableSubscription
import cn.vectory.syncplayer.ui.state.SubscriptionState
import cn.vectory.syncplayer.ui.components.DirectoryNode
import cn.vectory.syncplayer.playback.actions.UndoResult
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.*
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Browser screen ViewModel.
 *
 * Since the remediation plan Task 8 extraction, the content pipeline (folder / filter /
 * sort / star / view state, the browseItems Flow chain, preference hydration and
 * persistence) lives in [BrowserContentCoordinator], constructed here with this
 * ViewModel's [viewModelScope] so sharing and cancellation semantics are identical to
 * the previous inline implementation. Every public StateFlow and method below keeps its
 * same UI contract. Failed content subscriptions restart in a fresh child scope on retry.
 *
 * The ViewModel retains what is genuinely view-model concerns: the transient [_error]
 * channel written by file-operation callbacks, the scroll-position cache, onboarding
 * state, and the undo / context-menu operations.
 */
@HiltViewModel
class BrowserViewModel @Inject constructor(
    private val videoRepository: VideoRepository,
    private val playbackRepository: PlaybackRepository,
    private val syncRelationRepository: SyncRelationRepository,
    private val syncSourceRepository: SyncSourceRepository,
    private val userPrefs: UserPreferencesRepository,
    private val fileOps: FileOperationsUseCase,
    private val undoDeleteUseCase: UndoDeleteUseCase,
    private val savedStateHandle: SavedStateHandle,
    @ApplicationContext private val context: Context,
    @DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel(), FileContextMenuActions, FolderContextMenuActions {

    enum class SortMode { FILENAME_ASC, FILENAME_DESC, DURATION_ASC, DURATION_DESC, FILE_SIZE_ASC, FILE_SIZE_DESC }
    enum class BrowseFilter { ALL, MEDIA_ONLY, UNWATCHED, IN_PROGRESS, COMPLETED, TRASHED }
    enum class ViewMode { LIST, COMPACT_LIST, GRID, STAGGERED_GRID }
    // Star-based filtering for videos
    enum class StarFilterMode { OFF, EQ, GT, LT }
    // Browse mode controls how items are presented
    enum class BrowseMode { DIRECTORY, FILE }

    private val _contentSubscriptionFailed = MutableStateFlow(false)
    internal val contentSubscriptionFailed = _contentSubscriptionFailed.asStateFlow()
    private var contentJob = SupervisorJob(viewModelScope.coroutineContext[Job])
    private val coordinators = MutableStateFlow(
        createCoordinator(savedStateHandle.get<String>(CURRENT_FOLDER_KEY).orEmpty())
    )
    private val coordinator get() = coordinators.value

    private fun createCoordinator(folder: String): BrowserContentCoordinator {
        val job = contentJob
        val handler = CoroutineExceptionHandler { _, failure ->
            if (job.isActive && failure is Exception && failure !is CancellationException) {
                _contentSubscriptionFailed.value = true
            } else if (failure !is Exception) {
                throw failure
            }
        }
        return BrowserContentCoordinator(
            videoRepository, playbackRepository, syncRelationRepository, userPrefs,
            CoroutineScope(viewModelScope.coroutineContext + job + handler)
        ).apply { setFolder(folder) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> contentState(
        started: SharingStarted = SharingStarted.Eagerly,
        select: (BrowserContentCoordinator) -> StateFlow<T>,
    ): StateFlow<T> = coordinators.flatMapLatest(select)
        .stateIn(viewModelScope, started, select(coordinator).value)

    val currentFolder = contentState { it.currentFolder }
    val sortMode = contentState { it.sortMode }
    val filter = contentState { it.filter }
    val starFilterMode = contentState { it.starFilterMode }
    val starFilterValue = contentState { it.starFilterValue }
    val browseMode = contentState { it.browseMode }
    val flatTotalCount = contentState { it.flatTotalCount }
    val viewMode = contentState { it.viewMode }
    val gridColumns = contentState { it.gridColumns }
    val browseItemsFolder = contentState { it.browseItemsFolder }
    val browseItemsSortMode = contentState { it.browseItemsSortMode }
    val hiddenByFilterCount = contentState { it.hiddenByFilterCount }
    internal val browseItemsSnapshot = contentState(SharingStarted.WhileSubscribed(replayExpirationMillis = 0)) {
        it.browseItemsSnapshot
    }
    val browseItems = contentState(SharingStarted.WhileSubscribed(replayExpirationMillis = 0)) { it.browseItems }
    val firstRelationId = contentState(SharingStarted.Lazily) { it.firstRelationId }
    val currentRelationId = contentState(SharingStarted.Lazily) { it.currentRelationId }

    // === View-model-owned transient state ===

    private val errorSeq = AtomicLong(0L)
    private val _error = MutableStateFlow<ErrorEvent?>(null)
    val error: StateFlow<ErrorEvent?> = _error.asStateFlow()

    private val _scrollPositions = LinkedHashMap<String, Pair<Int, Int>>()

    private var preLaunchList: BrowserContentCoordinator.BrowseItemsSnapshot? = null

    // Reuse the immutable list for drawing only. The live pipeline still stops off-screen.
    internal fun displaySnapshot(live: BrowserContentCoordinator.BrowseItemsSnapshot) =
        if (live.ready) live else preLaunchList ?: live

    // Anti-flicker: the last actionable rows stay drawable while the next snapshot for the same
    // folder/mode is still loading (filter debounce, resume, return from another destination).
    private val listRetention = BrowseListRetention()

    /** Called by the screen with the snapshot it just showed as actionable content. */
    internal fun recordDisplayedSnapshot(snapshot: BrowserContentCoordinator.BrowseItemsSnapshot) {
        listRetention.record(snapshot)
    }

    /** Rows of the last actionable list for [folder] in [browseMode], or `null` when there is none. */
    internal fun retainedListItems(folder: String, browseMode: BrowseMode): List<BrowseItem>? =
        listRetention.retainedItems(folder, browseMode)

    private var preLaunchMediaSnapshot: Map<Long, BrowseItem> = emptyMap()

    init {
        // Scroll offsets survive process death along with the restored in-screen folder.
        savedStateHandle.get<java.util.HashMap<String, IntArray>>(SCROLL_POS_KEY)
            ?.entries?.toList()?.takeLast(SCROLL_POSITION_LIMIT)?.forEach { (k, v) ->
                if (v.size >= 2) _scrollPositions[k] = v[0] to v[1]
            }
    }

    private val currentBrowseItems: List<BrowseItem>
        get() = coordinator.browseItemsSnapshot.value.items

    internal fun acceptsInteraction(rendered: BrowserContentCoordinator.BrowseItemsSnapshot): Boolean =
        coordinator.acceptsInteraction(rendered)

    private var launchGeneration = 0L

    internal suspend fun prepareMediaLaunch(
        rendered: BrowserContentCoordinator.BrowseItemsSnapshot,
        video: Boolean,
    ): List<Long>? {
        if (!acceptsInteraction(rendered)) return null
        val generation = ++launchGeneration
        val prepared = withContext(defaultDispatcher) { buildMediaLaunch(rendered.items, video, true) }
        if (generation != launchGeneration || !acceptsInteraction(rendered)) return null
        preLaunchList = rendered
        preLaunchMediaSnapshot = prepared.itemsById
        return prepared.ids
    }

    internal suspend fun captureMediaLaunchSnapshot() {
        val rendered = coordinator.browseItemsSnapshot.value
        val generation = ++launchGeneration
        val prepared = withContext(defaultDispatcher) { buildMediaLaunch(rendered.items, true, true) }
        if (generation == launchGeneration && coordinator.browseItemsSnapshot.value === rendered) {
            preLaunchMediaSnapshot = prepared.itemsById
        }
    }

    fun clearMediaLaunchSnapshot() {
        launchGeneration++
        preLaunchList = null
        preLaunchMediaSnapshot = emptyMap()
    }

    fun resolveReturnFocusIndex(
        items: List<BrowseItem>,
        target: ReturnFocusTarget,
        sortMode: SortMode = coordinator.browseItemsSnapshot.value.sortMode,
    ): Int? =
        resolveReturnTargetIndex(
            currentItems = items,
            target = target,
            sortMode = sortMode,
            preLaunchItem = preLaunchMediaSnapshot[target.mediaId],
        )

    fun saveScrollPosition(folder: String, firstVisibleItemIndex: Int, firstVisibleItemScrollOffset: Int) {
        _scrollPositions.remove(folder)
        _scrollPositions[folder] = Pair(firstVisibleItemIndex, firstVisibleItemScrollOffset)
        while (_scrollPositions.size > SCROLL_POSITION_LIMIT) {
            _scrollPositions.remove(_scrollPositions.keys.first())
        }
        savedStateHandle[SCROLL_POS_KEY] = java.util.LinkedHashMap(
            _scrollPositions.mapValues { intArrayOf(it.value.first, it.value.second) }
        )
    }

    fun getScrollPosition(folder: String): Pair<Int, Int>? = _scrollPositions[folder]

    fun clearScrollPosition(folder: String) {
        _scrollPositions.remove(folder)
        ViewMode.entries.forEach { view ->
            _scrollPositions.remove("${view.name}\u0000$folder")
            BrowseMode.entries.forEach { browse ->
                _scrollPositions.remove("${browse.name}:${view.name}\u0000$folder")
            }
        }
        savedStateHandle[SCROLL_POS_KEY] = java.util.LinkedHashMap(
            _scrollPositions.mapValues { intArrayOf(it.value.first, it.value.second) }
        )
    }

    private val startup = RetryableSubscription(viewModelScope) {
        combine(
            syncSourceRepository.getAllFlow(),
            syncRelationRepository.getAllWithSourceFlow(),
            videoRepository.hasAnyItemsFlow(),
            userPrefs.onboardingDismissed,
        ) { sources, relations, hasMedia, dismissed ->
            BrowserStartupData(
                deriveFirstRunState(sources.isNotEmpty(), relations.isNotEmpty(), hasMedia),
                dismissed,
                !hasMedia,
            )
        }
    }
    internal val startupState = startup.state

    /** Persist the dismissal so the card does not reappear on next launch. */
    fun dismissOnboarding() {
        viewModelScope.launch {
            try {
                userPrefs.setOnboardingDismissed(true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to persist onboarding dismissal", e)
            }
        }
    }

    /** Reset the dismissal flag so the card can be re-shown from a settings entry. */
    fun resetOnboardingDismissed() {
        viewModelScope.launch {
            try {
                userPrefs.setOnboardingDismissed(false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to reset onboarding dismissal", e)
            }
        }
    }

    // === Content setters, delegated to the coordinator (state update + preference persist) ===

    fun setFolder(folder: String) {
        coordinator.setFolder(folder)
        savedStateHandle[CURRENT_FOLDER_KEY] = folder
    }

    fun navigateUp(): Boolean = coordinator.navigateUp().also { moved ->
        if (moved) savedStateHandle[CURRENT_FOLDER_KEY] = coordinator.currentFolder.value
    }

    fun setSortMode(mode: SortMode) = coordinator.setSortMode(mode)

    fun setFilter(filter: BrowseFilter) = coordinator.setFilter(filter)

    fun setViewMode(mode: ViewMode) = coordinator.setViewMode(mode)

    fun setGridColumns(columns: Int) = coordinator.setGridColumns(columns)

    // Star filter controls
    fun setBrowseMode(mode: BrowseMode) = coordinator.setBrowseMode(mode)

    override fun updateStar(videoItemId: Long, star: Int) {
        fileOps.updateStar(videoItemId, star, viewModelScope, ::showError) { coordinator.refresh() }
    }

    override suspend fun getRecursiveFolderStats(folderPath: String): FolderStats =
        fileOps.getRecursiveFolderStats(folderPath)

    suspend fun loadSubFolders(folderPath: String): List<DirectoryNode> = coordinator.loadSubFolders(folderPath)

    override fun markFolderRead(folderPath: String, read: Boolean) {
        fileOps.markFolderRead(folderPath, read, viewModelScope, ::showError) { coordinator.refresh() }
    }

    override fun deleteFolder(path: String) {
        fileOps.deleteFolder(path, coordinator.basePathsSnapshot(), viewModelScope, ::showError) { coordinator.refresh() }
    }

    override fun observeRemovalScope(item: BrowseItem): Flow<RemovalScope> {
        val roots = flow { emitAll(syncRelationRepository.getAllBasePathsFlow()) }
            .map { RemovalRoots.from(it) }
            .catch {
                if (it is CancellationException) throw it
                emit(null)
            }
        return observeRemovalScope(item, roots, videoRepository)
    }

    override suspend fun prepareFolderRemoval(path: String): FolderRemovalSnapshot =
        fileOps.prepareFolderRemoval(path)

    override fun deleteFolder(snapshot: FolderRemovalSnapshot) {
        fileOps.deleteFolder(snapshot, viewModelScope, ::showError) { coordinator.refresh() }
    }

    fun showError(message: String) {
        _error.update { ErrorEvent(message, errorSeq.incrementAndGet()) }
    }

    fun clearError(expectedSeq: Long? = null) {
        // AND-068: a cancelled effect's finally runs after a NEWER error may have
        // replaced this one — only clear the event that was actually displayed.
        _error.update { if (expectedSeq == null || it?.seq == expectedSeq) null else it }
    }

    /**
     * Error-state retry entry: clears the transient error AND forces a real re-query of
     * the current folder.
     *
     * Unlike [setFolder] — a StateFlow assignment that is a no-op when the folder value
     * is unchanged, which made an error retry on the same folder silently do nothing —
     * this bumps the coordinator's refresh trigger, re-running every query tied to the
     * current folder through the existing loading pipeline (same state machine, same
     * guards as any content rebuild). UI wiring only; no destructive action repeats.
     */
    fun refreshCurrentFolder() {
        clearError()
        if (startup.state.value == SubscriptionState.Failed) startup.retry()
        if (_contentSubscriptionFailed.value) {
            val previous = coordinator
            contentJob.cancel()
            contentJob = SupervisorJob(viewModelScope.coroutineContext[Job])
            _contentSubscriptionFailed.value = false
            coordinators.value = createCoordinator(previous.currentFolder.value)
        } else {
            coordinator.refresh()
        }
    }

    override fun toggleTrashed(videoItemId: Long) {
        undoDeleteUseCase.performTrashToggle(videoItemId, coordinator.basePathsSnapshot(), viewModelScope, ::showError)
    }

    /**
     * Trash-toggle with an [onSuccess] callback invoked ONLY after the use-case has performed
     * the toggle and recorded undo state. The caller (BrowserScreen) uses this to defer showing
     * the undo Snackbar until the async toggle actually succeeds — so a failed toggle never
     * produces a misleading "moved to trash" Snackbar. On failure the error lands in [_error].
     */
    fun toggleTrashedWithUndo(
        videoItemId: Long,
        onFailure: () -> Unit = {},
        onSuccess: () -> Unit,
    ) {
        undoDeleteUseCase.performTrashToggle(
            videoItemId,
            coordinator.basePathsSnapshot(),
            viewModelScope,
            onError = {
                showError(it)
                onFailure()
            },
            onSuccess = onSuccess,
        )
    }

    override fun isFileInBaseDir(relativePath: String): Boolean {
        return fileOps.isFileInBaseDir(relativePath, coordinator.basePathsSnapshot())
    }

    override fun deleteFile(videoItemId: Long) {
        deleteFileWithUndo(videoItemId, onSuccess = {})
    }

    /**
     * Deferred hard-delete with an [onSuccess] callback invoked ONLY after the use-case has
     * recorded the pending delete and bumped the refresh trigger. The caller defers the undo
     * Snackbar until then, so a delete that fails before recording state never shows a
     * "deleted" Snackbar.
     */
    fun deleteFileWithUndo(
        videoItemId: Long,
        onSuccess: () -> Unit,
        onFailure: () -> Unit = {}
    ) {
        val item = currentBrowseItems.firstOrNull { !it.isDirectory && it.videoItemId == videoItemId }
        if (item == null) {
            showError(context.getString(R.string.removal_scope_changed))
            onFailure()
            return
        }
        undoDeleteUseCase.performHardDelete(
            videoItemId,
            item.relativePath,
            viewModelScope,
            onError = {
                showError(it)
                onFailure()
            }
        ) {
            coordinator.refresh()
            onSuccess()
        }
    }

    /**
     * Undo the most recent delete operation (trash toggle or deferred hard delete).
     * @param expectedId If provided, only undo if the current pending operation matches this id.
     * Returns the result so the caller can show appropriate feedback.
     */
    suspend fun undoDelete(expectedId: Long? = null): UndoResult = undoDeleteUseCase.undo(expectedId)

    /**
     * Commit the deferred hard delete when the undo snackbar expires without action.
     *
     * If the commit fails, the [UndoResult.Failed] is mapped to a localized message in [_error]
     * (surfaced via the error Snackbar) — a failed commit must never be silently swallowed.
     *
     * @param expectedId If provided, only commit if the current pending operation matches this id.
     * No-op if the last operation was a trash toggle (already applied).
     */
    suspend fun commitDeferredDelete(expectedId: Long? = null): UndoResult {
        val result = undoDeleteUseCase.commitDeferredDelete(expectedId)
        if (result is UndoResult.Failed) {
            showError(removalErrorMessage(result.error, context))
        }
        return result
    }

    /** Whether [id] is an uncertain hard-delete debt that can only be safely drained. */
    fun hasCommittingDelete(id: Long): Boolean = undoDeleteUseCase.hasCommittingDelete(id)

    /** Current pending operation id, including an uncertain hard-delete debt. */
    fun getPendingHardDeleteId(): Long? = undoDeleteUseCase.getPendingHardDeleteId()

    /**
     * Page-leave safety commit: fire-and-forget on the use-case's own safety scope, so a
     * deferred hard delete is never silently lost when the BrowserScreen composition disposes
     * (snackbar cancelled / navigation away) before the snackbar's Dismissed branch ran.
     *
     * [expectedId] scopes the commit to the specific pending delete observed at dispose time,
     * so a stale dispose cannot commit a newer operation.
     */
    fun commitDeferredDeleteSafely(expectedId: Long) {
        undoDeleteUseCase.commitPendingSafely(expectedId)
    }

    override suspend fun buildShareIntent(videoItemId: Long): Intent? =
        fileOps.buildShareIntent(videoItemId)

    override suspend fun buildShareIntent(videoItemIds: List<Long>): Intent? =
        fileOps.buildShareIntent(videoItemIds)

    /**
     * On ViewModel clear (page leave / fragment destroy), commit any pending deferred
     * hard delete so it is never silently lost.
     *
     * NOTE: this MUST NOT launch into [viewModelScope] — by the time `onCleared()` runs,
     * that scope is already cancelled and a launch into it is a silent no-op (the pending
     * hard delete would leak forever). [UndoDeleteUseCase.commitPendingSafely] uses its
     * own owned safety scope + [NonCancellable] so the commit runs regardless.
     */
    override fun onCleared() {
        undoDeleteUseCase.commitPendingSafely()
    }

    companion object {
        private const val TAG = "BrowserViewModel"
        private const val CURRENT_FOLDER_KEY = "browserCurrentFolder"
        private const val SCROLL_POSITION_LIMIT = 100
        private const val SCROLL_POS_KEY = "browserScrollPositions"
    }
}


internal data class BrowserStartupData(
    val firstRun: FirstRunState,
    val onboardingDismissed: Boolean,
    val libraryEmpty: Boolean,
)
