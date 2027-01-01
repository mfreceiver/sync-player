package cn.vectory.syncplayer.player

import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.ui.components.MediaFeedbackTokens
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaFeedbackPillTest {

    @Test
    fun `resolveMediaFeedbackAlpha returns translucent fill by default and opaque when reduced`() {
        assertEquals(MediaFeedbackTokens.FillAlpha, MediaFeedbackTokens.resolveMediaFeedbackAlpha(false), 0.0001f)
        assertEquals(MediaFeedbackTokens.SolidAlpha, MediaFeedbackTokens.resolveMediaFeedbackAlpha(true), 0.0001f)
    }

    @Test
    fun `resolveTopFeedbackOffset handles hidden, measured, zero, and legacy sentinel heights`() {
        assertEquals(
            MediaFeedbackTokens.CompactTopMargin,
            MediaFeedbackTokens.resolveTopFeedbackOffset(controlsVisible = false, topBarHeightPx = 160, density = 2f),
        )
        assertEquals(
            90.dp + MediaFeedbackTokens.BarGap,
            MediaFeedbackTokens.resolveTopFeedbackOffset(controlsVisible = true, topBarHeightPx = 180, density = 2f),
        )
        assertEquals(
            MediaFeedbackTokens.CompactTopMargin,
            MediaFeedbackTokens.resolveTopFeedbackOffset(controlsVisible = true, topBarHeightPx = 0, density = 2f),
        )
        assertEquals(
            MediaFeedbackTokens.FallbackTopBarClearance + MediaFeedbackTokens.BarGap,
            MediaFeedbackTokens.resolveTopFeedbackOffset(controlsVisible = true, topBarHeightPx = -1, density = 2f),
        )
    }

    @Test
    fun `resolveDoubleTapRippleRadius scales with short edge and caps at max radius`() {
        assertEquals(28f, resolveDoubleTapRippleRadius(300f, 200f, 128f), 0.001f)
        assertEquals(128f, resolveDoubleTapRippleRadius(1080f, 1920f, 128f), 0.001f)
        assertEquals(0f, resolveDoubleTapRippleRadius(0f, 200f, 128f), 0.001f)
        assertEquals(0f, resolveDoubleTapRippleRadius(-10f, 200f, 128f), 0.001f)
    }
}
