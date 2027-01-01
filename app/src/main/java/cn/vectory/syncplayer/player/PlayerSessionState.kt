package cn.vectory.syncplayer.player

import androidx.compose.runtime.MutableState

/**
 * Mutable session values shared between [PlayerScreen] and its extracted effects. The states
 * themselves are declared (and remembered) in [PlayerScreen]; this holder only passes the
 * same [MutableState] objects down so every reader/writer sees one value.
 */
internal class PlayerSessionState(
    val currentMediaId: MutableState<Long?>,
    val pendingAutoplay: MutableState<Boolean>,
    val isExiting: MutableState<Boolean>,
    val engineSession: PlayerEngineSession,
)
