package cn.vectory.syncplayer.playback.actions

/**
 * Identifies one metadata/status refresh for [mediaId] at [operation] under the loader [loadGeneration].
 */
internal data class RefreshTicket(
    val mediaId: Long,
    val operation: Long,
    val loadGeneration: Long,
)

/**
 * Guards per-media actions against duplicate starts and out-of-order refresh results.
 *
 * Main-thread confined: the owner uses this guard from one thread; no synchronization is provided.
 * Correctness does not depend on cancellation guarantees — stale refreshes are rejected by
 * [isLatest] using the per-media operation counter, not by cancelling them.
 *
 * Semantics:
 * - [tryBegin] admits [mediaId] into the in-flight set and returns true; a duplicate start while it is
 *   already in flight returns false.
 * - [finish] removes [mediaId] from the in-flight set; it is idempotent.
 * - [nextRefresh] allocates a monotonically increasing operation per [mediaId] independently (a refresh
 *   for A never invalidates B) and stores only that media's latest ticket.
 * - [isLatest] is true only when [ticket] is the stored latest ticket for its media id.
 *
 * The latest-ticket map keeps one entry per media id visited in the playback session (a refresh counter
 * must not be reset, otherwise an old ticket could become current again); entries are overwritten in
 * place, and [finish] keeps the in-flight set bounded to active actions.
 */
internal class MediaActionGuard {

    private data class RefreshState(
        val operation: Long,
        val ticket: RefreshTicket,
    )

    private val inFlight = mutableSetOf<Long>()
    private val refreshStates = mutableMapOf<Long, RefreshState>()

    /** Starts an action for [mediaId]; false when that media already has one in flight. */
    fun tryBegin(mediaId: Long): Boolean = inFlight.add(mediaId)

    /** Ends the in-flight action for [mediaId]; safe to call when nothing is in flight. */
    fun finish(mediaId: Long) {
        inFlight.remove(mediaId)
    }

    /** Allocates and records the next refresh ticket for [mediaId] under [loadGeneration]. */
    fun nextRefresh(mediaId: Long, loadGeneration: Long): RefreshTicket {
        val nextOperation = (refreshStates[mediaId]?.operation ?: 0L) + 1L
        val ticket = RefreshTicket(
            mediaId = mediaId,
            operation = nextOperation,
            loadGeneration = loadGeneration,
        )
        refreshStates[mediaId] = RefreshState(operation = nextOperation, ticket = ticket)
        return ticket
    }

    /** True only when [ticket] is still the latest refresh ticket recorded for its media id. */
    fun isLatest(ticket: RefreshTicket): Boolean = refreshStates[ticket.mediaId]?.ticket == ticket
}
