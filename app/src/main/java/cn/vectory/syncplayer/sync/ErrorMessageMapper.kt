package cn.vectory.syncplayer.sync

import android.content.Context
import androidx.annotation.StringRes
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.ui.util.formatFileSize
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Classifies a remote-browse failure into a coarse [RemoteBrowseError].
 *
 * Classification reads `(e as? SyncException)?.code` (the throw site already classified
 * the underlying cause) plus stdlib exception types. Substring-matching of the thrown
 * message is intentionally NOT used — [SyncException] carries no message text, and
 * relying on prose would be fragile across locales/libraries.
 */
fun classifyRemoteError(e: Throwable): RemoteBrowseError {
    val code = (e as? SyncException)?.code
    return when {
        code == SyncErrorCode.HOST_KEY_MISMATCH -> RemoteBrowseError.HOST_KEY_MISMATCH
        code == SyncErrorCode.PATH_NOT_FOUND -> RemoteBrowseError.PATH_NOT_FOUND
        code == SyncErrorCode.TIMEOUT ||
            code == SyncErrorCode.UNKNOWN_HOST ||
            code == SyncErrorCode.NETWORK_UNAVAILABLE -> RemoteBrowseError.TIMEOUT
        e is SocketTimeoutException -> RemoteBrowseError.TIMEOUT
        e is UnknownHostException -> RemoteBrowseError.TIMEOUT
        e is ConnectException -> RemoteBrowseError.OTHER
        else -> RemoteBrowseError.OTHER
    }
}

enum class RemoteBrowseError {
    PATH_NOT_FOUND,
    TIMEOUT,
    OTHER,
    /**
     * 服务器主机密钥与已信任的指纹不一致（[SyncErrorCode.HOST_KEY_MISMATCH]）：连接被安全拦截，
     * 浏览失败的文案不能落回「操作失败，请重试」。
     */
    HOST_KEY_MISMATCH
}

/**
 * 错误码 × 展现场景 → 字符串资源的单一真相表（[syncErrorResources] 的一行）。
 * 两个场景的文案差异是有意的（预览列表 vs 提示文案），不要合并：
 *  - [message]：toast / dialog / snackbar 文案，由 [syncErrorMessage] 解析；
 *  - [previewIssue]：预览页 issue 列表文案，预览页由 [syncPreviewErrorResource] 解析，
 *    `settings.StorageManagementScreen` 直接取 [SyncErrorResources.previewIssue]（不再引用预览页文件）。
 *
 * 表里的资源都不带格式化参数、也不嵌入主机名（[SyncException.host] 只是结构化诊断数据，
 * 凭证不泄漏：用户可见文案不暴露主机）；[syncErrorMessage] 里唯一有记录的例外是带字节数的
 * INSUFFICIENT_SPACE。
 */
internal data class SyncErrorResources(@StringRes val message: Int, @StringRes val previewIssue: Int)

/**
 * 错误码 → 资源的唯一映射：每个 [SyncErrorCode] 恰好一行，`when` 穷尽且没有 `else`
 * （新增错误码时编译器会要求补行，而不是静默落到通用文案）。
 */
internal fun syncErrorResources(code: SyncErrorCode): SyncErrorResources = when (code) {
    SyncErrorCode.NETWORK_UNAVAILABLE ->
        SyncErrorResources(R.string.sync_error_network_unavailable, R.string.sync_preview_issue_network)
    SyncErrorCode.UNKNOWN_HOST ->
        SyncErrorResources(R.string.error_unknown_host_generic, R.string.sync_preview_issue_network)
    SyncErrorCode.CONNECTION_REFUSED ->
        SyncErrorResources(R.string.error_connection_refused_generic, R.string.sync_preview_issue_network)
    SyncErrorCode.TIMEOUT ->
        SyncErrorResources(R.string.error_connection_timeout_generic, R.string.sync_preview_issue_network)
    SyncErrorCode.AUTHENTICATION_FAILED ->
        SyncErrorResources(R.string.sync_error_authentication_failed, R.string.sync_preview_issue_auth)
    SyncErrorCode.ACCESS_DENIED ->
        SyncErrorResources(R.string.sync_error_access_denied, R.string.sync_error_access_denied)
    SyncErrorCode.PATH_NOT_FOUND ->
        SyncErrorResources(R.string.relation_remote_path_not_found, R.string.sync_preview_issue_path)
    SyncErrorCode.NOT_CONNECTED ->
        SyncErrorResources(R.string.sync_error_not_connected, R.string.sync_preview_issue_network)
    SyncErrorCode.SCAN_INCOMPLETE ->
        SyncErrorResources(R.string.sync_error_scan_incomplete, R.string.sync_error_scan_incomplete)
    SyncErrorCode.SCAN_QUARANTINE_BLOCKED ->
        SyncErrorResources(R.string.sync_quarantine_review_required, R.string.sync_quarantine_review_required)
    SyncErrorCode.DOWNLOAD_FAILED ->
        SyncErrorResources(R.string.sync_error_download_failed, R.string.sync_error_download_failed)
    SyncErrorCode.REMOTE_DELETE_FAILED ->
        SyncErrorResources(R.string.sync_error_remote_delete_failed, R.string.sync_error_remote_delete_failed)
    SyncErrorCode.INSUFFICIENT_SPACE ->
        SyncErrorResources(
            R.string.sync_error_insufficient_space_generic, R.string.sync_preview_issue_insufficient_space
        )
    SyncErrorCode.FINALIZE_FAILED ->
        SyncErrorResources(R.string.sync_error_finalize_failed, R.string.sync_preview_issue_storage)
    SyncErrorCode.STORAGE_ERROR ->
        SyncErrorResources(R.string.sync_error_storage_error, R.string.sync_preview_issue_storage)
    SyncErrorCode.THUMBNAIL_ERROR ->
        SyncErrorResources(R.string.sync_error_thumbnail_error, R.string.sync_error_thumbnail_error)
    SyncErrorCode.DATABASE_ERROR ->
        SyncErrorResources(R.string.sync_error_database_error, R.string.sync_preview_issue_database)
    SyncErrorCode.STORAGE_UNAVAILABLE ->
        SyncErrorResources(R.string.sync_error_storage_unavailable, R.string.sync_preview_issue_volume_unavailable)
    SyncErrorCode.STORAGE_IO_TRANSIENT ->
        SyncErrorResources(R.string.sync_error_storage_io_transient, R.string.sync_preview_issue_storage_io)
    SyncErrorCode.KEY_UNAVAILABLE ->
        SyncErrorResources(R.string.sync_error_key_unavailable, R.string.sync_preview_issue_key_unavailable)
    SyncErrorCode.UNKNOWN ->
        SyncErrorResources(R.string.sync_error_unknown, R.string.sync_preview_issue_unknown)
    SyncErrorCode.HOST_KEY_MISMATCH ->
        SyncErrorResources(
            R.string.sync_error_host_key_mismatch, R.string.sync_error_host_key_mismatch
        )
}

/**
 * Resolve a user-facing display string for [e] purely from its [SyncErrorCode]
 * (or stdlib type for non-sync throwables). Never leaks [Throwable.getMessage] —
 * for unrecognized errors a generic message is returned.
 *
 * The code → resource lookup is [syncErrorResources] (`.message`), so the text never
 * contains the server host: [SyncException.host] is structured diagnostic data only
 * and the host-bearing network codes resolve to generic resources
 * (凭证不泄漏: 用户可见文案不暴露主机).
 *
 * The single documented exception to the table: INSUFFICIENT_SPACE uses the detailed
 * `sync_error_insufficient_space` (needed then available bytes, via [formatFileSize])
 * when both counts are usable, otherwise the table's generic resource.
 */
fun syncErrorMessage(e: Throwable, context: Context): String {
    val code = (e as? SyncException)?.code ?: when (e) {
        is SocketTimeoutException -> SyncErrorCode.TIMEOUT
        is UnknownHostException -> SyncErrorCode.UNKNOWN_HOST
        is ConnectException -> SyncErrorCode.CONNECTION_REFUSED
        else -> SyncErrorCode.UNKNOWN
    }
    val resources = syncErrorResources(code)

    if (code == SyncErrorCode.INSUFFICIENT_SPACE) {
        val se = e as? SyncException
        val need = se?.expectedBytes?.takeIf { it > 0 }
        val have = se?.availableBytes?.takeIf { it >= 0 }
        if (need != null && have != null) {
            return context.getString(R.string.sync_error_insufficient_space, formatFileSize(need), formatFileSize(have))
        }
    }
    return context.getString(resources.message)
}
