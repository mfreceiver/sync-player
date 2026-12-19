package cn.vectory.syncplayer.domain.sync

/**
 * Structured, leak-free diagnostic detail for log statements (security red line #6):
 * [SyncException] → its [SyncErrorCode] name; anything else → the exception class simple
 * name. NEVER the throwable itself (its message/stack chain can carry paths, filenames,
 * ids or backend messages), NEVER ids/paths interpolated from the caller.
 */
internal fun safeErrorDetail(e: Throwable): String =
    (e as? SyncException)?.code?.name ?: e.javaClass.simpleName
