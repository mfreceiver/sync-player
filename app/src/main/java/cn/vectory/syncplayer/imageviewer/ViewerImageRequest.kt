package cn.vectory.syncplayer.imageviewer

import android.content.Context
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.provider.MediaUris
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.size.Precision

internal fun buildViewerImageRequest(
    context: Context,
    entity: VideoItemEntity,
    key: ViewerDecodeKey,
): ImageRequest {
    require(key.widthPx > 0 && key.heightPx > 0)
    val uri = when (key.kind) {
        ImageRequestKind.Full -> MediaUris.mediaUri(entity.id)
        ImageRequestKind.Thumbnail -> MediaUris.thumbUri(entity.id)
    }
    // Length-prefix the nullable generation so distinct content identities cannot collide.
    val generation = entity.generation?.let { "${it.length}:$it" } ?: "null"
    val cacheKey = "viewer:${entity.id}:${entity.dateSynced}:${entity.fileSize}:$generation:" +
        "${key.widthPx}:${key.heightPx}:${key.kind.name}"
    return ImageRequest.Builder(context)
        .data(uri)
        .size(key.widthPx, key.heightPx)
        .precision(Precision.AUTOMATIC)
        .memoryCacheKey(cacheKey)
        .memoryCachePolicy(CachePolicy.ENABLED)
        // Provider data can originate from encrypted storage; never cache plaintext on disk.
        .diskCachePolicy(CachePolicy.DISABLED)
        .build()
}

internal fun fullDecodeNeighbor(window: ViewerWindow, direction: PageDirection?): ImageSlotKey? {
    val candidates = if (direction == PageDirection.Previous) {
        listOf(window.previous, window.next)
    } else {
        listOf(window.next, window.previous)
    }
    return candidates.firstOrNull { it?.entity != null && it.metadata == MetadataState.Ready }?.key
}
