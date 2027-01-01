package cn.vectory.syncplayer.imageviewer

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.material3.SnackbarResult
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.ui.components.showTrashUndoSnackbar
import androidx.compose.ui.platform.LocalContext
import cn.vectory.syncplayer.ui.util.SharePreparation
import cn.vectory.syncplayer.ui.util.launchMediaShare
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import cn.vectory.syncplayer.playback.actions.UndoResult
import cn.vectory.syncplayer.ui.glass.GlassTokens
import cn.vectory.syncplayer.ui.glass.GlassRole
import cn.vectory.syncplayer.ui.glass.glassSurface
import cn.vectory.syncplayer.ui.theme.MotionTokens

/** Top bar: drops in from above and leaves upwards, on the shared control timing. */
private val ImageControlsEnter: EnterTransition = fadeIn(tween(MotionTokens.FastMs)) +
    slideInVertically(tween(MotionTokens.StandardMs, easing = MotionTokens.StandardEasing)) { -it }
private val ImageControlsExit: ExitTransition = fadeOut(tween(MotionTokens.FastMs)) +
    slideOutVertically(tween(MotionTokens.FastMs, easing = MotionTokens.StandardEasing)) { -it }

/** Transient overlays (page flip, trash action): a short scale+fade in, a plain fade out. */
private val ImageOverlayEnter: EnterTransition = fadeIn(tween(MotionTokens.FastMs)) +
    scaleIn(initialScale = 0.92f, animationSpec = tween(MotionTokens.StandardMs, easing = MotionTokens.StandardEasing))
private val ImageOverlayExit: ExitTransition = fadeOut(tween(MotionTokens.FastMs))

@Composable
fun ImageViewerScreen(
    viewModel: ImageViewerViewModel,
    imageItemId: Long,
    onExit: () -> Unit,
) {
    val context = LocalContext.current
    val activity = context as? Activity ?: return
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val imageError by viewModel.imageError.collectAsStateWithLifecycle()
    val viewerWindow by viewModel.window.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val sharePreparation = remember { SharePreparation() }
    val shareGuard = remember { ViewerShareGuard() }
    LaunchedEffect(viewerWindow?.current?.key) {
        shareGuard.invalidate()
        sharePreparation.cancel()
    }
    DisposableEffect(Unit) {
        onDispose {
            shareGuard.invalidate()
            sharePreparation.cancel()
        }
    }
    var pendingUndoTrigger by remember { mutableIntStateOf(0) }
    // The image id captured at toggle time, used as expectedId for the undo Snackbar so a
    // stale Snackbar (from an earlier image) never undoes a newer toggle.
    var pendingUndoId by remember { mutableStateOf<Long?>(null) }

    var isExiting by remember { mutableStateOf(false) }

    val window = activity.window

    DisposableEffect(Unit) {
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.hide(WindowInsetsCompat.Type.systemBars())
        insetsController.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        onDispose {
            val restoreController = WindowCompat.getInsetsController(window, window.decorView)
            restoreController.show(WindowInsetsCompat.Type.systemBars())
            restoreController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
        }
    }

    LaunchedEffect(imageItemId) {
        if (viewModel.uiState.value.loadRequest == null) viewModel.loadImage(imageItemId)
    }

    fun doExit() {
        if (isExiting) return
        isExiting = true
        shareGuard.invalidate()
        sharePreparation.cancel()
        onExit()
    }

    BackHandler { doExit() }

    // Resolve strings outside the suspend context of LaunchedEffect.
    val shareFailedMessage = stringResource(R.string.context_share_failed)
    val undoTrashMessage = stringResource(R.string.undo_trash_message)
    val undoActionLabel = stringResource(R.string.undo_action)
    val undoFailedMessage = stringResource(R.string.undo_failed_message)

    // Show undo snackbar ONLY after the async trash toggle succeeded (the trigger is
    // incremented inside the toggle's onSuccess callback, not at call time). This ensures a
    // failed toggle never produces a misleading "moved to trash" Snackbar.
    // pendingUndoId is the FIXED image id captured at toggle time (returned by the ViewModel
    // callback) and used as expectedId so a stale Snackbar never undoes a newer toggle. If the
    // trigger fired but the id is null (defensive), do nothing rather than call undo with a null
    // expectedId (which would undo a newer unrelated operation).
    LaunchedEffect(pendingUndoTrigger) {
        if (pendingUndoTrigger > 0) {
            val expectedId = pendingUndoId ?: return@LaunchedEffect
            val result = snackbarHostState.showTrashUndoSnackbar(
                message = undoTrashMessage,
                actionLabel = undoActionLabel,
            )
            when (result) {
                SnackbarResult.ActionPerformed -> {
                    // expectedId protection: only undo if this operation is still the current one.
                    val undoResult = viewModel.undoDelete(expectedId = expectedId)
                    if (undoResult is UndoResult.Failed) {
                        snackbarHostState.showSnackbar(undoFailedMessage)
                    }
                }
                SnackbarResult.Dismissed -> {
                    // Trash toggle is already applied; nothing to commit.
                }
            }
        }
    }

    // Surface toggle/delete failures (resolved message already localized by the ViewModel).
    imageError?.let { ev ->
        LaunchedEffect(ev.seq) {
            try {
                snackbarHostState.showSnackbar(ev.message)
            } finally {
                viewModel.clearError(ev.seq)
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        viewerWindow?.let { currentWindow ->
            ZoomableImage(
                window = currentWindow,
                controlsVisible = uiState.controlsVisible,
                onSingleTap = viewModel::toggleControls,
                onTurnCommitted = { transition ->
                    val committed = viewModel.commitTurn(transition)
                    if (committed) {
                        viewModel.showOverlay(
                            if (transition.direction == PageDirection.Next) ImageOverlay.Next else ImageOverlay.Previous
                        )
                    }
                    committed
                },
                onBoundary = { direction ->
                    viewModel.showOverlay(
                        if (direction == PageDirection.Next) ImageOverlay.NoNext else ImageOverlay.NoPrevious
                    )
                },
                onDismiss = { doExit() },
                beginDecode = viewModel::beginDecode,
                completeDecode = viewModel::completeDecode,
                modifier = Modifier.fillMaxSize(),
            )
        }

        if (viewerWindow != null && uiState.loadStatus == ImageLoadStatus.LOADING) {
            CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
        }

        if (uiState.loadStatus == ImageLoadStatus.FAILED) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.align(Alignment.Center).padding(16.dp),
            ) {
                Text(
                    stringResource(R.string.image_viewer_load_failed),
                    color = Color.White,
                    textAlign = TextAlign.Center
                )
                FilledTonalButton(onClick = viewModel::retryImage) {
                    Text(stringResource(R.string.common_retry))
                }
            }
        }

        AnimatedVisibility(
            visible = uiState.controlsVisible,
            modifier = Modifier.align(Alignment.TopCenter),
            enter = ImageControlsEnter,
            exit = ImageControlsExit,
        ) {
            ImageTopBar(
                filename = uiState.currentImage?.fileName?.substringBeforeLast(".") ?: "",
                isTrashed = uiState.playbackRecord?.isTrashed == true,
                onClose = { doExit() },
                sharing = sharePreparation.busy,
                onCancelShare = {
                    shareGuard.invalidate()
                    sharePreparation.cancel()
                },
                onShare = onShare@{
                    if (sharePreparation.busy) return@onShare
                    val slot = viewModel.window.value?.current
                    if (slot?.entity != null && slot.metadata == MetadataState.Ready) {
                        val key = slot.key
                        val token = shareGuard.begin(key)
                        sharePreparation.start(scope, onFailure = {
                            scope.launch {
                                if (shareGuard.isCurrent(token, key) && viewModel.window.value?.current?.key == key) {
                                    snackbarHostState.showSnackbar(shareFailedMessage)
                                }
                            }
                        }) {
                            val intent = viewModel.buildShareIntent(key.imageId)
                            coroutineContext.ensureActive()
                            if (shareGuard.isCurrent(token, key) && viewModel.window.value?.current?.key == key) {
                                launchMediaShare(context, intent)
                            } else {
                                false
                            }
                        }
                    }
                },
                onTrashToggle = {
                    val slot = viewModel.window.value?.current
                    if (slot?.entity != null && slot.metadata == MetadataState.Ready) {
                        viewModel.toggleTrashed { completedId ->
                            pendingUndoId = completedId
                            pendingUndoTrigger++
                        }
                    }
                }
            )
        }

        ImageOverlayHost(uiState.currentOverlay)

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .padding(horizontal = GlassTokens.gutter)
        )
    }
}

@Composable
internal fun ImageTopBar(
    filename: String,
    isTrashed: Boolean,
    onClose: () -> Unit,
    onShare: () -> Unit,
    sharing: Boolean,
    onCancelShare: () -> Unit,
    onTrashToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .padding(top = GlassTokens.gap)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = GlassTokens.gutter)
                // A minimum, not a fixed height: a large-font title grows the island instead of being clipped.
                .heightIn(min = 48.dp)
                .glassSurface(GlassRole.Viewer, GlassTokens.islandRadius)
                .testTag("image_top_island")
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onClose,
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = stringResource(R.string.player_exit),
                    tint = Color.White,
                    modifier = Modifier.size(24.dp)
                )
            }
            Text(
                text = filename,
                color = Color.White,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 4.dp)
                    .testTag("image_top_title")
            )
            ImageTrailingActions(isTrashed, onTrashToggle, sharing, onShare, onCancelShare)
        }
    }
}

/**
 * Fixed two-slot tail of the top bar, 48dp each: [share | preparing spinner] and [trash | cancel].
 * Neither slot ever disappears, so the title keeps its width while a share is being prepared.
 */
@Composable
private fun ImageTrailingActions(
    isTrashed: Boolean,
    onTrashToggle: () -> Unit,
    sharing: Boolean,
    onShare: () -> Unit,
    onCancelShare: () -> Unit,
) {
    Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
        if (sharing) {
            val preparingDescription = stringResource(R.string.share_preparing)
            CircularProgressIndicator(
                modifier = Modifier.size(24.dp).semantics { contentDescription = preparingDescription },
                color = Color.White,
                strokeWidth = 2.dp,
            )
        } else {
            IconButton(onClick = onShare, modifier = Modifier.size(48.dp)) {
                Icon(
                    Icons.Filled.Share, contentDescription = stringResource(R.string.context_share),
                    tint = Color.White,
                )
            }
        }
    }
    if (sharing) {
        IconButton(onClick = onCancelShare, modifier = Modifier.size(48.dp)) {
            Icon(
                Icons.Filled.Close, contentDescription = stringResource(R.string.common_cancel),
                tint = Color.White,
            )
        }
    } else {
        IconButton(onClick = onTrashToggle, modifier = Modifier.size(48.dp)) {
            Icon(
                imageVector = if (isTrashed) Icons.Filled.Delete else Icons.Outlined.DeleteOutline,
                contentDescription = if (isTrashed) stringResource(R.string.player_restore) else stringResource(R.string.player_trash),
                tint = Color.White,
                modifier = Modifier.size(24.dp)
            )
        }
    }
}

@Composable
private fun ImageOverlayHost(overlay: ImageOverlay?) {
    // Keep the last overlay for the exit fade: AnimatedVisibility still composes content while
    // the leave animation runs.
    var retained by remember { mutableStateOf<ImageOverlay?>(null) }
    SideEffect { if (overlay != null) retained = overlay }
    AnimatedVisibility(
        visible = overlay != null,
        modifier = Modifier.fillMaxSize(),
        enter = ImageOverlayEnter,
        exit = ImageOverlayExit,
    ) {
        retained?.let { ImageOverlayView(it) }
    }
}

@Composable
private fun ImageOverlayView(overlay: ImageOverlay) {
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(GlassTokens.islandRadius),
            modifier = Modifier.glassSurface(GlassRole.Viewer, GlassTokens.islandRadius),
            color = Color.Transparent,
            tonalElevation = 0.dp
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val icon: ImageVector = when (overlay) {
                    is ImageOverlay.Previous -> Icons.Filled.SkipPrevious
                    is ImageOverlay.Next -> Icons.Filled.SkipNext
                    is ImageOverlay.NoPrevious -> Icons.Filled.Block
                    is ImageOverlay.NoNext -> Icons.Filled.Block
                    is ImageOverlay.TrashAction -> if (overlay.isIn) Icons.Filled.Delete else Icons.Outlined.DeleteOutline
                }
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(20.dp)
                )

                val text: String = when (overlay) {
                    is ImageOverlay.Previous -> stringResource(R.string.player_overlay_previous)
                    is ImageOverlay.Next -> stringResource(R.string.player_overlay_next)
                    is ImageOverlay.NoPrevious -> stringResource(R.string.player_overlay_no_previous)
                    is ImageOverlay.NoNext -> stringResource(R.string.player_overlay_no_next)
                    is ImageOverlay.TrashAction -> if (overlay.isIn) stringResource(R.string.player_overlay_trash_in) else stringResource(R.string.player_overlay_trash_out)
                }
                Text(
                    text = text,
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    }
}
