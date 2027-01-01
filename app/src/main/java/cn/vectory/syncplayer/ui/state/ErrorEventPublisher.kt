package cn.vectory.syncplayer.ui.state

import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/**
 * Publishes one-shot, sequence-numbered [ErrorEvent]s and supports seq-guarded clears.
 *
 * [legacyFlow] is a compatibility adapter for callers that still assign a nullable String to a
 * [MutableStateFlow]; every non-null assignment is routed through [show] so identical consecutive
 * messages still produce distinct [ErrorEvent]s.
 */
internal class ErrorEventPublisher(
    private val publish: (ErrorEvent?) -> Unit = {},
) {
    private val seq = AtomicLong(0L)
    private val publishVersion = AtomicLong(0L)
    private val _events = MutableStateFlow<ErrorEvent?>(null)
    val events: StateFlow<ErrorEvent?> = _events.asStateFlow()

    private val legacyState = MutableStateFlow<String?>(null)

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    val legacyFlow: MutableStateFlow<String?> = object : MutableStateFlow<String?> by legacyState {
        override var value: String?
            get() = legacyState.value
            set(value) {
                legacyState.value = value
                if (value != null) show(value)
            }
    }

    fun show(message: String) {
        val event = ErrorEvent(message, seq.incrementAndGet())
        emit(event)
    }

    fun clear(expectedSeq: Long? = null) {
        val current = _events.value
        if (expectedSeq == null || current?.seq == expectedSeq) {
            emit(null)
        }
    }

    private fun emit(event: ErrorEvent?) {
        val version = publishVersion.incrementAndGet()
        _events.value = event
        // Guard against re-entrant collectors that publish a newer event synchronously during
        // _events.value assignment, so an older call never overwrites the newer projection.
        if (publishVersion.get() == version) {
            publish(event)
        }
    }
}
