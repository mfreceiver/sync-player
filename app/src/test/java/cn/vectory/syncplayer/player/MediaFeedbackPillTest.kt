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
    fun `resolveTopFeedbackOffset stays fixed when hidden or below standard height and clears taller bars`() {
        assertEquals(
            64.dp,
            MediaFeedbackTokens.resolveTopFeedbackOffset(controlsVisible = false, topBarHeightPx = 160, density = 2f),
        )
        assertEquals(
            98.dp,
            MediaFeedbackTokens.resolveTopFeedbackOffset(controlsVisible = true, topBarHeightPx = 180, density = 2f),
        )
        assertEquals(
            64.dp,
            MediaFeedbackTokens.resolveTopFeedbackOffset(controlsVisible = true, topBarHeightPx = 80, density = 2f),
        )
        assertEquals(
            64.dp,
            MediaFeedbackTokens.resolveTopFeedbackOffset(controlsVisible = true, topBarHeightPx = 0, density = 2f),
        )
        assertEquals(
            64.dp,
            MediaFeedbackTokens.resolveTopFeedbackOffset(controlsVisible = true, topBarHeightPx = -1, density = 2f),
        )
    }

    @Test
    fun `resolveTopAnchorYPx keeps fixed clearance and remembers taller bar height across hide and inset changes`() {
        // Hidden before any measurement uses fixedTopOffsetPx above safeTopPx.
        assertEquals(
            160,
            MediaFeedbackTokens.resolveTopAnchorYPx(
                topBarBottomPx = 0,
                safeTopPx = 32,
                fixedTopOffsetPx = 128,
                barGapPx = 16,
            ),
        )
        // Standard bar (112px below safeTop) matches fixed offset (112 + 16 == 128).
        assertEquals(
            160,
            MediaFeedbackTokens.resolveTopAnchorYPx(
                topBarBottomPx = 144,
                safeTopPx = 32,
                fixedTopOffsetPx = 128,
                barGapPx = 16,
            ),
        )
        // Taller bar (140px below safeTop) clears immediately and remembers 140px when hidden.
        val cache = cn.vectory.syncplayer.ui.components.TopBarAnchorHeightCache()
        val remembered = cache.recordAndGet(topBarBottomPx = 172, safeTopPx = 32)
        assertEquals(140, remembered)
        assertEquals(
            188,
            MediaFeedbackTokens.resolveTopAnchorYPx(
                topBarBottomPx = 172,
                safeTopPx = 32,
                fixedTopOffsetPx = 128,
                barGapPx = 16,
                rememberedTopBarContentHeightPx = remembered,
            ),
        )
        assertEquals(
            188,
            MediaFeedbackTokens.resolveTopAnchorYPx(
                topBarBottomPx = 0,
                safeTopPx = 32,
                fixedTopOffsetPx = 128,
                barGapPx = 16,
                rememberedTopBarContentHeightPx = remembered,
            ),
        )
        // Inset shift keeps the cached relative bar height over the new safeTopPx.
        assertEquals(
            252,
            MediaFeedbackTokens.resolveTopAnchorYPx(
                topBarBottomPx = 0,
                safeTopPx = 96,
                fixedTopOffsetPx = 128,
                barGapPx = 16,
                rememberedTopBarContentHeightPx = remembered,
            ),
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
    fun `top feedback budget helpers degrade and skip strictly within single region`() {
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
        assertEquals(false, shouldPlaceTopTransientPill(0, 80, 12, 40))
        assertEquals(true, shouldPlaceTopTransientPill(0, 80, 12, 80))
        assertEquals(false, shouldPlaceTopTransientPill(80, 0, 12, 160))
    }

    @Test
    fun `resolveTopFeedbackPlacement enforces single region bounds and exact boundaries`() {
        fun inputs(h: Int, bottomTop: Int, speedH: Int, transientH: Int) = PlayerTopFeedbackInputs(
            heightPx = h,
            topBarBottomPx = 84,
            safeTopPx = 0,
            fixedTopOffsetPx = 100,
            barGapPx = 16,
            stackGapPx = 12,
            bottomOccupiedTopPx = bottomTop,
            speedHeightPx = speedH,
            transientHeightPx = transientH,
        )
        // Both present: both fit at exact boundary (available = 272 - 100 = 172 == 80 + 12 + 80).
        assertEquals(
            PlayerTopFeedbackPlacement(100, showSpeed = true, showTransient = true, activeGapPx = 12),
            resolveTopFeedbackPlacement(inputs(h = 544, bottomTop = 400, speedH = 80, transientH = 80)),
        )
        // Both present: only speed fits at exact boundary (available = 180 - 100 = 80 == 80).
        assertEquals(
            PlayerTopFeedbackPlacement(100, showSpeed = true, showTransient = false, activeGapPx = 0),
            resolveTopFeedbackPlacement(inputs(h = 360, bottomTop = 400, speedH = 80, transientH = 80)),
        )
        // Both present: neither fits (available = 79 < speed 80), even though transient alone fits.
        assertEquals(
            PlayerTopFeedbackPlacement(100, showSpeed = false, showTransient = false, activeGapPx = 0),
            resolveTopFeedbackPlacement(inputs(h = 358, bottomTop = 400, speedH = 80, transientH = 60)),
        )
        // Single transient: exact fit vs overflow.
        assertEquals(
            PlayerTopFeedbackPlacement(100, showSpeed = false, showTransient = true, activeGapPx = 0),
            resolveTopFeedbackPlacement(inputs(h = 320, bottomTop = 400, speedH = 0, transientH = 60)),
        )
        assertEquals(
            PlayerTopFeedbackPlacement(100, showSpeed = false, showTransient = false, activeGapPx = 0),
            resolveTopFeedbackPlacement(inputs(h = 318, bottomTop = 400, speedH = 0, transientH = 60)),
        )
        // Single speed: exact fit vs overflow.
        assertEquals(
            PlayerTopFeedbackPlacement(100, showSpeed = true, showTransient = false, activeGapPx = 0),
            resolveTopFeedbackPlacement(inputs(h = 360, bottomTop = 400, speedH = 80, transientH = 0)),
        )
        assertEquals(
            PlayerTopFeedbackPlacement(100, showSpeed = false, showTransient = false, activeGapPx = 0),
            resolveTopFeedbackPlacement(inputs(h = 358, bottomTop = 400, speedH = 80, transientH = 0)),
        )
        // Zero budget due to bottom clear bound (below midline).
        assertEquals(
            PlayerTopFeedbackPlacement(100, showSpeed = false, showTransient = false, activeGapPx = 0),
            resolveTopFeedbackPlacement(inputs(h = 800, bottomTop = 110, speedH = 40, transientH = 0)),
        )
    }
}
