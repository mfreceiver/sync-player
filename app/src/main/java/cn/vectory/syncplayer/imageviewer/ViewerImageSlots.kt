@file:Suppress("MatchingDeclarationName")

package cn.vectory.syncplayer.imageviewer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import coil.compose.AsyncImage
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.distinctUntilChanged

internal data class SlotOffsets(
    val previousX: Float,
    val currentX: Float,
    val nextX: Float,
    val visiblePageX: Float,
)

internal fun computeSlotOffsets(
    rawPageX: Float,
    viewportWidth: Float,
    availability: PageAvailability,
    resistanceLimit: Float,
): SlotOffsets {
    val width = if (viewportWidth.isFinite() && viewportWidth > 0f) viewportWidth else 0f
    val hasNeighbor = (rawPageX > 0f && availability.previous) || (rawPageX < 0f && availability.next)
    val visible = when {
        width == 0f || !rawPageX.isFinite() -> 0f
        hasNeighbor -> rawPageX.coerceIn(-width, width)
        else -> resistedDistance(rawPageX, resistanceLimit)
    }
    return SlotOffsets(visible - width, visible, visible + width, visible)
}

private data class SlotRendering(
    val viewport: GestureSize,
    val availability: PageAvailability,
    val resistance: Float,
    val dismissDistance: Float,
    val transform: () -> ViewerTransform,
    val beginDecode: (ImageSlotKey, Int, Int, ImageRequestKind) -> ViewerDecodeKey?,
    val completeDecode: (ViewerDecodeKey, Boolean, GestureSize?) -> Boolean,
)

@Composable
internal fun ViewerImageSlots(
    window: ViewerWindow,
    viewport: GestureSize,
    transform: () -> ViewerTransform,
    beginDecode: (ImageSlotKey, Int, Int, ImageRequestKind) -> ViewerDecodeKey?,
    completeDecode: (ViewerDecodeKey, Boolean, GestureSize?) -> Boolean,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val rendering = SlotRendering(
        viewport, window.availability(), boundaryResistanceLimit(viewport.width, density.density),
        dismissDistance(viewport.height, with(density) { 96.dp.toPx() }), transform, beginDecode, completeDecode,
    )
    val currentTransform by rememberUpdatedState(transform)
    var dragDirection by remember(window.current.key) { mutableStateOf<PageDirection?>(null) }
    LaunchedEffect(window.current.key) {
        snapshotFlow {
            val raw = currentTransform().rawPageX
            when {
                raw > 0f -> PageDirection.Previous
                raw < 0f -> PageDirection.Next
                else -> null
            }
        }.distinctUntilChanged().collect { dragDirection = it }
    }
    val fullNeighbor = fullDecodeNeighbor(window, dragDirection)
    val slotEntries = buildList {
        window.previous?.let { add(SlotEntry(it, PageDirection.Previous, it.key == fullNeighbor)) }
        add(SlotEntry(window.current, null, true))
        window.next?.let { add(SlotEntry(it, PageDirection.Next, it.key == fullNeighbor)) }
    }
    Box(modifier.clipToBounds()) {
        for (entry in slotEntries) {
            key(entry.slot.key) {
                ImageSlotBox(entry.slot, entry.direction, entry.full, rendering)
            }
        }
    }
}

private data class SlotEntry(
    val slot: ImageSlot,
    val direction: PageDirection?,
    val full: Boolean,
)

@Composable
private fun ImageSlotBox(slot: ImageSlot, direction: PageDirection?, full: Boolean, rendering: SlotRendering) {
    Box(Modifier.fillMaxSize().graphicsLayer {
        val offsets = computeSlotOffsets(
            rendering.transform().rawPageX, rendering.viewport.width, rendering.availability, rendering.resistance,
        )
        translationX = when (direction) {
            PageDirection.Previous -> offsets.previousX
            PageDirection.Next -> offsets.nextX
            null -> offsets.currentX
        }
    }.clipToBounds()) {
        val entity = slot.entity
        if (entity != null && rendering.viewport.width > 0f && rendering.viewport.height > 0f) {
            Box(Modifier.fillMaxSize().then(if (direction == null) {
                Modifier.graphicsLayer {
                    val current = rendering.transform()
                    val progress = (current.pullY / rendering.dismissDistance).coerceIn(0f, 1f)
                    val shrink = 1f - ViewerGestureFeedback.PullScaleShrink * progress
                    scaleX = current.zoom.scale * shrink
                    scaleY = current.zoom.scale * shrink
                    alpha = 1f - ViewerGestureFeedback.PullAlphaFade * progress
                    translationX = current.zoom.offsetX
                    translationY = current.zoom.offsetY + current.pullY
                }
            } else Modifier)) {
                val showThumbnail = direction != null || slot.decode != DecodeState.Ready
                if (showThumbnail) SlotImage(entity, slot.key, ImageRequestKind.Thumbnail, rendering)
                if (full) SlotImage(entity, slot.key, ImageRequestKind.Full, rendering)
            }
        }
    }
}

@Composable
private fun SlotImage(entity: VideoItemEntity, slot: ImageSlotKey, kind: ImageRequestKind, rendering: SlotRendering) {
    val width = rendering.viewport.width.roundToInt()
    val height = rendering.viewport.height.roundToInt()
    val begin by rememberUpdatedState(rendering.beginDecode)
    val complete by rememberUpdatedState(rendering.completeDecode)
    var decodeKey by remember(slot, kind, width, height) { mutableStateOf<ViewerDecodeKey?>(null) }
    LaunchedEffect(slot, kind, width, height) {
        if (width > 0 && height > 0) decodeKey = begin(slot, width, height, kind)
    }
    val currentKey = decodeKey
    if (currentKey != null) {
        val context = LocalContext.current
        val request = remember(context, entity, currentKey) { buildViewerImageRequest(context, entity, currentKey) }
        AsyncImage(
            model = request,
            contentDescription = entity.fileName,
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize(),
            onSuccess = { result ->
                val size = result.painter.intrinsicSize
                complete(currentKey, true, GestureSize(size.width, size.height))
            },
            onError = { complete(currentKey, false, null) },
        )
    }
}
