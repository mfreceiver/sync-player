package cn.vectory.syncplayer.browser

import cn.vectory.syncplayer.data.model.BrowseItem
import cn.vectory.syncplayer.ui.util.isImageFile
import cn.vectory.syncplayer.ui.util.isVideoFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class MediaLaunch(val ids: List<Long>, val itemsById: Map<Long, BrowseItem>)

internal suspend fun buildMediaLaunch(items: List<BrowseItem>, video: Boolean, capture: Boolean): MediaLaunch {
    val ids = ArrayList<Long>()
    val byId = HashMap<Long, BrowseItem>()
    val context = currentCoroutineContext()
    items.forEachIndexed { index, item ->
        if (index % 256 == 0) context.ensureActive()
        val id = item.videoItemId
        if (!item.isDirectory && id != null) {
            if (capture) byId[id] = item
            if (if (video) isVideoFile(item.name) else isImageFile(item.name)) ids.add(id)
        }
    }
    context.ensureActive()
    return MediaLaunch(ids, byId)
}
