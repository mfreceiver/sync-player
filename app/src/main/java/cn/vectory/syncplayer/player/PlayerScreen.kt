package cn.vectory.syncplayer.player

import android.content.Context
import cn.vectory.syncplayer.ui.gesture.CancelReason
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.provider.MediaUris
import cn.vectory.syncplayer.ui.glass.GlassAlertDialog
import androidx.compose.ui.res.stringResource
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.core.content.edit
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import android.net.Uri
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.WeakHashMap

internal enum class MediaSwitchReason {
    EOF,
    MANUAL
}

internal fun determineAutoplayAfterSwitch(
    reason: MediaSwitchReason,
    currentPlayWhenReady: Boolean,
): Boolean = when (reason) {
    MediaSwitchReason.EOF -> true
    MediaSwitchReason.MANUAL -> currentPlayWhenReady
}

internal fun updateAutoplayIntent(toggleToPlaying: Boolean): Boolean = toggleToPlaying

/**
 * Decision helper for system-initiated playWhenReady changes (e.g. audio focus loss,
 * audio becoming noisy / headphone unplug).
 *
 * - When reason is USER_REQUEST: user code controls the autoplay intent via togglePlay()
 *   or media switch handlers; this function returns null (no-op).
 * - When reason is system-initiated (AUDIO_FOCUS_LOSS, AUDIO_BECOMING_NOISY, etc.):
 *   the system paused playback without explicit user action. To honor the baseline
 *   contract that switching while paused remains paused, we adopt the new playWhenReady
 *   value (false) into pendingAutoplay.
 */
internal fun autoplayIntentAfterSystemPauseChange(
    playWhenReady: Boolean,
    reason: Int,
): Boolean? = when (reason) {
    Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST -> null
    else -> playWhenReady
}

internal fun preparePlayerForMedia(
    player: Player,
    mediaUri: Uri,
    restorePosition: Long,
    shouldPlay: Boolean,
) {
    player.setMediaItem(MediaItem.fromUri(mediaUri))
    if (restorePosition > 0L) {
        player.seekTo(restorePosition)
    }
    player.prepare()
    if (shouldPlay) {
        player.play()
    }
}

internal fun resolveSeekSource(isUserSeeking: Boolean, isGestureSeeking: Boolean): SeekSource = when {
    isUserSeeking -> SeekSource.PROGRESS_BAR
    isGestureSeeking -> SeekSource.GESTURE
    else -> SeekSource.NONE
}

@Composable
fun PlayerScreen(
    viewModel: PlayerViewModel,
    videoItemId: Long,
    onExit: () -> Unit,
) {
    PlayerScreen(
        viewModel = viewModel,
        videoItemId = videoItemId,
        onExit = onExit,
        createPlayer = { context ->
            val audioAttributes = androidx.media3.common.AudioAttributes.Builder()
                .setUsage(androidx.media3.common.C.USAGE_MEDIA)
                .setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MOVIE)
                .build()
            ExoPlayer.Builder(context.applicationContext)
                .setAudioAttributes(audioAttributes, true)
                .setHandleAudioBecomingNoisy(true)
                .build()
        },
    )
}

/**
 * [createPlayer] is invoked exactly once, inside the keyless `remember` of this composition,
 * so the rest of the screen's wiring can be pinned against a player the caller supplies.
 */
@Composable
internal fun PlayerScreen(
    viewModel: PlayerViewModel,
    videoItemId: Long,
    onExit: () -> Unit,
    createPlayer: (Context) -> ExoPlayer,
) {
    val context = LocalContext.current
    val activity = context as? android.app.Activity ?: return
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    // Collect only the low-frequency boolean at screen root so drag ticks on targetMs
    // stay scoped to the progress area instead of recomposing the
    // whole PlayerScreen body.
    val isGestureSeeking by remember(viewModel) {
        viewModel.gestureSeekState.map { it.isSeeking }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = false)
    val overlayState by viewModel.overlayState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val pendingUndoTriggerState = remember { mutableIntStateOf(0) }
    var pendingUndoTrigger by pendingUndoTriggerState
    // The video id captured at toggle time, used as expectedId for the undo Snackbar so a
    // stale Snackbar (from an earlier video) never undoes a newer toggle.
    val pendingUndoIdState = remember { mutableStateOf<Long?>(null) }
    var pendingUndoId by pendingUndoIdState
    // NOTE: currentPosition (200 ms high-frequency flow) is intentionally NOT
    // subscribed here. The only top-level consumer used to be `seekDisplayProgress`,
    // The narrow Aurora progress components subscribe on their own so
    // polling-driven recomposition stays scoped to them and does not invalidate
    // the whole PlayerScreen body. (AGENTS.md · State Splitting.)

    val isExitingState = remember { mutableStateOf(false) }
    var isExiting by isExitingState
    val currentMediaIdState = remember { mutableStateOf<Long?>(null) }
    val currentMediaId by currentMediaIdState
    val pendingAutoplayState = rememberSaveable { mutableStateOf(true) }
    var pendingAutoplay by pendingAutoplayState
    // Shared handle for the extracted effects; it only references the states above.
    val engineSession = remember { PlayerEngineSession() }
    val session = PlayerSessionState(
        currentMediaId = currentMediaIdState,
        pendingAutoplay = pendingAutoplayState,
        isExiting = isExitingState,
        engineSession = engineSession,
    )

    val window = activity.window
    val exoPlayer = remember { createPlayer(context) }
    val gestureView = remember {
        GesturePlayerView(context).apply {
            getPlayerView().player = exoPlayer
        }
    }
    val seekCommitListener = remember(viewModel, exoPlayer) { SeekCommitListener(viewModel) }

    val togglePlay = {
        val willPlay = !exoPlayer.isPlaying
        pendingAutoplay = updateAutoplayIntent(willPlay)
        if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
    }

    PlayerWindowEffect(
        activity = activity,
        window = window,
        viewModel = viewModel,
        exoPlayer = exoPlayer,
        gestureView = gestureView,
        currentMediaId = { currentMediaId },
        engineSession = engineSession,
    )

    PlayerMediaLoadEffects(
        viewModel = viewModel,
        exoPlayer = exoPlayer,
        videoItemId = videoItemId,
        videoItem = uiState.videoItem,
        canPrepare = !uiState.isLoadingVideo && uiState.loadFailure == null,
        onBeforePrepare = {
            gestureView.cancelActiveGesture(CancelReason.MediaChanged)
            seekCommitListener.resetForMedia(uiState.videoItem?.id?.let(MediaUris::mediaUri))
        },
        inForeground = {
            val activityLifecycle = (activity as? ComponentActivity)?.lifecycle
            activityLifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) != false
        },
        session = session,
    )

    val orientationPreference by viewModel.orientationPreference.collectAsStateWithLifecycle()
    PlayerOrientationEffect(
        activity = activity,
        viewModel = viewModel,
        isFullscreen = uiState.isFullscreen,
        videoItem = uiState.videoItem,
        orientationPreference = orientationPreference,
    )

    PlayerParameterEffects(
        exoPlayer = exoPlayer,
        gainDb = uiState.currentGainDb,
        playbackSpeed = uiState.playbackSpeed,
        isLongPressing = uiState.isLongPressing,
    )

    val currentOnExit by rememberUpdatedState(onExit)

    // BUG-019: consume the structured exhaustion terminal — exit exactly like normal EOF.
    LaunchedEffect(uiState.queueExhausted) {
        // key 用组合值触发 relaunch；判断体再核对 VM 当前终态（StateFlow 现值）——
        // 防止读取"已被新请求成功加载清除 flag"的旧 composition 值而误退出。
        if (viewModel.uiState.value.queueExhausted && !isExiting) {
            isExiting = true
            currentOnExit()
        }
    }

    val playerListener = remember {
        createPlayerListener(
            deps = PlayerEngineDeps(
                exoPlayer = exoPlayer,
                viewModel = viewModel,
                gestureView = gestureView,
                seekCommitListener = seekCommitListener,
                session = session,
            ),
            callbacks = PlayerEngineCallbacks(onExit = { currentOnExit() }),
        )
    }

    PlayerEngineEffect(
        exoPlayer = exoPlayer,
        seekCommitListener = seekCommitListener,
        playerListener = playerListener,
    )

    PlayerProgressPollEffect(
        isPlaying = uiState.isPlaying,
        isGestureSeeking = isGestureSeeking,
        exoPlayer = exoPlayer,
        gestureView = gestureView,
        viewModel = viewModel,
        currentMediaId = { currentMediaId },
    )

    val lifecycleOwner = activity as? ComponentActivity
    if (lifecycleOwner != null) {
        PlayerStopObserver(
            lifecycle = lifecycleOwner.lifecycle,
            exoPlayer = exoPlayer,
            viewModel = viewModel,
            session = session,
            gestureView = gestureView,
        )
    }

    fun doExit() {
        if (isExiting) return
        isExiting = true
        gestureView.cancelActiveGesture(CancelReason.Exiting)
        engineSession.invalidate()
        // saveProgress is intentionally NOT called here: navigating away
        // disposes this composition, and the DisposableEffect(Unit).onDispose
        // above is the more reliable save path. Calling from both sites used
        // to double-write progress on back-press (doExit ran first, then
        // onDispose ran again as the composition left).
        gestureView.getPlayerView().player = null
        exoPlayer.pause()
        onExit()
    }

    // The single manual-switch path (previous/next buttons and double-tap zones). Statement
    // order is part of the contract: the play state is read BEFORE pause() so the intent
    // carries "was playing" into the next item's autoplay decision. The 500 ms auto-switch
    // guard stays with the gesture NEXT caller, which is the only place that debounces.
    fun switchToVideo(targetId: Long, overlay: PlayerOverlay) {
        gestureView.interactionEnabled = false
        gestureView.cancelActiveGesture(CancelReason.MediaChanged)
        viewModel.showOverlay(overlay)
        currentMediaId?.let { mediaId ->
            viewModel.saveProgress(
                exoPlayer.currentPosition.coerceAtLeast(0), exoPlayer.duration.coerceAtLeast(0), videoId = mediaId,
            )
        }
        pendingAutoplay = determineAutoplayAfterSwitch(MediaSwitchReason.MANUAL, exoPlayer.playWhenReady || pendingAutoplay)
        exoPlayer.pause()
        viewModel.loadVideo(targetId)
    }

    val uiStateRef = rememberUpdatedState(uiState)
    val rippleEventState = remember { mutableStateOf<RippleEvent?>(null) }
    val rippleEvent by rippleEventState

    val gestureListener = remember {
        createGestureListener(
            deps = GestureBindingDeps(
                context = context,
                window = window,
                exoPlayer = exoPlayer,
                viewModel = viewModel,
                gestureView = gestureView,
                uiState = uiStateRef,
                rippleEvent = rippleEventState,
                pendingUndoId = pendingUndoIdState,
                pendingUndoTrigger = pendingUndoTriggerState,
            ),
            actions = PlayerActions(
                togglePlay = { togglePlay() },
                switchToVideo = ::switchToVideo,
                doExit = ::doExit,
            ),
        )
    }

    GestureBindingEffect(
        gestureView = gestureView,
        gestureListener = gestureListener,
        viewModel = viewModel,
        exoPlayer = exoPlayer,
    )

    var speedMenu by remember { mutableStateOf(false) }
    var showSettingsPopup by remember { mutableStateOf(false) }
    val guidePreferences = remember(context) { context.getSharedPreferences("player_guide", Context.MODE_PRIVATE) }
    var showGestureGuide by remember { mutableStateOf(!guidePreferences.getBoolean("read", false)) }
    if (showGestureGuide) {
        val dismissGuide = {
            guidePreferences.edit { putBoolean("read", true) }
            showGestureGuide = false
        }
        GlassAlertDialog(
            onDismissRequest = dismissGuide,
            title = { Text(stringResource(R.string.player_gesture_guide_title)) },
            text = { Text(stringResource(R.string.player_gesture_guide_body)) },
            confirmButton = {
                TextButton(onClick = dismissGuide) { Text(stringResource(R.string.player_gesture_guide_close)) }
            },
        )
    }
    val seekSource = resolveSeekSource(
        isUserSeeking = uiState.isUserSeeking,
        isGestureSeeking = isGestureSeeking,
    )
    val chromeVisibility = resolveAuroraChromeVisibility(
        showControls = uiState.showControls,
        seekSource = seekSource,
    )
    PlayerSettingsPopupGuard(
        showSettingsPopup = showSettingsPopup,
        showControls = uiState.showControls,
        videoId = uiState.videoItem?.id,
        onDismiss = { showSettingsPopup = false },
    )

    BackHandler { doExit() }

    PlayerUndoSnackbarEffect(
        pendingUndoTrigger = pendingUndoTrigger,
        pendingUndoId = pendingUndoId,
        snackbarHostState = snackbarHostState,
        onUndo = { expectedId -> viewModel.undoDelete(expectedId = expectedId) },
    )

    PlayerErrorSnackbarEffect(
        error = uiState.error,
        snackbarHostState = snackbarHostState,
        clearError = { expectedSeq -> viewModel.clearError(expectedSeq) },
    )

    LaunchedEffect(uiState.showControls, uiState.videoItem?.id) { speedMenu = false }
    val queue by viewModel.allVideoIds.collectAsStateWithLifecycle()
    val index = remember(queue, uiState.videoItem?.id) { queue.indexOf(uiState.videoItem?.id) }
    val idleModifier = Modifier.playerIdleControls(
        state = uiState,
        blocked = showSettingsPopup || showGestureGuide || speedMenu || seekSource != SeekSource.NONE,
        onTimeout = viewModel::hideIdleControls,
    )
    val canInteractWithGesture = !uiState.isLoadingVideo &&
        uiState.loadFailure == null &&
        uiState.videoItem != null &&
        currentMediaId == uiState.videoItem?.id
    var topBarHeightPx by remember { mutableIntStateOf(0) }
    var bottomChromeHeightPx by remember { mutableIntStateOf(0) }
    val showBottomChrome = chromeVisibility.showProgressZone || chromeVisibility.showControlRow
    LaunchedEffect(chromeVisibility.showControlRow) {
        if (!chromeVisibility.showControlRow) topBarHeightPx = 0
    }
    LaunchedEffect(showBottomChrome) {
        if (!showBottomChrome) bottomChromeHeightPx = 0
    }
    SideEffect {
        gestureView.interactionEnabled = canInteractWithGesture
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .then(idleModifier)
            .background(Color.Black)
    ) {
        AndroidView(
            factory = { gestureView },
            modifier = Modifier.fillMaxSize()
        )

        PlayerTopChrome(
            fileName = uiState.videoItem?.fileName?.substringBeforeLast(".") ?: "",
            visible = chromeVisibility.showControlRow,
            onExit = ::doExit,
            onHeightChanged = { topBarHeightPx = it },
        )

        CompositionLocalProvider(LocalCancelScreenGesture provides {
            gestureView.cancelActiveGesture(CancelReason.Superseded)
        }) {
            PlayerBottomChrome(
                chromeVisibility = chromeVisibility,
                durationMs = uiState.duration,
                isPlaying = uiState.isPlaying,
                onOpenSettings = { showSettingsPopup = true },
                onBack10 = { seekBy(viewModel, exoPlayer, -10_000L) },
                onForward10 = { seekBy(viewModel, exoPlayer, 10_000L) },
                onRotate = viewModel::toggleFullscreen,
                speedMenu = speedMenu,
                onSpeedMenu = { speedMenu = it },
                onPreviousVideo = if (index <= 0) null else { ->
                    val prevId = viewModel.getPrevVideoId()
                    if (prevId != null) {
                        switchToVideo(prevId, PlayerOverlay.Previous)
                    } else {
                        viewModel.showOverlay(PlayerOverlay.NoPrevious)
                    }
                },
                onNextVideo = if (index !in 0 until queue.lastIndex) null else { ->
                    val nextId = viewModel.getNextVideoId()
                    if (nextId != null) {
                        switchToVideo(nextId, PlayerOverlay.Next)
                    } else {
                        viewModel.showOverlay(PlayerOverlay.NoNext)
                    }
                },
                onTogglePlay = togglePlay,
                onSeekBy = { seekBy(viewModel, exoPlayer, it) },
                viewModel = viewModel,
                exoPlayer = exoPlayer,
                onHeightChanged = { bottomChromeHeightPx = it },
            )
        }

        PlayerSettingsModalHost(
            showSettingsPopup = showSettingsPopup,
            isFullscreen = uiState.isFullscreen,
            showControls = uiState.showControls,
            videoId = uiState.videoItem?.id,
            playbackSpeed = uiState.playbackSpeed,
            autoHide = uiState.autoHideControls,
            onAutoHide = viewModel::setAutoHideControls,
            isTrashed = uiState.playbackRecord?.isTrashed == true,
            errorSequence = uiState.error?.seq,
            onDismiss = { showSettingsPopup = false },
            onDirectionChange = { fullscreen ->
                // Close the settings panel explicitly before switching mode/overlay —
                // never rely on indirect state changes to dismiss it.
                showSettingsPopup = false
                viewModel.setFullscreen(fullscreen)
                viewModel.showOverlay(
                    PlayerOverlay.Orientation(
                        if (fullscreen) OrientationMode.FULLSCREEN else OrientationMode.ROTATION
                    )
                )
            },
            onSpeedChange = viewModel::setPlaybackSpeed,
            onToggleTrash = viewModel::toggleTrashed,
            onTrashSucceeded = { completedId ->
                pendingUndoId = completedId
                pendingUndoTrigger++
            },
        )

        PlayerFeedbackLayer(
            overlayState = overlayState,
            rippleEvent = rippleEvent,
            snackbarHostState = snackbarHostState,
            controlsVisible = chromeVisibility.showControlRow,
            topBarHeightPx = topBarHeightPx,
            bottomChromeVisible = showBottomChrome,
            bottomChromeHeightPx = bottomChromeHeightPx,
        )

        uiState.loadFailure?.let { failedId ->
            PlayerErrorOverlay(
                onClose = { doExit() },
                onRetry = { viewModel.retryVideoLoad(failedId) },
            )
        }

        if (uiState.hasPlayerError && uiState.loadFailure == null) {
            PlayerErrorOverlay(
                onClose = { viewModel.clearPlayerError() },
                onRetry = {
                    viewModel.clearPlayerError()
                    val retryId = currentMediaId ?: uiState.videoItem?.id
                    seekCommitListener.resetForMedia(retryId?.let(MediaUris::mediaUri))
                    retryId?.let { session.engineSession.beginPrepare(it) }
                    // Seek back to the last reported position before
                    // re-preparing, otherwise prepare() restarts from
                    // the seek position the player holds in its error
                    // state (often 0 or the failure point) and the
                    // user loses their playback position.
                    val savedPos = viewModel.currentPosition.value.coerceAtLeast(0)
                    if (savedPos > 0) {
                        exoPlayer.seekTo(savedPos)
                    }
                    exoPlayer.prepare()
                },
            )
        }
    }
}

private fun seekBy(viewModel: PlayerViewModel, exoPlayer: ExoPlayer, deltaMs: Long) {
    val durationMs = exoPlayer.duration.coerceAtLeast(0L)
    val state = viewModel.seekPresentation.value
    val anchor = if (state.phase == SeekPhase.Dragging) state.targetMs else exoPlayer.currentPosition
    val targetMs = (anchor + deltaMs).coerceIn(0L, durationMs)
    if (targetMs != anchor) viewModel.showOverlay(PlayerOverlay.Skip(targetMs - anchor))
    val session = viewModel.onProgressScrubStarted(targetMs)
    viewModel.onProgressScrubFinished(targetMs, session)?.let { performPresentedSeek(viewModel, exoPlayer, it) }
}

internal fun performPresentedSeek(viewModel: PlayerViewModel, player: ExoPlayer, targetMs: Long) {
    SeekCommitRouter.seek(viewModel, player, targetMs)
}

/** At most one issued seek and one replaceable latest intent, scoped to a media session.
 *
 * Media3无应用提交ID；应用超时不取消底层已发出事件；固定延时不能证明旧回调结束。
 * 历史来源不确定的通知只能更新实际位置，不能确认新提交。
 * The 100ms quiet window is ONLY scheduling/coalescing, NEVER proof of provenance.
 */
internal class SeekCommitListener(private val viewModel: PlayerViewModel) : Player.Listener {
    private data class Intent(val record: SeekCommitRecord, val player: ExoPlayer)
    private data class Flight(
        val intent: Intent,
        val mediaUri: Uri?,
        var sawSeek: Boolean = false,
        var confirmed: Boolean = false,
    )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var inFlight: Flight? = null
    private var pending: Intent? = null
    private var quietJob: Job? = null
    private var deadlineJob: Job? = null
    /** Sticky until resetForMedia or a fresh listener for a rebuilt player. */
    internal var provenanceUncertain = false
        private set
    private var lastMediaUri: Uri? = null
    /** A confirmed SEEK can still have an adjustment; never accept an adjustment
     * as the *first* identifying event of its successor. Not cleared by time. */
    private var predecessorAdjustmentPossible = false
    /** Structural bound independent of how many times the user scrubs. */
    internal val activeRecordCount: Int get() = (if (inFlight != null) 1 else 0) + (if (pending != null) 1 else 0)

    fun seek(player: ExoPlayer, targetMs: Long) {
        val record = viewModel.pendingSeekCommit ?: return
        if (record.targetMs != targetMs) return
        val intent = Intent(record, player)
        if (inFlight != null) {
            if (inFlight?.intent?.record == record) return
            // VM has replaced old Settling with its newest target. An unconfirmed
            // issued flight keeps its OWN deadline; replacing the pending slot
            // cannot postpone that deadline or create another issued seek.
            if (inFlight?.confirmed == false) provenanceUncertain = true
            pending = intent
            if (inFlight?.confirmed == true && !provenanceUncertain) scheduleQuietDrain()
            return
        }
        issue(intent)
    }

    private fun issue(intent: Intent) {
        val (record, player) = intent
        if (viewModel.pendingSeekCommit != record) return
        // Strict pre-submit no-op: no seekTo call, no in-flight event ownership.
        val before = player.currentPosition
        if (before == record.targetMs) {
            viewModel.acknowledgeSeek(record, before)
            return
        }
        val uri = player.currentMediaItem?.localConfiguration?.uri
        if (uri != null) lastMediaUri = uri
        val flight = Flight(intent, uri)
        inFlight = flight
        // Independent issuance deadline, even when the VM commitId changes while
        // another gesture overwrites the pending slot.
        deadlineJob = scope.launch {
            delay(2_000L)
            expire(flight)
        }
        try {
            player.seekTo(record.targetMs)
        } catch (e: RuntimeException) {
            terminate(player.currentPosition)
            throw e
        }
    }

    private fun expire(flight: Flight) {
        if (inFlight !== flight) return
        // Missing a confirmable callback permanently poisons attribution for
        // THIS media session. A later SEEK may be a late event from this flight.
        if (!flight.confirmed) provenanceUncertain = true
        retire(flight, flight.intent.player.currentPosition)
    }

    private fun retire(flight: Flight, actualPositionMs: Long) {
        if (inFlight !== flight) return
        quietJob?.cancel()
        quietJob = null
        deadlineJob?.cancel()
        deadlineJob = null
        predecessorAdjustmentPossible = predecessorAdjustmentPossible || flight.confirmed
        if (!flight.confirmed) provenanceUncertain = true
        inFlight = null
        // If this remains the VM's current record, its actual deadline concludes
        // Settling with the real player head, without fabricating an ACK.
        viewModel.terminateSeek(flight.intent.record, actualPositionMs)
        val next = pending
        pending = null
        if (next != null) issue(next)
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (reason != Player.DISCONTINUITY_REASON_SEEK && reason != Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) return
        val flight = inFlight
        if (flight == null || (flight.mediaUri != null && flight.mediaUri != newPosition.mediaItem?.localConfiguration?.uri)) {
            viewModel.observeSeekPosition(newPosition.positionMs)
            return
        }
        if (provenanceUncertain) {
            viewModel.observeSeekPosition(newPosition.positionMs)
            // Do not retire on a seemingly relevant event. This flight ends at
            // ITS issuance deadline; callback timing is not attribution evidence.
            return
        }
        if (reason == Player.DISCONTINUITY_REASON_SEEK) {
            if (!flight.sawSeek) {
                flight.sawSeek = true
                flight.confirmed = true
                if (viewModel.pendingSeekCommit == flight.intent.record) {
                    viewModel.acknowledgeSeek(flight.intent.record, newPosition.positionMs)
                } else viewModel.observeSeekPosition(newPosition.positionMs)
            } else viewModel.observeSeekPosition(newPosition.positionMs)
            scheduleQuietDrain()
        } else {
            // The first adjustment of the first clean flight can confirm it.
            // Once a predecessor could still adjust, this event is ambiguous.
            val attributable = !flight.sawSeek && !predecessorAdjustmentPossible
            if (attributable) {
                flight.confirmed = true
                if (viewModel.pendingSeekCommit == flight.intent.record) {
                    viewModel.acknowledgeSeek(flight.intent.record, newPosition.positionMs)
                } else viewModel.observeSeekPosition(newPosition.positionMs)
                scheduleQuietDrain()
            } else {
                viewModel.observeSeekPosition(newPosition.positionMs)
                if (flight.sawSeek) scheduleQuietDrain()
            }
        }
    }

    private fun scheduleQuietDrain() {
        quietJob?.cancel()
        quietJob = scope.launch {
            delay(100L)
            val old = inFlight ?: return@launch
            // Scheduling only. No elapsed duration proves that a late Media3
            // callback cannot still arrive after the new intent is issued.
            if (old.confirmed && !provenanceUncertain) retire(old, old.intent.player.currentPosition)
        }
    }

    fun terminate(actualPositionMs: Long) {
        quietJob?.cancel()
        quietJob = null
        deadlineJob?.cancel()
        deadlineJob = null
        val old = inFlight
        if (old != null && !old.confirmed) provenanceUncertain = true
        if (old?.confirmed == true) predecessorAdjustmentPossible = true
        inFlight = null
        pending = null
        viewModel.pendingSeekCommit?.let { viewModel.terminateSeek(it, actualPositionMs) }
    }

    fun resetForMedia(nextMediaUri: Uri? = null) {
        val sameUri = nextMediaUri != null && lastMediaUri != null && nextMediaUri == lastMediaUri
        val keepUncertain = sameUri && (provenanceUncertain || inFlight?.confirmed == false)
        val keepPredecessor = sameUri && (predecessorAdjustmentPossible || inFlight?.confirmed == true)
        terminate(0L)
        provenanceUncertain = keepUncertain
        predecessorAdjustmentPossible = keepPredecessor
        if (nextMediaUri != null) lastMediaUri = nextMediaUri
    }

    fun close() { terminate(0L); scope.cancel() }
}

internal object SeekCommitRouter {
    private val listeners = WeakHashMap<ExoPlayer, SeekCommitListener>()
    fun register(player: ExoPlayer, listener: SeekCommitListener) { listeners[player] = listener }
    fun unregister(player: ExoPlayer) { listeners.remove(player) }
    fun seek(viewModel: PlayerViewModel, player: ExoPlayer, targetMs: Long) {
        val listener = listeners[player]
        if (listener != null) {
            listener.seek(player, targetMs)
        } else {
            // Isolated progress Composable tests have no PlayerScreen listener.
            // Do not allocate a detached coroutine scope for each invocation.
            val record = viewModel.pendingSeekCommit ?: return
            if (record.targetMs != targetMs) return
            if (player.currentPosition == targetMs) viewModel.acknowledgeSeek(record, player.currentPosition)
            else try { player.seekTo(targetMs) } catch (e: RuntimeException) {
                viewModel.terminateSeek(record, player.currentPosition)
                throw e
            }
        }
    }
}
