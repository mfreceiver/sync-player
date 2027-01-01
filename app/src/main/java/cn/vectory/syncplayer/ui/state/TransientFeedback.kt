package cn.vectory.syncplayer.ui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Manages a transient UI value (e.g. a snackbar or toast message) that auto-expires after a
 * timeout. Each [show] assigns a new monotonic token and cancels any pending expiry timer so a
 * newer value is never cleared by an older timer.
 *
 * [durationMs] must be positive for auto-expiry; when it is `<= 0` the value is still published
 * but no expiry timer is scheduled, so it stays until [clear] (or the next [show]).
 */
internal class TransientFeedback<T>(
    private val scope: CoroutineScope,
    private val publish: (T?) -> Unit,
) {
    private var currentToken = 0L
    private var timerJob: Job? = null

    fun show(value: T, durationMs: Long = 750L): Long {
        val token = ++currentToken
        timerJob?.cancel()
        publish(value)
        if (durationMs > 0L) {
            timerJob = scope.launch {
                delay(durationMs)
                if (currentToken == token) {
                    currentToken++
                    timerJob = null
                    publish(null)
                }
            }
        } else {
            timerJob = null
        }
        return token
    }

    fun clear() {
        currentToken++
        timerJob?.cancel()
        timerJob = null
        publish(null)
    }

    fun clearIfCurrent(token: Long) {
        if (currentToken == token) clear()
    }
}
