package cn.vectory.syncplayer.sync

import android.content.Context
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.ui.util.formatFileSize
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * [ErrorMessageMapper] 契约测试。
 *
 * 断言点只有三类：`R.string.*` 资源 ID、枚举（[SyncErrorCode] / [RemoteBrowseError]）、
 * `Context.getString` 的调用参数——**不**断言任何用户文案（文案在 strings.xml，可随时改）。
 *
 * Context 用非 relaxed mock，每个资源 ID 解析为可区分的标记串 `res:<id>`：
 *  - 返回值等于标记串 ⇒ 走的是预期资源；
 *  - `verify { context.getString(...) }` ⇒ 恰好解析了该资源、且没有把 host / path /
 *    底层 `Throwable.message` 等敏感或无关文本作为格式化参数传进去。
 */
class ErrorMessageMapperTest {

    @Test
    fun failureCodesAreSharedAndCancellationPropagates() {
        assertEquals(SyncErrorCode.TIMEOUT, SocketTimeoutException().toSyncErrorCode())
        assertEquals(SyncErrorCode.UNKNOWN_HOST, UnknownHostException().toSyncErrorCode())
        assertEquals(SyncErrorCode.CONNECTION_REFUSED, ConnectException().toSyncErrorCode())
        assertEquals(SyncErrorCode.UNKNOWN, IllegalStateException().toSyncErrorCode())
        val cancellation = kotlinx.coroutines.CancellationException()
        try {
            cancellation.toSyncErrorCode()
            org.junit.Assert.fail("Cancellation must propagate")
        } catch (caught: kotlinx.coroutines.CancellationException) {
            org.junit.Assert.assertSame(cancellation, caught)
        }
    }


    private val context = mockk<Context>()

    /** 嵌入异常的 host 标记串：任何资源都不得把它作为格式化参数（凭证不泄漏）。 */
    private val hostMarker = "HOST-MARKER-nas.internal-7f3a"

    private val pathMarker = "/secret/relative/path"

    private fun marker(resId: Int) = "res:$resId"

    private fun stubStringResolver() {
        every { context.getString(any()) } answers { marker(firstArg()) }
        every { context.getString(any(), *anyVararg()) } answers { marker(firstArg()) }
    }

    /** 带参重载绝不能被调用：host / path / 底层 message 都不会作为格式化参数传出去。 */
    private fun verifyNoFormatArgsEver() {
        verify(exactly = 0) { context.getString(any(), *anyVararg()) }
    }

    // ---------------------------------------------------------------------
    // 期望表：错误码 → 资源（唯一的「真值来源」，测试只对照这张表）
    // ---------------------------------------------------------------------

    /**
     * `syncErrorMessage` 的完整映射（错误码 → 资源 ID）。
     *  - 三个网络错误码（UNKNOWN_HOST / CONNECTION_REFUSED / TIMEOUT）固定走**不含主机名**的通用资源；
     *  - INSUFFICIENT_SPACE 记的是不带字节数时的通用资源，带可用字节数时的详细资源见下方专门用例。
     */
    private val messageResources = mapOf(
        SyncErrorCode.NETWORK_UNAVAILABLE to R.string.sync_error_network_unavailable,
        SyncErrorCode.UNKNOWN_HOST to R.string.error_unknown_host_generic,
        SyncErrorCode.CONNECTION_REFUSED to R.string.error_connection_refused_generic,
        SyncErrorCode.TIMEOUT to R.string.error_connection_timeout_generic,
        SyncErrorCode.AUTHENTICATION_FAILED to R.string.sync_error_authentication_failed,
        SyncErrorCode.ACCESS_DENIED to R.string.sync_error_access_denied,
        SyncErrorCode.PATH_NOT_FOUND to R.string.relation_remote_path_not_found,
        SyncErrorCode.NOT_CONNECTED to R.string.sync_error_not_connected,
        SyncErrorCode.SCAN_INCOMPLETE to R.string.sync_error_scan_incomplete,
        SyncErrorCode.SCAN_QUARANTINE_BLOCKED to R.string.sync_quarantine_review_required,
        SyncErrorCode.DOWNLOAD_FAILED to R.string.sync_error_download_failed,
        SyncErrorCode.REMOTE_DELETE_FAILED to R.string.sync_error_remote_delete_failed,
        SyncErrorCode.INSUFFICIENT_SPACE to R.string.sync_error_insufficient_space_generic,
        SyncErrorCode.FINALIZE_FAILED to R.string.sync_error_finalize_failed,
        SyncErrorCode.STORAGE_ERROR to R.string.sync_error_storage_error,
        SyncErrorCode.THUMBNAIL_ERROR to R.string.sync_error_thumbnail_error,
        SyncErrorCode.DATABASE_ERROR to R.string.sync_error_database_error,
        SyncErrorCode.STORAGE_UNAVAILABLE to R.string.sync_error_storage_unavailable,
        SyncErrorCode.STORAGE_IO_TRANSIENT to R.string.sync_error_storage_io_transient,
        SyncErrorCode.KEY_UNAVAILABLE to R.string.sync_error_key_unavailable,
        SyncErrorCode.UNKNOWN to R.string.sync_error_unknown,
        SyncErrorCode.HOST_KEY_MISMATCH to R.string.sync_error_host_key_mismatch,
    )

    /** 曾把主机名格式化进文案的三个网络错误码。 */
    private val hostBearingCodes = setOf(
        SyncErrorCode.UNKNOWN_HOST,
        SyncErrorCode.CONNECTION_REFUSED,
        SyncErrorCode.TIMEOUT,
    )

    /**
     * 预览页 issue 场景的**改动前**映射（原 `SyncPreviewScreen.syncPreviewErrorResource` 的 `when`，逐码抄录）。
     * 真相表落地后 [syncPreviewErrorResource] 只是委托，这张表钉住「没有任何码在两个场景之间搬家」：
     * 两个场景的文案差异是有意的——网络类五个码在预览列表合并成一条 `sync_preview_issue_network`。
     */
    private val previewIssueResources = mapOf(
        SyncErrorCode.NETWORK_UNAVAILABLE to R.string.sync_preview_issue_network,
        SyncErrorCode.UNKNOWN_HOST to R.string.sync_preview_issue_network,
        SyncErrorCode.CONNECTION_REFUSED to R.string.sync_preview_issue_network,
        SyncErrorCode.TIMEOUT to R.string.sync_preview_issue_network,
        SyncErrorCode.AUTHENTICATION_FAILED to R.string.sync_preview_issue_auth,
        SyncErrorCode.ACCESS_DENIED to R.string.sync_error_access_denied,
        SyncErrorCode.PATH_NOT_FOUND to R.string.sync_preview_issue_path,
        SyncErrorCode.NOT_CONNECTED to R.string.sync_preview_issue_network,
        SyncErrorCode.SCAN_INCOMPLETE to R.string.sync_error_scan_incomplete,
        SyncErrorCode.SCAN_QUARANTINE_BLOCKED to R.string.sync_quarantine_review_required,
        SyncErrorCode.DOWNLOAD_FAILED to R.string.sync_error_download_failed,
        SyncErrorCode.REMOTE_DELETE_FAILED to R.string.sync_error_remote_delete_failed,
        SyncErrorCode.INSUFFICIENT_SPACE to R.string.sync_preview_issue_insufficient_space,
        SyncErrorCode.FINALIZE_FAILED to R.string.sync_preview_issue_storage,
        SyncErrorCode.STORAGE_ERROR to R.string.sync_preview_issue_storage,
        SyncErrorCode.THUMBNAIL_ERROR to R.string.sync_error_thumbnail_error,
        SyncErrorCode.DATABASE_ERROR to R.string.sync_preview_issue_database,
        SyncErrorCode.STORAGE_UNAVAILABLE to R.string.sync_preview_issue_volume_unavailable,
        SyncErrorCode.STORAGE_IO_TRANSIENT to R.string.sync_preview_issue_storage_io,
        SyncErrorCode.KEY_UNAVAILABLE to R.string.sync_preview_issue_key_unavailable,
        SyncErrorCode.UNKNOWN to R.string.sync_preview_issue_unknown,
        // S1：主机密钥不匹配在两个场景共用同一条专属文案——恢复步骤（重新信任）对两处都成立，
        // 合并进网络类会把一个安全拦截降格成「检查网络」。
        SyncErrorCode.HOST_KEY_MISMATCH to R.string.sync_error_host_key_mismatch,
    )

    // ---------------------------------------------------------------------
    // 期望表自身完整性
    // ---------------------------------------------------------------------

    @Test
    fun `expectation tables cover every sync error code exactly once`() {
        for (table in listOf(messageResources, previewIssueResources)) {
            assertEquals(SyncErrorCode.entries.toSet(), table.keys)
            assertEquals(SyncErrorCode.entries.size, table.size)
        }
    }

    // ---------------------------------------------------------------------
    // 真相表 syncErrorResources — code × scene → resource
    // ---------------------------------------------------------------------

    @Test
    fun `truth table has a non-zero resource in both scenes for every code`() {
        for (code in SyncErrorCode.entries) {
            val res = syncErrorResources(code)
            assertTrue("$code message", res.message != 0)
            assertTrue("$code previewIssue", res.previewIssue != 0)
        }
    }

    @Test
    fun `truth table rows equal the pre-change mapping of both scenes`() {
        for (code in SyncErrorCode.entries) {
            val res = syncErrorResources(code)
            assertEquals("$code message", messageResources.getValue(code), res.message)
            assertEquals("$code previewIssue", previewIssueResources.getValue(code), res.previewIssue)
        }
    }

    @Test
    fun `syncPreviewErrorResource delegates to the truth table`() {
        for (code in SyncErrorCode.entries) {
            assertEquals("$code", syncErrorResources(code).previewIssue, syncPreviewErrorResource(code))
        }
    }

    // ---------------------------------------------------------------------
    // syncErrorMessage — 按错误码 → 资源
    // ---------------------------------------------------------------------

    @Test
    fun `every code resolves via its own resource and never formats host or path into it`() {
        stubStringResolver()

        for (code in SyncErrorCode.entries) {
            val e = SyncException(code, SyncOperation.SCAN, host = hostMarker, path = pathMarker)
            assertEquals("$code", marker(messageResources.getValue(code)), syncErrorMessage(e, context))
            verify(exactly = 1) { context.getString(messageResources.getValue(code)) }
        }

        // 所有码全部走无参重载：host / path 都没有作为格式化参数传出去
        verifyNoFormatArgsEver()
    }

    @Test
    fun `host bearing codes resolve to the generic resource whatever host is embedded`() {
        stubStringResolver()

        for (code in hostBearingCodes) {
            val generic = messageResources.getValue(code)
            val embedded = listOf(hostMarker, "", "   ")
            for (host in embedded) {
                val e = SyncException(code, SyncOperation.CONNECT, host = host)
                assertEquals("$code host=<$host>", marker(generic), syncErrorMessage(e, context))
            }
            val withoutHost = SyncException(code, SyncOperation.CONNECT)
            assertEquals("$code without host", marker(generic), syncErrorMessage(withoutHost, context))
            verify(exactly = embedded.size + 1) { context.getString(generic) }
        }

        verifyNoFormatArgsEver()
    }

    @Test
    fun `stdlib network exceptions resolve to the generic resources of their sync codes`() {
        stubStringResolver()
        val cases = listOf(
            SocketTimeoutException("timed out") to R.string.error_connection_timeout_generic,
            UnknownHostException("nope") to R.string.error_unknown_host_generic,
            ConnectException("refused") to R.string.error_connection_refused_generic,
        )

        for ((e, generic) in cases) {
            assertEquals(marker(generic), syncErrorMessage(e, context))
            verify(exactly = 1) { context.getString(generic) }
        }

        // stdlib 异常的 message（"timed out" / "nope" / "refused"）绝不能进入 getString 参数
        verifyNoFormatArgsEver()
    }

    @Test
    fun `unrecognized throwable resolves to the unknown resource without leaking its message`() {
        stubStringResolver()
        val e = IllegalStateException("DEFINITELY_NOT_A_RESOURCE_STRING_42")

        val message = syncErrorMessage(e, context)

        assertEquals(marker(R.string.sync_error_unknown), message)
        verify(exactly = 1) { context.getString(R.string.sync_error_unknown) }
        verifyNoFormatArgsEver()
    }

    @Test
    fun `sync code wins over a stdlib network cause type`() {
        stubStringResolver()
        val e = SyncException(
            SyncErrorCode.DOWNLOAD_FAILED, SyncOperation.DOWNLOAD,
            host = hostMarker, cause = SocketTimeoutException("timed out"),
        )

        assertEquals(marker(R.string.sync_error_download_failed), syncErrorMessage(e, context))

        verify(exactly = 1) { context.getString(R.string.sync_error_download_failed) }
        verifyNoFormatArgsEver()
    }

    // ---------------------------------------------------------------------
    // INSUFFICIENT_SPACE — 带字节数 / 不带字节数
    // ---------------------------------------------------------------------

    @Test
    fun `insufficient space with byte counts formats need then available into the detailed resource`() {
        stubStringResolver()
        val need = 5L shl 30
        val have = 1L shl 20
        val e = SyncException(
            SyncErrorCode.INSUFFICIENT_SPACE, SyncOperation.DOWNLOAD,
            expectedBytes = need, availableBytes = have, host = hostMarker,
        )

        val message = syncErrorMessage(e, context)

        assertEquals(marker(R.string.sync_error_insufficient_space), message)
        val needText = formatFileSize(need)
        val haveText = formatFileSize(have)
        verify(exactly = 1) { context.getString(R.string.sync_error_insufficient_space, needText, haveText) }
        verify(exactly = 0) { context.getString(R.string.sync_error_insufficient_space_generic) }
        // 参数只有两个格式化后的字节数：host 不参与
        verify(exactly = 0) { context.getString(any(), hostMarker) }
        verify(exactly = 0) { context.getString(any(), any(), any(), any()) }
    }

    @Test
    fun `insufficient space without usable byte counts uses the generic resource`() {
        stubStringResolver()
        val op = SyncOperation.DOWNLOAD
        val cases = listOf(
            SyncException(SyncErrorCode.INSUFFICIENT_SPACE, op),
            SyncException(SyncErrorCode.INSUFFICIENT_SPACE, op, expectedBytes = 0, availableBytes = 1L shl 20),
            SyncException(SyncErrorCode.INSUFFICIENT_SPACE, op, expectedBytes = 5L, availableBytes = -1),
            SyncException(SyncErrorCode.INSUFFICIENT_SPACE, op, expectedBytes = 5L),
            SyncException(SyncErrorCode.INSUFFICIENT_SPACE, op, availableBytes = 5L),
        )

        for (e in cases) {
            assertEquals(marker(R.string.sync_error_insufficient_space_generic), syncErrorMessage(e, context))
        }

        verify(exactly = cases.size) { context.getString(R.string.sync_error_insufficient_space_generic) }
        verify(exactly = 0) { context.getString(R.string.sync_error_insufficient_space, any(), any()) }
        verifyNoFormatArgsEver()
    }

    // ---------------------------------------------------------------------
    // classifyRemoteError — 只产出枚举
    // ---------------------------------------------------------------------

    @Test
    fun `classifyRemoteError maps sync codes onto the coarse browse error enum`() {
        val browse = SyncOperation.BROWSE
        val timeoutCodes = listOf(SyncErrorCode.TIMEOUT, SyncErrorCode.UNKNOWN_HOST, SyncErrorCode.NETWORK_UNAVAILABLE)
        assertEquals(
            RemoteBrowseError.PATH_NOT_FOUND,
            classifyRemoteError(SyncException(SyncErrorCode.PATH_NOT_FOUND, browse)),
        )
        for (code in timeoutCodes) {
            assertEquals("$code", RemoteBrowseError.TIMEOUT, classifyRemoteError(SyncException(code, browse)))
        }
        // S1：安全拦截必须与通用失败区分开——浏览弹窗要给出「重新信任」的恢复指引。
        assertEquals(
            RemoteBrowseError.HOST_KEY_MISMATCH,
            classifyRemoteError(SyncException(SyncErrorCode.HOST_KEY_MISMATCH, browse)),
        )
        val coarseCodes = timeoutCodes + SyncErrorCode.PATH_NOT_FOUND + SyncErrorCode.HOST_KEY_MISMATCH
        for (code in SyncErrorCode.entries) {
            if (code in coarseCodes) continue
            assertEquals("$code", RemoteBrowseError.OTHER, classifyRemoteError(SyncException(code, browse)))
        }
    }

    @Test
    fun `classifyRemoteError maps stdlib exceptions by type and never by message text`() {
        assertEquals(RemoteBrowseError.TIMEOUT, classifyRemoteError(SocketTimeoutException("timed out")))
        assertEquals(RemoteBrowseError.TIMEOUT, classifyRemoteError(UnknownHostException("nope")))
        assertEquals(RemoteBrowseError.OTHER, classifyRemoteError(ConnectException("connection refused")))
        // 文案里出现 "timeout"/"unknown host" 字样也不得影响分类
        val misleading = RuntimeException("java.net.SocketTimeoutException: Timeout")
        assertEquals(RemoteBrowseError.OTHER, classifyRemoteError(misleading))
        assertEquals(RemoteBrowseError.OTHER, classifyRemoteError(RuntimeException()))
        assertEquals(RemoteBrowseError.OTHER, classifyRemoteError(IllegalStateException("UnknownHostException")))
    }

    @Test
    fun `classifyRemoteError prefers the sync code over a stdlib cause type`() {
        val browse = SyncOperation.BROWSE
        val notFound = SyncException(SyncErrorCode.PATH_NOT_FOUND, browse, cause = SocketTimeoutException("timed out"))
        assertEquals(RemoteBrowseError.PATH_NOT_FOUND, classifyRemoteError(notFound))

        val other = SyncException(SyncErrorCode.DOWNLOAD_FAILED, browse, cause = UnknownHostException("nope"))
        assertEquals(RemoteBrowseError.OTHER, classifyRemoteError(other))
    }
}
