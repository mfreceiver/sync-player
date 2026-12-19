package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.storage.StorageAccessFailure
import java.io.OutputStream
/**
 * P1-9（sol）：sink 边界的结构化异常转换 OutputStream。downloadTo 传输期间的
 * write/flush/close 若抛 [StorageAccessFailure]（外部卷 IO/缺卡/密钥不可用），
 * 在此转换为 [SyncException] 直通——不再被 SFTP/SMB 客户端的 catch(Exception)
 * 误包装成 DOWNLOAD_FAILED（可重试）导致缺卡被静默重试放大。其余异常（含
 * LengthVerifyingOutputStream close 的长度截断 IOException）原样上抛，保留
 * 既有 DOWNLOAD_FAILED 白名单重试语义。
 */
internal class StorageExceptionTranslatingSink(private val inner: OutputStream) : OutputStream() {

    private inline fun translate(block: () -> Unit) {
        try {
            block()
        } catch (e: StorageAccessFailure) {
            throw SyncException(e.toSyncErrorCode(), SyncOperation.DOWNLOAD, cause = e)
        }
    }

    override fun write(b: Int) = translate { inner.write(b) }
    override fun write(b: ByteArray) = translate { inner.write(b) }
    override fun write(b: ByteArray, off: Int, len: Int) = translate { inner.write(b, off, len) }
    override fun flush() = translate { inner.flush() }
    override fun close() = translate { inner.close() }
}
