package cn.vectory.syncplayer.domain.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * [safeErrorDetail] produces diagnostic text for logs only (security red line #6):
 * a [SyncException] reduces to its [SyncErrorCode] name, anything else to the exception class
 * simple name. The throwable's message, path, host and cause chain never reach the output.
 */
class SafeErrorDetailTest {

    private val sentinel = "/secret/host/path"

    @Test
    fun `sync exception yields exactly its code name`() {
        val error = SyncException(
            code = SyncErrorCode.PATH_NOT_FOUND,
            operation = SyncOperation.DELETE,
            path = sentinel,
            host = "secret.invalid",
            cause = IllegalStateException("inner $sentinel")
        )

        val detail = safeErrorDetail(error)

        assertEquals(SyncErrorCode.PATH_NOT_FOUND.name, detail)
        assertFalse(detail.contains(sentinel))
        assertFalse(detail.contains("secret.invalid"))
    }

    @Test
    fun `other throwable yields only its class simple name`() {
        val error = RuntimeException(sentinel, IllegalStateException("inner $sentinel"))

        val detail = safeErrorDetail(error)

        assertEquals("RuntimeException", detail)
        assertFalse(detail.contains(sentinel))
        assertFalse(detail.contains("IllegalStateException"))
    }
}
