package cn.vectory.syncplayer.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileSelectionTest {
    @Test fun selectInvertAndRetainRespectVisibleItems() {
        val initial = FileSelection(setOf(1, 4))
        assertEquals(setOf(1, 2, 3, 4), initial.selectAll(listOf(1, 2, 3)).selected)
        assertEquals(setOf(2, 3, 4), initial.invert(listOf(1, 2, 3)).selected)
        assertEquals(setOf(1), initial.retain(listOf(1, 2, 3)).selected)
    }

    @Test fun explicitSelectionModeRemainsActiveWithoutSelectedFiles() {
        val state = FileSelectionUi()
        state.visible = listOf(1L, 2L)
        state.start()
        assertTrue(state.active)
        state.toggle(1L)
        state.toggle(1L)
        assertTrue(state.active)
        assertEquals(emptySet<Long>(), state.value.selected)
        state.start(2L)
        assertEquals(setOf(2L), state.value.selected)
        state.clear()
        assertFalse(state.active)
        assertEquals(emptySet<Long>(), state.value.selected)
    }

    @Test fun dragRangeWorksInBothDirectionsAndIgnoresMissingKeys() {
        val selection = FileSelection(setOf(4))
        val visible = listOf(1, 2, 3, 4)
        assertEquals(setOf(2, 3, 4), selection.selectRange(visible, 4, 2, true).selected)
        assertEquals(emptySet<Int>(), selection.selectRange(visible, 2, 4, false).selected)
        assertEquals(selection, selection.selectRange(visible, 5, 2, true))
    }
}
