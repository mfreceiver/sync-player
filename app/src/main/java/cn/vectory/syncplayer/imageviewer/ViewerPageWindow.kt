package cn.vectory.syncplayer.imageviewer

import cn.vectory.syncplayer.data.local.entity.VideoItemEntity

/**
 * Identity of one image slot in the viewer window.
 *
 * [generation] distinguishes re-opened views of the same [imageId] so stale asynchronous
 * work from a previous visit can never be delivered into the current slot.
 */
internal data class ImageSlotKey(
    val imageId: Long,
    val generation: Long,
)

internal enum class ImageRequestKind { Thumbnail, Full }

internal enum class MetadataState { Loading, Ready, Failed }

internal enum class DecodeState { Empty, Loading, Ready, Failed }

/**
 * Identity of one decode request.
 *
 * Distinguishes [ImageRequestKind.Thumbnail] from [ImageRequestKind.Full], retry [revision],
 * and decoded target pixel dimensions ([widthPx] / [heightPx]) so a callback is only accepted
 * when it matches the currently requested decode.
 */
internal data class ViewerDecodeKey(
    val slot: ImageSlotKey,
    val revision: Long,
    val widthPx: Int,
    val heightPx: Int,
    val kind: ImageRequestKind,
)

/**
 * One slot of the viewer window. Holds only plain data; never platform resources such as
 * Bitmap/Painter/Context/Drawable.
 */
internal data class ImageSlot(
    val key: ImageSlotKey,
    val entity: VideoItemEntity?,
    val metadata: MetadataState,
    val decode: DecodeState,
    val decodeKey: ViewerDecodeKey?,
    val intrinsic: GestureSize?,
)

/**
 * At most three slots around the visible image.
 *
 * [revision] is strictly the queue revision: rotating `previous`/`current`/`next` within the same
 * queue, or applying metadata and decode callbacks, must preserve the existing [revision].
 */
internal data class ViewerWindow(
    val revision: Long,
    val previous: ImageSlot?,
    val current: ImageSlot,
    val next: ImageSlot?,
)

internal enum class PageDirection { Previous, Next }

internal data class PageAvailability(val previous: Boolean, val next: Boolean)

internal data class PageTransition(
    val token: Long,
    val source: ImageSlotKey,
    val target: ImageSlotKey,
    val queueRevision: Long,
    val direction: PageDirection,
)

internal data class ViewerTransform(
    val zoom: ZoomPanState = ZoomPanState(),
    val rawPageX: Float = 0f,
    val pullY: Float = 0f,
)

internal fun ViewerWindow.availability(): PageAvailability =
    PageAvailability(previous != null, next != null)

internal fun ViewerWindow.slot(direction: PageDirection): ImageSlot? = when (direction) {
    PageDirection.Previous -> previous
    PageDirection.Next -> next
}

internal fun ViewerWindow.allSlots(): List<ImageSlot> = listOfNotNull(previous, current, next)

internal fun ImageSlot.isDisplayReady(): Boolean =
    metadata == MetadataState.Ready && decode == DecodeState.Ready && entity != null
