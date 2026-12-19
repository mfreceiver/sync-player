package cn.vectory.syncplayer.sync

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.data.repository.SyncSourceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

@HiltViewModel
class HostFingerprintViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    sources: SyncSourceRepository,
    relations: SyncRelationRepository,
) : ViewModel() {
    private val sourceId = savedStateHandle.get<Long>("sourceId")
    private val relationId = savedStateHandle.get<Long>("relationId")

    @OptIn(ExperimentalCoroutinesApi::class)
    val fingerprint = when {
        sourceId != null && sourceId > 0L -> sources.observeHostFingerprint(sourceId)
        relationId != null && relationId > 0L -> relations.getAllFlow()
            .map { rows -> rows.firstOrNull { it.id == relationId }?.syncSourceId }
            .distinctUntilChanged()
            .flatMapLatest { id -> id?.let(sources::observeHostFingerprint) ?: flowOf(null) }
        else -> flowOf(null)
    }.catch {
        if (it !is Exception || it is CancellationException) throw it
        emit(null)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
}
