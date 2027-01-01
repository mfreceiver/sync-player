package cn.vectory.syncplayer.imageviewer

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewerShareGuardTest {
    private val slotA = ImageSlotKey(imageId = 1L, generation = 1L)
    private val slotB = ImageSlotKey(imageId = 2L, generation = 1L)
    private val slotAReloaded = ImageSlotKey(imageId = 1L, generation = 2L)

    @Test fun beginThenCurrentMatchesTokenAndSlot() {
        val guard = ViewerShareGuard()
        val token = guard.begin(slotA)
        assertTrue(guard.isCurrent(token, slotA))
        assertFalse(guard.isCurrent(token + 1L, slotA))
        assertFalse(guard.isCurrent(token, slotB))
    }

    @Test fun switchFromAToBInvalidatesOldA() {
        val guard = ViewerShareGuard()
        val tokenA = guard.begin(slotA)
        val tokenB = guard.begin(slotB)
        assertFalse(guard.isCurrent(tokenA, slotA))
        assertTrue(guard.isCurrent(tokenB, slotB))
    }

    @Test fun returnToAInvalidatesOldAToken() {
        val guard = ViewerShareGuard()
        val oldTokenA = guard.begin(slotA)
        guard.begin(slotB)
        val newTokenA = guard.begin(slotA)
        assertFalse(guard.isCurrent(oldTokenA, slotA))
        assertTrue(guard.isCurrent(newTokenA, slotA))
    }

    @Test fun sameImageIdWithNewGenerationInvalidatesReload() {
        val guard = ViewerShareGuard()
        val reloadToken = guard.begin(slotA)
        val currentToken = guard.begin(slotAReloaded)
        assertFalse(guard.isCurrent(reloadToken, slotA))
        assertFalse(guard.isCurrent(reloadToken, slotAReloaded))
        assertTrue(guard.isCurrent(currentToken, slotAReloaded))
    }

    @Test fun invalidateRejectsOldTokenAndNextBeginDoesNotCollide() {
        val guard = ViewerShareGuard()
        val oldToken = guard.begin(slotA)
        guard.invalidate()
        assertFalse(guard.isCurrent(oldToken, slotA))
        val newToken = guard.begin(slotA)
        assertTrue(newToken > oldToken)
        assertFalse(guard.isCurrent(oldToken, slotA))
        assertTrue(guard.isCurrent(newToken, slotA))
    }

    @Test fun repeatedBeginsOnlyRecognizeLatestToken() {
        val guard = ViewerShareGuard()
        val first = guard.begin(slotA)
        val second = guard.begin(slotB)
        val third = guard.begin(slotA)
        assertFalse(guard.isCurrent(first, slotA))
        assertFalse(guard.isCurrent(second, slotB))
        assertTrue(guard.isCurrent(third, slotA))
    }

    @Test fun repeatedBeginsOnSameSlotOnlyRecognizeLatestToken() {
        val guard = ViewerShareGuard()
        val first = guard.begin(slotA)
        val second = guard.begin(slotA)
        assertFalse(guard.isCurrent(first, slotA))
        assertTrue(guard.isCurrent(second, slotA))
    }
}
