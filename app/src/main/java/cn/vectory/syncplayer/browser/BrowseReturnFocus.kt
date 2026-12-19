package cn.vectory.syncplayer.browser

import android.os.Bundle
import androidx.lifecycle.SavedStateHandle
import cn.vectory.syncplayer.data.model.BrowseItem
import cn.vectory.syncplayer.domain.model.MediaKind
import cn.vectory.syncplayer.ui.util.isVideoFile
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

const val RETURN_FOCUS_BUNDLE_KEY = "browserReturnFocusBundle"

private const val BUNDLE_KEY_MEDIA_ID = "mediaId"
private const val BUNDLE_KEY_MEDIA_KIND = "mediaKind"
private const val BUNDLE_KEY_EXPECTED_FOLDER = "expectedFolder"
private const val BUNDLE_KEY_REQUEST_ID = "requestId"
private const val BUNDLE_KEY_LEFT_NEIGHBORS = "leftNeighborIds"
private const val BUNDLE_KEY_RIGHT_NEIGHBORS = "rightNeighborIds"
private const val BUNDLE_KEY_FILE_NAME = "fileName"
private const val BUNDLE_KEY_RELATIVE_PATH = "relativePath"
private const val BUNDLE_KEY_FILE_SIZE = "fileSize"
private const val BUNDLE_KEY_DURATION = "duration"
private const val BUNDLE_KEY_DATE_TAKEN = "dateTaken"
private const val DEFAULT_NEIGHBOR_RADIUS = 128

data class ReturnFocusTarget(
    val mediaId: Long,
    val mediaKind: MediaKind,
    val expectedFolder: String,
    val requestId: String = UUID.randomUUID().toString(),
    val leftNeighborIds: LongArray = LongArray(0),
    val rightNeighborIds: LongArray = LongArray(0),
    val fileName: String? = null,
    val relativePath: String? = null,
    val fileSize: Long? = null,
    val duration: Long? = null,
    val dateTaken: Long? = null,
) {
    fun toBundle(): Bundle = Bundle().apply {
        putLong(BUNDLE_KEY_MEDIA_ID, mediaId)
        putString(BUNDLE_KEY_MEDIA_KIND, mediaKind.name)
        putString(BUNDLE_KEY_EXPECTED_FOLDER, expectedFolder)
        putString(BUNDLE_KEY_REQUEST_ID, requestId)
        putLongArray(BUNDLE_KEY_LEFT_NEIGHBORS, leftNeighborIds)
        putLongArray(BUNDLE_KEY_RIGHT_NEIGHBORS, rightNeighborIds)
        fileName?.let { putString(BUNDLE_KEY_FILE_NAME, it) }
        relativePath?.let { putString(BUNDLE_KEY_RELATIVE_PATH, it) }
        fileSize?.let { putLong(BUNDLE_KEY_FILE_SIZE, it) }
        duration?.let { putLong(BUNDLE_KEY_DURATION, it) }
        dateTaken?.let { putLong(BUNDLE_KEY_DATE_TAKEN, it) }
    }

    internal val fallbackSortItem: BrowseItem?
        get() {
            val name = fileName ?: return null
            val path = relativePath ?: return null
            val size = fileSize ?: return null
            return BrowseItem(
                videoItemId = mediaId,
                name = name,
                relativePath = path,
                isDirectory = false,
                fileSize = size,
                duration = duration,
                dateTaken = dateTaken,
                mediaType = mediaKind.name,
            )
        }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ReturnFocusTarget) return false
        return mediaId == other.mediaId &&
            mediaKind == other.mediaKind &&
            expectedFolder == other.expectedFolder &&
            requestId == other.requestId &&
            leftNeighborIds.contentEquals(other.leftNeighborIds) &&
            rightNeighborIds.contentEquals(other.rightNeighborIds) &&
            fileName == other.fileName &&
            relativePath == other.relativePath &&
            fileSize == other.fileSize &&
            duration == other.duration &&
            dateTaken == other.dateTaken
    }

    override fun hashCode(): Int {
        var result = mediaId.hashCode()
        result = 31 * result + mediaKind.hashCode()
        result = 31 * result + expectedFolder.hashCode()
        result = 31 * result + requestId.hashCode()
        result = 31 * result + leftNeighborIds.contentHashCode()
        result = 31 * result + rightNeighborIds.contentHashCode()
        result = 31 * result + (fileName?.hashCode() ?: 0)
        result = 31 * result + (relativePath?.hashCode() ?: 0)
        result = 31 * result + (fileSize?.hashCode() ?: 0)
        result = 31 * result + (duration?.hashCode() ?: 0)
        result = 31 * result + (dateTaken?.hashCode() ?: 0)
        return result
    }
}

fun Bundle.toReturnFocusTarget(): ReturnFocusTarget? {
    if (!containsKey(BUNDLE_KEY_MEDIA_ID)) return null
    val kindName = getString(BUNDLE_KEY_MEDIA_KIND)
    val mediaKind = kindName?.let { name -> MediaKind.entries.firstOrNull { it.name == name } }
    val expectedFolder = getString(BUNDLE_KEY_EXPECTED_FOLDER)
    val requestId = getString(BUNDLE_KEY_REQUEST_ID)?.takeIf { it.isNotBlank() }
    return if (mediaKind == null || expectedFolder == null || requestId == null) {
        null
    } else {
        ReturnFocusTarget(
            mediaId = getLong(BUNDLE_KEY_MEDIA_ID),
            mediaKind = mediaKind,
            expectedFolder = expectedFolder,
            requestId = requestId,
            leftNeighborIds = getLongArray(BUNDLE_KEY_LEFT_NEIGHBORS) ?: LongArray(0),
            rightNeighborIds = getLongArray(BUNDLE_KEY_RIGHT_NEIGHBORS) ?: LongArray(0),
            fileName = getString(BUNDLE_KEY_FILE_NAME),
            relativePath = getString(BUNDLE_KEY_RELATIVE_PATH),
            fileSize = if (containsKey(BUNDLE_KEY_FILE_SIZE)) getLong(BUNDLE_KEY_FILE_SIZE) else null,
            duration = if (containsKey(BUNDLE_KEY_DURATION)) getLong(BUNDLE_KEY_DURATION) else null,
            dateTaken = if (containsKey(BUNDLE_KEY_DATE_TAKEN)) getLong(BUNDLE_KEY_DATE_TAKEN) else null,
        )
    }
}

fun SavedStateHandle.observeReturnFocusBundle(): StateFlow<Bundle?> =
    getStateFlow(RETURN_FOCUS_BUNDLE_KEY, null)

fun SavedStateHandle.consumeReturnFocus(expectedRequestId: String): Boolean {
    val current = get<Bundle?>(RETURN_FOCUS_BUNDLE_KEY)?.toReturnFocusTarget()
    if (current?.requestId != expectedRequestId) return false
    // Cleared through set(null), not remove(): SavedStateHandle.remove only detaches the
    // flow handed out by getStateFlow without emitting null, so a later write under this
    // key would never reach observers again.
    this[RETURN_FOCUS_BUNDLE_KEY] = null
    return true
}

/**
 * Extracts bounded neighbor windows around [targetId] in [queueIds]:
 * - first: left neighbors ordered nearest-first (reversed from queue order);
 * - second: right neighbors ordered nearest-first (forward queue order).
 */
fun buildNeighborWindow(
    queueIds: List<Long>,
    targetId: Long,
    radius: Int = DEFAULT_NEIGHBOR_RADIUS,
): Pair<LongArray, LongArray> {
    if (radius <= 0 || queueIds.isEmpty()) return LongArray(0) to LongArray(0)
    val index = queueIds.indexOf(targetId)
    if (index < 0) return LongArray(0) to LongArray(0)

    val leftStart = (index - radius).coerceAtLeast(0)
    val leftCount = index - leftStart
    val leftReversed = LongArray(leftCount) { offset -> queueIds[index - 1 - offset] }

    val rightEndExclusive = (index + 1 + radius).coerceAtMost(queueIds.size)
    val rightCount = rightEndExclusive - (index + 1)
    val rightForward = LongArray(rightCount) { offset -> queueIds[index + 1 + offset] }

    return leftReversed to rightForward
}

internal fun resolveReturnTargetIndex(
    currentItems: List<BrowseItem>,
    target: ReturnFocusTarget,
    sortMode: BrowserViewModel.SortMode,
    preLaunchItem: BrowseItem?,
): Int? {
    if (currentItems.isEmpty()) return null
    val exactIdx = currentItems.indexOfFirst { !it.isDirectory && it.videoItemId == target.mediaId }
    if (exactIdx >= 0) return exactIdx
    val sortAnchor = preLaunchItem ?: target.fallbackSortItem
    val insertedIdx = sortAnchor?.let {
        BrowseItemBuilder.insertionIndexFor(currentItems, it, sortMode, target.mediaKind)
    }
    return insertedIdx
        ?: resolveNeighborIndex(currentItems, target)
        ?: resolveGroupBoundaryIndex(currentItems, target.mediaKind)
}

private fun resolveNeighborIndex(
    currentItems: List<BrowseItem>,
    target: ReturnFocusTarget,
): Int? {
    if (target.rightNeighborIds.isEmpty() && target.leftNeighborIds.isEmpty()) return null
    val idToIndex = HashMap<Long, Int>(currentItems.size)
    currentItems.forEachIndexed { index, item ->
        val id = item.videoItemId
        if (!item.isDirectory && id != null && id !in idToIndex) {
            idToIndex[id] = index
        }
    }
    val matchedId = target.rightNeighborIds.firstOrNull { it in idToIndex }
        ?: target.leftNeighborIds.firstOrNull { it in idToIndex }
    return matchedId?.let(idToIndex::get)
}

internal fun resolveGroupBoundaryIndex(
    currentItems: List<BrowseItem>,
    mediaKind: MediaKind,
): Int? {
    if (currentItems.isEmpty()) return null
    return when (mediaKind) {
        MediaKind.IMAGE -> currentItems
            .indexOfFirst { !it.isDirectory && isVideoFile(it.name) }
            .takeIf { it >= 0 }
            ?: currentItems.lastIndex
        else -> currentItems.lastIndex
    }
}

internal fun computeCenterScrollDeltaPx(
    viewportStartOffset: Int,
    viewportEndOffset: Int,
    itemTopOffset: Int,
    itemHeight: Int,
): Float {
    val viewportHeight = viewportEndOffset - viewportStartOffset
    if (viewportHeight <= 0 || itemHeight <= 0) return 0f
    val desiredTop = if (itemHeight >= viewportHeight) {
        0f
    } else {
        (viewportStartOffset + viewportEndOffset) / 2f - itemHeight / 2f
    }
    return itemTopOffset - desiredTop
}
