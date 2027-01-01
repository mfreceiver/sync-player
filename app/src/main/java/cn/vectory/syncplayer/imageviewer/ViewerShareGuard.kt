package cn.vectory.syncplayer.imageviewer

/**
 * Final identity guard executed right before a prepared image share is launched.
 *
 * Busy-state suppression and preparation Job cancellation are delegated to `SharePreparation`;
 * this guard only answers whether the currently active viewer slot still owns the share token
 * (decision #8). It prevents an old image from launching the system share sheet after the user
 * switched pages, reloaded, exited, or cancelled manually. A share sheet already handed to the
 * system cannot be revoked here.
 */
internal class ViewerShareGuard {
    private var nextToken = 0L
    private var activeToken: Long? = null
    private var activeSlot: ImageSlotKey? = null

    /** Starts a new share attempt for [slot] and returns its monotonic token. */
    fun begin(slot: ImageSlotKey): Long {
        val token = nextToken + 1L
        nextToken = token
        activeToken = token
        activeSlot = slot
        return token
    }

    /** Returns true only when both [token] and [slot] match the active share attempt. */
    fun isCurrent(token: Long, slot: ImageSlotKey): Boolean =
        activeToken == token && activeSlot == slot

    /** Invalidates the active attempt without resetting token monotonicity. */
    fun invalidate() {
        activeToken = null
        activeSlot = null
    }
}
