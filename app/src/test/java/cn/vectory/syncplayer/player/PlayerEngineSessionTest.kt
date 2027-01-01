package cn.vectory.syncplayer.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerEngineSessionTest {

    @Test
    fun `initial session is unbound and rejects eof`() {
        val session = PlayerEngineSession()
        assertNull(session.current)
        assertFalse(session.isCurrent(EngineBinding(1L, 1L)))
        assertFalse(session.tryAcceptEof(EngineBinding(1L, 1L)))
        assertFalse(session.tryAcceptEof(EngineBinding(1L, 0L)))
    }

    @Test
    fun `beginPrepare binds current with fresh epoch`() {
        val session = PlayerEngineSession()
        val binding = session.beginPrepare(7L)

        assertEquals(7L, binding.mediaId)
        assertEquals(binding, session.current)
        assertTrue(session.isCurrent(binding))
    }

    @Test
    fun `repeated prepare for same media allocates new epoch and invalidates old binding`() {
        val session = PlayerEngineSession()
        val first = session.beginPrepare(7L)
        val second = session.beginPrepare(7L)

        assertNotEquals(first.epoch, second.epoch)
        assertEquals(second, session.current)
        assertFalse(session.isCurrent(first))
        assertTrue(session.isCurrent(second))
    }

    @Test
    fun `switching media invalidates previous binding`() {
        val session = PlayerEngineSession()
        val first = session.beginPrepare(1L)
        val second = session.beginPrepare(2L)

        assertEquals(2L, second.mediaId)
        assertFalse(session.isCurrent(first))
        assertFalse(session.tryAcceptEof(first))
        assertTrue(session.tryAcceptEof(second))
    }

    @Test
    fun `eof is accepted only once per binding`() {
        val session = PlayerEngineSession()
        val binding = session.beginPrepare(5L)

        assertTrue(session.tryAcceptEof(binding))
        assertFalse(session.tryAcceptEof(binding))
    }

    @Test
    fun `new prepare resets eof acceptance for fresh binding`() {
        val session = PlayerEngineSession()
        val first = session.beginPrepare(5L)
        assertTrue(session.tryAcceptEof(first))

        val second = session.beginPrepare(5L)
        assertTrue(session.tryAcceptEof(second))
    }

    @Test
    fun `invalidate clears current and eof without resetting epoch`() {
        val session = PlayerEngineSession()
        val first = session.beginPrepare(3L)
        assertTrue(session.tryAcceptEof(first))

        session.invalidate()
        assertNull(session.current)
        assertFalse(session.isCurrent(first))
        assertFalse(session.tryAcceptEof(first))

        val second = session.beginPrepare(3L)
        assertTrue(second.epoch > first.epoch)
        assertTrue(session.tryAcceptEof(second))
    }

    @Test
    fun `late eof with stale epoch is rejected`() {
        val session = PlayerEngineSession()
        val first = session.beginPrepare(9L)
        val second = session.beginPrepare(9L)

        assertFalse(session.tryAcceptEof(first))
        assertTrue(session.tryAcceptEof(second))
        assertFalse(session.tryAcceptEof(first))
    }
}
