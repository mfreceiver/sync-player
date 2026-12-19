package cn.vectory.syncplayer.settings

import cn.vectory.syncplayer.ui.state.RetryableSubscription
import cn.vectory.syncplayer.ui.state.SubscriptionState
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

@HiltViewModel
class SyncRelationListViewModel @Inject constructor(
    private val syncRelationRepository: SyncRelationRepository
) : ViewModel() {
    private val subscription = RetryableSubscription(viewModelScope, syncRelationRepository::getAllWithSourceFlow)
    internal val loadState = subscription.state
    val relationsWithSource = loadState
        .map { (it as? SubscriptionState.Ready)?.data.orEmpty() }
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    fun retry() = subscription.retry()
}
