package cn.vectory.syncplayer.playback.queue

import java.util.Collections

/** Direction of an adjacent id lookup within a [MediaQueueSnapshot]. */
internal enum class QueueDirection { Previous, Next }

/** Result of resolving the neighbours of [currentId] inside a [MediaQueueSnapshot]. */
internal data class QueueNeighbors(
    val currentId: Long,
    val index: Int,
    val previousId: Long?,
    val nextId: Long?,
)

/**
 * Immutable snapshot of a media queue with a monotonically increasing revision.
 *
 * [ids] preserves the original order and any duplicate ids. An id maps to its first occurrence, matching
 * `List.indexOf` semantics, so duplicate entries never change which neighbours are reported.
 */
internal class MediaQueueSnapshot private constructor(
    val revision: Long,
    val ids: List<Long>,
) {
    private val indexById: Map<Long, Int> = buildMap {
        ids.forEachIndexed { index, id ->
            if (id !in this) put(id, index)
        }
    }

    /**
     * Returns a snapshot with [ids] applied. Equal content in the same order reuses this snapshot so its
     * revision stays unchanged; any change returns a new snapshot with revision incremented by one.
     */
    fun updated(ids: List<Long>): MediaQueueSnapshot {
        if (ids == this.ids) return this
        return MediaQueueSnapshot(revision + 1, Collections.unmodifiableList(ids.toList()))
    }

    /** Resolves the first occurrence of [currentId] and its immediate neighbours. */
    fun neighbors(currentId: Long): QueueNeighbors {
        val index = indexById[currentId] ?: return QueueNeighbors(currentId, -1, null, null)
        val previousId = if (index > 0) ids[index - 1] else null
        val nextId = if (index in 0 until ids.lastIndex) ids[index + 1] else null
        return QueueNeighbors(currentId, index, previousId, nextId)
    }

    /** Returns the id adjacent to [currentId] in [direction], or null when there is none. */
    fun adjacent(currentId: Long, direction: QueueDirection): Long? {
        val neighbors = neighbors(currentId)
        return when (direction) {
            QueueDirection.Previous -> neighbors.previousId
            QueueDirection.Next -> neighbors.nextId
        }
    }

    /** True when [targetId] is directly adjacent to [sourceId] in [direction]. */
    fun isAdjacent(
        sourceId: Long,
        targetId: Long,
        direction: QueueDirection,
    ): Boolean = adjacent(sourceId, direction) == targetId

    companion object {
        fun empty(): MediaQueueSnapshot = MediaQueueSnapshot(0L, emptyList())
    }
}
