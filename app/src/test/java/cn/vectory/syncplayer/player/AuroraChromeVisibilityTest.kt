package cn.vectory.syncplayer.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AuroraChromeVisibilityTest {

    @Test
    fun `only one progress representation is visible for each controls and seek state`() {
        listOf(false, true).forEach { controls ->
            SeekSource.entries.forEach { source ->
                val result = resolveAuroraChromeVisibility(controls, source)
                assertEquals(controls, result.showControlRow)
                assertEquals(controls || source != SeekSource.NONE, result.showProgressZone)
                assertEquals(!result.showProgressZone, result.showMinimizedProgress)
            }
        }
    }

    @Test
    fun `hidden controls gesture seek keeps active progress`() {
        val result = resolveAuroraChromeVisibility(
            showControls = false,
            seekSource = SeekSource.GESTURE,
        )

        assertFalse(result.showControlRow)
        assertTrue(result.showProgressZone)
        assertFalse(result.showMinimizedProgress)
    }
}
