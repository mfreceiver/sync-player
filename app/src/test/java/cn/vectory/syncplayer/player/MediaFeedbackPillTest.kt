package cn.vectory.syncplayer.player

import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.ui.components.MediaFeedbackTokens
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaFeedbackPillTest {

    @Test
    fun `resolveMediaFeedbackAlpha returns translucent fill by default and opaque when reduced`() {
        assertEquals(0.64f, MediaFeedbackTokens.resolveMediaFeedbackAlpha(false), 0.0001f)
        assertEquals(1.0f, MediaFeedbackTokens.resolveMediaFeedbackAlpha(true), 0.0001f)
    }

    @Test
    fun `resolveTopFeedbackOffset handles hidden, measured, zero, and legacy sentinel heights`() {
        assertEquals(
            12.dp,
            MediaFeedbackTokens.resolveTopFeedbackOffset(controlsVisible = false, topBarHeightPx = 160, density = 2f),
        )
        assertEquals(
            98.dp,
            MediaFeedbackTokens.resolveTopFeedbackOffset(controlsVisible = true, topBarHeightPx = 180, density = 2f),
        )
        assertEquals(
            12.dp,
            MediaFeedbackTokens.resolveTopFeedbackOffset(controlsVisible = true, topBarHeightPx = 0, density = 2f),
        )
        assertEquals(
            64.dp,
            MediaFeedbackTokens.resolveTopFeedbackOffset(controlsVisible = true, topBarHeightPx = -1, density = 2f),
        )
    }

    @Test
    fun `resolvePlayerSnackbarBottomOffsetPx avoids chrome, minimized line, and nav bar without double counting`() {
        assertEquals(
            216,
            resolvePlayerSnackbarBottomOffsetPx(
                bottomChromeHeightPx = 200,
                hasMinimizedProgress = false,
                navBottomPx = 60,
                minProgressLinePx = 2,
                barGapPx = 16,
            ),
        )
        assertEquals(
            76,
            resolvePlayerSnackbarBottomOffsetPx(
                bottomChromeHeightPx = 0,
                hasMinimizedProgress = true,
                navBottomPx = 60,
                minProgressLinePx = 2,
                barGapPx = 16,
            ),
        )
        assertEquals(
            18,
            resolvePlayerSnackbarBottomOffsetPx(
                bottomChromeHeightPx = 0,
                hasMinimizedProgress = true,
                navBottomPx = 0,
                minProgressLinePx = 2,
                barGapPx = 16,
            ),
        )
        assertEquals(
            76,
            resolvePlayerSnackbarBottomOffsetPx(
                bottomChromeHeightPx = 40,
                hasMinimizedProgress = false,
                navBottomPx = 60,
                minProgressLinePx = 2,
                barGapPx = 16,
            ),
        )
    }

    @Test
    fun `resolveDoubleTapRippleRadius scales with short edge and caps at max radius`() {
        assertEquals(28f, resolveDoubleTapRippleRadius(300f, 200f, 128f), 0.001f)
        assertEquals(128f, resolveDoubleTapRippleRadius(1080f, 1920f, 128f), 0.001f)
        assertEquals(0f, resolveDoubleTapRippleRadius(0f, 200f, 128f), 0.001f)
        assertEquals(0f, resolveDoubleTapRippleRadius(-10f, 200f, 128f), 0.001f)
    }

    @Test
    fun `top feedback budget helpers degrade transient pill and clamp single pill`() {
        assertEquals(
            420,
            resolveBottomOccupiedTopPx(
                PlayerBottomOccupiedInputs(
                    heightPx = 720,
                    navBottomPx = 48,
                    bottomChromeHeightPx = 220,
                    minimizedHeightPx = 0,
                    snackHeightPx = 64,
                    snackBottomOffsetPx = 236,
                ),
            ),
        )
        assertEquals(false, shouldPlaceTopTransientPill(80, 80, 12, 160))
        assertEquals(true, shouldPlaceTopTransientPill(80, 80, 12, 172))
        assertEquals(true, shouldPlaceTopTransientPill(0, 80, 12, 40))
        assertEquals(false, shouldPlaceTopTransientPill(80, 0, 12, 160))
        assertEquals(220, resolveTopFeedbackPlacedYPx(260, 80, 300))
        assertEquals(0, resolveTopFeedbackPlacedYPx(120, 180, 100))
    }
}
