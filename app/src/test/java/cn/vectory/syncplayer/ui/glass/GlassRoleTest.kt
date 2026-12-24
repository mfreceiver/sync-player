package cn.vectory.syncplayer.ui.glass

import org.junit.Assert.assertTrue
import org.junit.Test

class GlassRoleTest {
    @Test fun opacityMaintainsMaterialHierarchy() {
        assertTrue(GlassRole.Card.lightOpacity in .40f.. .52f)
        assertTrue(GlassRole.Card.darkOpacity in .40f.. .52f)
        assertTrue(GlassRole.Floating.lightOpacity in .48f.. .52f)
        assertTrue(GlassRole.Floating.darkOpacity in .56f.. .60f)
        assertTrue(GlassRole.Modal.lightOpacity in .86f.. .92f)
        assertTrue(GlassRole.Modal.darkOpacity in .86f.. .92f)
        assertTrue(GlassRole.Viewer.darkOpacity >= .68f)
    }
}
