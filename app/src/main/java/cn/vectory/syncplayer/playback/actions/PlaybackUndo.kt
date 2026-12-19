package cn.vectory.syncplayer.playback.actions

import cn.vectory.syncplayer.domain.sync.SyncException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow

/** Viewer-facing contract for trash toggling and undo. Implemented by the single application-wide undo owner. */
interface PlaybackUndo {
    fun performTrashToggleNoGuard(
        videoItemId: Long,
        scope: CoroutineScope,
        errorFlow: MutableStateFlow<String?>,
        onSuccess: () -> Unit = {}
    )
    suspend fun undo(expectedId: Long? = null): UndoResult
}

/** Result of an undo attempt. */
sealed class UndoResult {
    data object Success : UndoResult()
    data class Failed(val error: SyncException) : UndoResult()
    data object NothingToUndo : UndoResult()
}
