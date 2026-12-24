package cn.vectory.syncplayer.ui.components

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectoryQueryTest {
    @Test
    fun `failed child query can retry that path without querying siblings`() = runTest {
        val calls = mutableListOf<String>()
        var fail = true
        val load: suspend (String) -> List<DirectoryNode> = { path ->
            calls.add(path)
            check(!fail)
            listOf(DirectoryNode("child", "$path/child"))
        }
        assertEquals(DirectoryQueryResult.Failed, queryDirectory("parent", load))
        fail = false
        assertTrue(queryDirectory("parent", load) is DirectoryQueryResult.Success)
        assertEquals(listOf("parent", "parent"), calls)
    }

    @Test
    fun `failed root query retries root`() = runTest {
        var attempts = 0
        val load: suspend (String) -> List<DirectoryNode> = { path ->
            assertEquals("", path)
            attempts++
            check(attempts != 1)
            emptyList()
        }
        assertEquals(DirectoryQueryResult.Failed, queryDirectory("", load))
        assertEquals(DirectoryQueryResult.Success(emptyList()), queryDirectory("", load))
        assertEquals(2, attempts)
    }

    @Test
    fun `query propagates cancellation`() = runTest {
        var propagated = false
        try {
            queryDirectory("") { throw CancellationException() }
        } catch (_: CancellationException) {
            propagated = true
        }
        assertTrue(propagated)
    }
}
