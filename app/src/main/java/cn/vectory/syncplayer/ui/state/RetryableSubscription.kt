package cn.vectory.syncplayer.ui.state

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.update

internal sealed interface SubscriptionState<out T> {
    data object Loading : SubscriptionState<Nothing>
    data class Ready<T>(val data: T) : SubscriptionState<T>
    data object Failed : SubscriptionState<Nothing>
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class RetryableSubscription<T>(scope: CoroutineScope, subscribe: () -> Flow<T>) {
    private val attempt = MutableStateFlow(0)
    val state: StateFlow<SubscriptionState<T>> = attempt.flatMapLatest {
        flow<SubscriptionState<T>> {
            emit(SubscriptionState.Loading)
            subscribe().collect { emit(SubscriptionState.Ready(it)) }
        }.catch { failure ->
            if (failure !is Exception || failure is CancellationException) throw failure
            emit(SubscriptionState.Failed)
        }
    }.stateIn(scope, SharingStarted.Lazily, SubscriptionState.Loading)

    fun retry() {
        attempt.update { it + 1 }
    }
}
