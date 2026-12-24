package cn.vectory.syncplayer.imageviewer

import android.annotation.SuppressLint
import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import cn.vectory.syncplayer.ui.components.showTrashUndoSnackbar
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Precision
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.ui.util.SharePreparation
import cn.vectory.syncplayer.ui.util.launchMediaShare
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import cn.vectory.syncplayer.playback.actions.UndoResult
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.provider.MediaUris
import cn.vectory.syncplayer.ui.glass.GlassRole
import cn.vectory.syncplayer.ui.glass.glassSurface
import kotlin.math.abs
import java.io.File

private val GradientHeight = 80.dp

private fun Modifier.verticalGradientBackground(colors: List<Color>, height: Dp): Modifier =
    this.then(
        Modifier.drawBehind {
            drawRect(
                brush = Brush.verticalGradient(colors, startY = 0f, endY = height.toPx())
            )
        }
    )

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
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val sharePreparation = remember { SharePreparation() }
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
        onExit()
    }

    BackHandler { doExit() }

    fun showPreviousImage(): Boolean {
        val id = viewModel.getPrevImageId()
        viewModel.showOverlay(if (id != null) ImageOverlay.Previous else ImageOverlay.NoPrevious)
        id?.let(viewModel::loadImage)
        return id != null
    }

    fun showNextImage(): Boolean {
        val id = viewModel.getNextImageId()
        viewModel.showOverlay(if (id != null) ImageOverlay.Next else ImageOverlay.NoNext)
        id?.let(viewModel::loadImage)
        return id != null
    }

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
        ZoomableImage(
            entity = uiState.currentImage,
            request = uiState.loadRequest,
            status = uiState.loadStatus,
            onLoadResult = viewModel::completeImageLoad,
            controlsVisible = uiState.controlsVisible,
            onSingleTap = viewModel::toggleControls,
            onPrevious = ::showPreviousImage,
            onNext = ::showNextImage,
            onDoubleTapCenter = {
                val wasTrashed = uiState.playbackRecord?.isTrashed ?: false
                viewModel.showOverlay(ImageOverlay.TrashAction(!wasTrashed))
                // Defer the Snackbar trigger until the async toggle succeeds.
                // The callback receives the FIXED image id captured at call time.
                viewModel.toggleTrashed { completedId ->
                    pendingUndoId = completedId
                    pendingUndoTrigger++
                }
            },
            modifier = Modifier.fillMaxSize()
        )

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

        if (uiState.controlsVisible) {
            ImageTopBar(
                filename = uiState.currentImage?.fileName?.substringBeforeLast(".") ?: "",
                isTrashed = uiState.playbackRecord?.isTrashed == true,
                onClose = { doExit() },
                sharing = sharePreparation.busy,
                onCancelShare = sharePreparation::cancel,
                onShare = {
                    val id = uiState.currentImage?.id
                    sharePreparation.start(scope, onFailure = {
                        scope.launch { snackbarHostState.showSnackbar(shareFailedMessage) }
                    }) {
                        val intent = id?.let { viewModel.buildShareIntent(it) }
                        coroutineContext.ensureActive()
                        launchMediaShare(context, intent)
                    }
                },
                onTrashToggle = {
                    // Defer the Snackbar trigger until the async toggle succeeds.
                    // The callback receives the FIXED image id captured at call time.
                    viewModel.toggleTrashed { completedId ->
                        pendingUndoId = completedId
                        pendingUndoTrigger++
                    }
                },
                modifier = Modifier.align(Alignment.TopCenter)
            )
        }

        ImageOverlayView(uiState.currentOverlay)

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter)
        )
    }
}

@Composable
private fun ZoomableImage(
    entity: VideoItemEntity?,
    request: ImageLoadRequest?,
    status: ImageLoadStatus,
    onLoadResult: (ImageLoadRequest, Boolean) -> Unit,
    controlsVisible: Boolean,
    onSingleTap: () -> Unit,
    onPrevious: () -> Boolean,
    onNext: () -> Boolean,
    onDoubleTapCenter: () -> Unit,
    modifier: Modifier = Modifier
) {
    var scale by remember(request) { mutableFloatStateOf(1f) }
    var offsetX by remember(request) { mutableFloatStateOf(0f) }
    var offsetY by remember(request) { mutableFloatStateOf(0f) }
    var canSwipeHorizontal by remember(request) { mutableStateOf(true) }
    val recycle by rememberUpdatedState(onDoubleTapCenter)
    val zoomInLabel = stringResource(R.string.image_viewer_zoom_in)
    val zoomOutLabel = stringResource(R.string.image_viewer_zoom_out)
    val previousLabel = stringResource(R.string.image_viewer_previous)
    val nextLabel = stringResource(R.string.image_viewer_next)
    val controlsLabel = stringResource(
        if (controlsVisible) R.string.image_viewer_hide_controls else R.string.image_viewer_show_controls
    )
    val noImageLabel = stringResource(R.string.image_viewer_no_image)

    fun zoomBy(factor: Float): Boolean {
        val target = (scale * factor).coerceIn(1f, 5f)
        if (target == scale) return false
        scale = target
        offsetX = 0f
        offsetY = 0f
        return true
    }

    LaunchedEffect(scale) {
        if (scale <= 1f) {
            canSwipeHorizontal = true
        }
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .semantics(mergeDescendants = true) {
                if (entity == null) contentDescription = noImageLabel
                onClick(label = controlsLabel) {
                    onSingleTap()
                    true
                }
                customActions = buildList {
                    if (status == ImageLoadStatus.READY) {
                        if (scale < 5f) add(CustomAccessibilityAction(zoomInLabel) { zoomBy(2f) })
                        if (scale > 1f) add(CustomAccessibilityAction(zoomOutLabel) { zoomBy(0.5f) })
                    }
                    add(CustomAccessibilityAction(previousLabel, onPrevious))
                    add(CustomAccessibilityAction(nextLabel, onNext))
                }
            }
            .pointerInput(request) {
                // AND-072: px→dp — 60px is ~20dp at 3x density (too easy to trigger).
                val swipeThreshold = 60.dp.toPx()

                awaitEachGesture {
                    val firstDown = awaitFirstDown(requireUnconsumed = false)
                    var totalDragX = 0f
                    var previousCenter: Offset? = null
                    var previousDistance: Float? = null
                    var pointerCount = 1

                    firstDown.consume()

                    do {
                        val event = awaitPointerEvent()
                        val activeChanges = event.changes
                        pointerCount = event.changes.size

                        if (pointerCount >= 2) {
                            val ptrs = event.changes.filter { it.pressed }
                            if (ptrs.size >= 2) {
                                val currentCenter = (ptrs[0].position + ptrs[1].position) / 2f
                                val currentDist = (ptrs[0].position - ptrs[1].position).getDistance()

                                if (previousDistance != null && previousCenter != null && previousDistance > 0f) {
                                    val zoom = currentDist / previousDistance
                                    val pan = currentCenter - previousCenter
                                    val newScale = (scale * zoom).coerceIn(1f, 5f)

                                    if (newScale > 1f) {
                                        val maxOffX = (newScale - 1f) * size.width / 2f
                                        val maxOffY = (newScale - 1f) * size.height / 2f
                                        offsetX = (offsetX + pan.x).coerceIn(-maxOffX, maxOffX)
                                        offsetY = (offsetY + pan.y).coerceIn(-maxOffY, maxOffY)
                                    }
                                    scale = newScale
                                    if (scale <= 1f) {
                                        offsetX = 0f
                                        offsetY = 0f
                                    }
                                }
                                previousCenter = currentCenter
                                previousDistance = currentDist
                                totalDragX = 0f
                            } else {
                                // Pinch baseline must re-arm when a finger rejoins —
                                // a stale distance would compute a bogus zoom jump.
                                previousCenter = null
                                previousDistance = null
                            }
                        } else if (pointerCount == 1) {
                            val change = event.changes.firstOrNull { it.id == firstDown.id }
                            if (change != null) {
                                if (!change.pressed) {
                                    change.consume()
                                    break
                                }
                                val dragX = change.position.x - change.previousPosition.x
                                val dragY = change.position.y - change.previousPosition.y
                                totalDragX += dragX

                                if (scale > 1f) {
                                    val maxOffX = (scale - 1f) * size.width / 2f
                                    val maxOffY = (scale - 1f) * size.height / 2f
                                    val atLeftEdge = offsetX <= -maxOffX + 1f
                                    val atRightEdge = offsetX >= maxOffX - 1f
                                    canSwipeHorizontal = (atRightEdge && dragX < 0f) || (atLeftEdge && dragX > 0f)
                                    offsetX = (offsetX + dragX).coerceIn(-maxOffX, maxOffX)
                                    offsetY = (offsetY + dragY).coerceIn(-maxOffY, maxOffY)
                                }
                                previousCenter = null
                                previousDistance = null
                                change.consume()
                            }
                            // AND-058: the loop used to exit only when firstDown's id
                            // appeared in a single-pointer event. If the first-down
                            // finger lifted while another pointer was still down, its
                            // release lived in a size>=2 event and was never observed —
                            // the loop spun forever and swipe/zoom died. Terminate on
                            // all-pointers-up instead.
                            if (event.changes.none { it.pressed }) break
                        }
                    } while (true)

                    if (abs(totalDragX) > swipeThreshold) {
                        if (scale <= 1f || canSwipeHorizontal) {
                            if (totalDragX > 0f) onPrevious() else onNext()
                        }
                    }
                    if (scale <= 1f) {
                        offsetX = 0f
                        offsetY = 0f
                    }
                }
            }
            .pointerInput(request) {
                detectTapGestures(
                    onTap = { onSingleTap() },
                    onDoubleTap = { offset ->
                        if (scale > 1f) {
                            scale = 1f
                            offsetX = 0f
                            offsetY = 0f
                        } else {
                            val width = size.width
                            when {
                                offset.x < width / 3 -> onPrevious()
                                offset.x > width * 2 / 3 -> onNext()
                                else -> recycle()
                            }
                        }
                    }
                )
            }
    ) {
        if (entity != null && request != null && status != ImageLoadStatus.FAILED) {
            val ctx = LocalContext.current
            val configuration = LocalConfiguration.current
            val density = LocalDensity.current
            @SuppressLint("ConfigurationScreenWidthHeight")
            val widthPx = with(density) { configuration.screenWidthDp.dp.roundToPx() }
            @SuppressLint("ConfigurationScreenWidthHeight")
            val heightPx = with(density) { configuration.screenHeightDp.dp.roundToPx() }
            // key(request): every load gets its own AsyncImage instance, so a callback from the
            // previous image can never be attributed to the new request (rapid swipes where the
            // new bitmap arrives in the same frame).
            key(request) {
                AsyncImage(
                    model = remember(ctx, request, widthPx, heightPx) {
                        ImageRequest.Builder(ctx)
                            .data(MediaUris.mediaUri(request.imageId))
                            .setParameter("generation", request.generation)
                            .size(widthPx, heightPx)
                            .precision(Precision.AUTOMATIC)
                            .build()
                    },
                    onSuccess = { onLoadResult(request, true) },
                    onError = { onLoadResult(request, false) },
                    contentDescription = entity.fileName,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offsetX
                            translationY = offsetY
                        }
                )
            }
        }
        if (status == ImageLoadStatus.LOADING) {
            CircularProgressIndicator()
        }
    }
}

@Composable
private fun ImageTopBar(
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
            .verticalGradientBackground(
                listOf(Color.Black.copy(alpha = 0.5f), Color.Transparent),
                GradientHeight
            )
            .statusBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .padding(horizontal = 12.dp)
                .glassSurface(GlassRole.Viewer, 24.dp)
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
            )
            ImageShareButton(sharing, onShare, onCancelShare)
            IconButton(
                onClick = onTrashToggle,
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    imageVector = if (isTrashed) Icons.Filled.Delete else Icons.Outlined.DeleteOutline,
                    contentDescription = if (isTrashed) stringResource(R.string.player_restore) else stringResource(R.string.player_trash),
                    tint = Color.White,
                    modifier = Modifier.size(24.dp)
                )
            }
        }
    }
}

@Composable
private fun ImageShareButton(sharing: Boolean, onShare: () -> Unit, onCancelShare: () -> Unit) {
    if (sharing) {
        val preparingDescription = stringResource(R.string.share_preparing)
        CircularProgressIndicator(
            modifier = Modifier.size(24.dp).semantics { contentDescription = preparingDescription },
            color = Color.White,
            strokeWidth = 2.dp,
        )
        IconButton(onClick = onCancelShare, modifier = Modifier.size(48.dp)) {
            Icon(
                Icons.Filled.Close, contentDescription = stringResource(R.string.common_cancel),
                tint = Color.White,
            )
        }
    } else {
        IconButton(onClick = onShare, modifier = Modifier.size(48.dp)) {
            Icon(
                Icons.Filled.Share, contentDescription = stringResource(R.string.context_share),
                tint = Color.White,
            )
        }
    }
}

@Composable
private fun ImageOverlayView(overlay: ImageOverlay?) {
    if (overlay == null) return

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            modifier = Modifier.glassSurface(GlassRole.Viewer, 24.dp),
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
