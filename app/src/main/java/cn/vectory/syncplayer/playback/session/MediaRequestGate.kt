package cn.vectory.syncplayer.playback.session

/**
 * Identifies one media load request: [mediaId] plus the monotonic [generation] issued by [MediaRequestGate].
 */
internal data class MediaRequestKey(
    val mediaId: Long,
    val generation: Long,
)

/**
 * Tracks the latest media load request so stale callbacks can be dropped.
 *
 * Main-thread confined: callers use this gate from a single owner (no synchronization is provided).
 * Correctness does not depend on coroutine cancellation — a superseded request is rejected by
 * [isCurrent] even when its cancellation never ran.
 *
 * Semantics:
 * - Every [begin] bumps a monotonic generation (even for the same media id), updates [current] and
 *   returns the new key.
 * - [isCurrent] is true only for the exact key currently stored.
 * - [invalidate] clears [current] without resetting the generation counter, so future requests can
 *   never reuse a generation and collide with an invalidated key.
 */
internal class MediaRequestGate {

    private var generation: Long = 0L
    private var currentKey: MediaRequestKey? = null

    /** The key of the most recent request, or null when nothing is active / after [invalidate]. */
    val current: MediaRequestKey?
        get() = currentKey

    /** Starts a new request for [mediaId], superseding any previous request. */
    fun begin(mediaId: Long): MediaRequestKey {
        generation += 1L
        val key = MediaRequestKey(mediaId = mediaId, generation = generation)
        currentKey = key
        return key
    }

    /** Returns true only when [key] is the exact request currently active. */
    fun isCurrent(key: MediaRequestKey): Boolean = currentKey == key

    /** Drops the active request; the generation counter keeps advancing so old keys stay stale. */
    fun invalidate() {
        currentKey = null
    }
}
