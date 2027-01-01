package cn.vectory.syncplayer.playback.queue

/**
 * Parses a comma-separated queue id list from saved state, dropping blank or non-numeric entries while
 * preserving order and duplicates.
 */
internal fun parseSavedQueueIds(raw: String?): List<Long> {
    if (raw.isNullOrBlank()) return emptyList()
    return raw.split(',').mapNotNull { it.trim().toLongOrNull() }
}
