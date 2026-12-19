package cn.vectory.syncplayer.playback.queue

import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Anchored one-shot hand-off of an id list from navigation to a viewer (`player` / `imageviewer`).
 *
 * The queue contracts live in `playback` so that neither viewer has to import `navigation`; the coordination
 * itself (snapshot store, queue tokens, restore order) stays in `navigation`, which sits above the viewers.
 *
 * Semantics:
 * - [setIds] parks the list together with its anchor: the navigation target's own item id.
 * - [consumeIds] hands the list only to the caller whose anchor matches. A wrong anchor never consumes — the
 *   payload is left for the view model it was written for.
 * - The hand-off is one-shot and compare-and-set based, so a payload parked by a newer navigation is never
 *   eaten by a stale consumer.
 *
 * Each instance owns its own payload slot: there is no shared or static state, so two queues never see each
 * other's ids even for the same anchor.
 */
open class AnchoredIdQueue {

    // The payload carries the navigation target's itemId (anchor). AND-071:
    // two rapid navigations could let a stale payload be consumed by the wrong
    // view model — consumeIds(anchorId) only hands the list to its own target
    // and leaves a mismatched payload for the VM it was written for.
    private data class IdsPayload(val anchorId: Long, val ids: List<Long>)

    private val payloadRef = AtomicReference<IdsPayload?>(null)

    /** Parks [ids] for the target identified by [anchorId], replacing any payload parked before. */
    fun setIds(anchorId: Long, ids: List<Long>) {
        payloadRef.set(IdsPayload(anchorId, ids))
    }

    /** Non-consuming read of the parked ids; empty when nothing is parked. */
    fun getIds(): List<Long> = payloadRef.get()?.ids.orEmpty()

    /**
     * One-shot read: returns the parked ids and clears the payload only when [anchorId] matches the anchor the
     * payload was parked for; otherwise returns an empty list and leaves the payload untouched.
     */
    fun consumeIds(anchorId: Long): List<Long> {
        val payload = payloadRef.get() ?: return emptyList()
        if (payload.anchorId != anchorId) return emptyList()
        // compareAndSet: only clear if still the same payload — a concurrent
        // setIds for a newer navigation must not be eaten by this consumer.
        return if (payloadRef.compareAndSet(payload, null)) payload.ids else emptyList()
    }
}

/** Video queue: the ids the player plays through, anchored on the video item the navigation targeted. */
@Singleton
class VideoQueue @Inject constructor() : AnchoredIdQueue()

/** Image queue: the ids the image viewer pages through — anchored payload, same contract as the video queue. */
@Singleton
class ImageQueue @Inject constructor() : AnchoredIdQueue()

/** `SavedStateHandle` key of the video id list mirrored into the player entry's saved state. */
const val SAVED_VIDEO_IDS_KEY = "videoIds"

/** `SavedStateHandle` key of the image id list mirrored into the image viewer entry's saved state. */
const val SAVED_IMAGE_IDS_KEY = "imageIds"
