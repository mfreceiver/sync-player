package cn.vectory.syncplayer.browser

/** Immutable selection of stable item keys. Operations are limited to the supplied visible keys. */
internal data class FileSelection<K>(val selected: Set<K> = emptySet()) {
    fun toggle(key: K): FileSelection<K> = copy(
        selected = if (key in selected) selected - key else selected + key
    )

    fun selectAll(visible: Collection<K>): FileSelection<K> = copy(selected = selected + visible)

    fun invert(visible: Collection<K>): FileSelection<K> {
        val keys = visible.toSet()
        return copy(selected = (selected - keys) + (keys - selected))
    }

    fun retain(visible: Collection<K>): FileSelection<K> = copy(selected = selected intersect visible.toSet())

    /** Apply one drag's chosen state to the inclusive range, independent of drag direction. */
    fun selectRange(visible: List<K>, start: K, end: K, select: Boolean): FileSelection<K> {
        val first = visible.indexOf(start)
        val last = visible.indexOf(end)
        if (first < 0 || last < 0) return this
        val range = visible.subList(minOf(first, last), maxOf(first, last) + 1).toSet()
        return copy(selected = if (select) selected + range else selected - range)
    }
}
