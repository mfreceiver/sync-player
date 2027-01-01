package cn.vectory.syncplayer.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.media3.exoplayer.ExoPlayer
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.provider.MediaUris

/**
 * Media load: asks the ViewModel for the requested id, then prepares the engine once the
 * entity arrives.
 *
 * The first effect keys on the id only. The second keys on the WHOLE entity — any field
 * change re-runs the reset + prepare pair, exactly as the inline effect did.
 *
 * [onBeforePrepare] runs first: it resets the seek-commit session for the new media.
 * [inForeground] is evaluated when the effect runs, so the lifecycle is read at prepare
 * time rather than at composition time.
 *
 * [session] carries the [PlayerScreen] states this effect writes ([PlayerSessionState.currentMediaId])
 * and reads ([PlayerSessionState.pendingAutoplay]); the states themselves stay declared in
 * [PlayerScreen].
 */
@Composable
internal fun PlayerMediaLoadEffects(
    viewModel: PlayerViewModel,
    exoPlayer: ExoPlayer,
    videoItemId: Long,
    videoItem: VideoItemEntity?,
    canPrepare: Boolean,
    onBeforePrepare: () -> Unit,
    inForeground: () -> Boolean,
    session: PlayerSessionState,
) {
    LaunchedEffect(videoItemId) {
        viewModel.loadInitialVideo(videoItemId)
    }

    LaunchedEffect(videoItem, canPrepare) {
        if (!canPrepare) return@LaunchedEffect
        val item = videoItem ?: return@LaunchedEffect
        onBeforePrepare()
        val mediaUri = MediaUris.mediaUri(item.id)
        session.engineSession.beginPrepare(item.id)
        session.currentMediaId.value = item.id
        val restorePosition = viewModel.consumeRestorePosition(item.id)
        val isForeground = inForeground()
        preparePlayerForMedia(
            player = exoPlayer,
            mediaUri = mediaUri,
            restorePosition = restorePosition,
            shouldPlay = session.pendingAutoplay.value && isForeground,
        )
    }
}
