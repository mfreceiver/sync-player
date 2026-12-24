package cn.vectory.syncplayer.ui.util

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

/** Main-thread guard shared by share entry points. */
internal class SharePreparation {
    var busy by mutableStateOf(false)
        private set
    private var job: Job? = null

    fun start(scope: CoroutineScope, onFailure: () -> Unit = {}, prepare: suspend () -> Boolean) {
        if (busy) return
        busy = true
        val launched = scope.launch(start = CoroutineStart.LAZY) {
            val success = try {
                prepare().also { coroutineContext.ensureActive() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (!success) onFailure()
        }
        job = launched
        launched.invokeOnCompletion { if (job === launched) busy = false }
        launched.start()
    }

    fun cancel() { job?.cancel() }
}
