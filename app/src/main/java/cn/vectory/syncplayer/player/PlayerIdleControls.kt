package cn.vectory.syncplayer.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalAccessibilityManager
import kotlinx.coroutines.delay

/** Observe touches before the video view or controls consume them. Never consume a gesture here. */
@Composable
internal fun playerIdleModifier(state: PlayerUiState, blocked: Boolean, onTimeout: () -> Unit): Modifier {
    var touching by remember { mutableStateOf(false) }
    var interaction by remember { mutableIntStateOf(0) }
    val hide by rememberUpdatedState(onTimeout)
    val eligible = state.canAutoHideControls() && !blocked && !touching
    val timeout = LocalAccessibilityManager.current?.calculateRecommendedTimeoutMillis(
        3_000L, containsIcons = true, containsText = true, containsControls = true,
    ) ?: 3_000L
    LaunchedEffect(eligible, interaction, state.videoItem?.id, timeout) {
        if (eligible) {
            delay(timeout)
            if (!touching) hide()
        }
    }
    return Modifier.pointerInput(Unit) {
        try {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val pressed = event.changes.any { it.pressed }
                    if (touching && !pressed) interaction++
                    touching = pressed
                }
            }
        } finally {
            touching = false
        }
    }
}
