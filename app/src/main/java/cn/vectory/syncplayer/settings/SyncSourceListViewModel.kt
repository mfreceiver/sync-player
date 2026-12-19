package cn.vectory.syncplayer.settings

import cn.vectory.syncplayer.ui.state.RetryableSubscription
import cn.vectory.syncplayer.ui.state.SubscriptionState
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.syncplayer.data.repository.SyncSourceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
class SyncSourceListViewModel @Inject constructor(
    private val syncSourceRepository: SyncSourceRepository
) : ViewModel() {
    private val subscription = RetryableSubscription(viewModelScope, syncSourceRepository::getAllFlow)
    internal val loadState = subscription.state
    val sources = loadState
        .map { (it as? SubscriptionState.Ready)?.data.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    fun retry() = subscription.retry()
}
