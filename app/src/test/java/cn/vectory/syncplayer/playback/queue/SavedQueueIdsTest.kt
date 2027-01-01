package cn.vectory.syncplayer.playback.queue

import org.junit.Assert.assertEquals
import org.junit.Test

class SavedQueueIdsTest {

    @Test
    fun `null and blank input yields empty list`() {
        assertEquals(emptyList<Long>(), parseSavedQueueIds(null))
        assertEquals(emptyList<Long>(), parseSavedQueueIds(""))
        assertEquals(emptyList<Long>(), parseSavedQueueIds("   "))
        assertEquals(emptyList<Long>(), parseSavedQueueIds("\t\n"))
    }

    @Test
    fun `valid ids keep order and duplicates`() {
        assertEquals(listOf(1L, 2L, 3L), parseSavedQueueIds("1,2,3"))
        assertEquals(listOf(5L, 5L, 2L), parseSavedQueueIds("5,5,2"))
    }

    @Test
    fun `surrounding whitespace is trimmed`() {
        assertEquals(listOf(10L, 20L, 30L), parseSavedQueueIds(" 10 , 20 ,30 "))
    }

    @Test
    fun `letters and non-numeric tokens are dropped`() {
        assertEquals(emptyList<Long>(), parseSavedQueueIds("abc"))
        assertEquals(emptyList<Long>(), parseSavedQueueIds("abc,def"))
        assertEquals(listOf(1L, 3L), parseSavedQueueIds("1,abc,3"))
        assertEquals(listOf(2L), parseSavedQueueIds("1.5,2,999999999999999999999"))
    }

    @Test
    fun `empty segments from extra commas are ignored`() {
        assertEquals(emptyList<Long>(), parseSavedQueueIds(",,"))
        assertEquals(listOf(1L, 2L), parseSavedQueueIds(",1,,2,"))
        assertEquals(listOf(7L), parseSavedQueueIds("7"))
    }

    @Test
    fun `mixed invalid entries keep valid ids in original order`() {
        assertEquals(listOf(4L, -2L, 2L, 9L), parseSavedQueueIds(" 4 , x ,, -2 , 2, ,9 "))
    }
}
