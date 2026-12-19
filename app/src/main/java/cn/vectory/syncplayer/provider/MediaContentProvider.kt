package cn.vectory.syncplayer.provider

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import androidx.annotation.VisibleForTesting
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.crypto.DecryptingFdCallback
import cn.vectory.syncplayer.data.local.AppDatabase
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.domain.coroutines.IoDispatcher
import cn.vectory.syncplayer.storage.MediaFileStore
import cn.vectory.syncplayer.storage.StorageFormat
import cn.vectory.syncplayer.storage.StorageRef
import cn.vectory.syncplayer.storage.VolumeIds
import cn.vectory.syncplayer.storage.VolumeReadiness
import cn.vectory.syncplayer.storage.VolumeRestorePort
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

@EntryPoint
@InstallIn(SingletonComponent::class)
interface MediaProviderEntryPoint {
    @IoDispatcher
    fun ioDispatcher(): CoroutineDispatcher
    fun appDatabase(): AppDatabase
    fun mediaFileStore(): MediaFileStore
    fun volumeReadiness(): VolumeReadiness
    fun volumeRestorePort(): VolumeRestorePort
}

/**
 * ContentProvider 暴露本地媒体文件与缩略图给 ExoPlayer 等外部消费者。
 *
 * ## 异常边界
 * openFile/getType/query 的内部异常（数据库、store、open/read、requireMedia/requireThumb等）
 * 不会将 URI/id/path/底层 message 暴露给调用方。
 * openFile 使用资源文案抛出 FileNotFoundException；getType 返回 null，query 返回空游标。
 * CancellationException 直接传播。
 */
class MediaContentProvider : ContentProvider() {

    private val thumbPipeSlots = Semaphore(MAX_THUMB_PIPE_WRITERS)
    private val thumbPipeWriters = Executors.newFixedThreadPool(MAX_THUMB_PIPE_WRITERS) { task ->
        Thread(task, "media-thumb-pipe").apply { isDaemon = true }
    }

    override fun onCreate(): Boolean = true

    private fun ep(): MediaProviderEntryPoint =
        EntryPointAccessors.fromApplication(context!!, MediaProviderEntryPoint::class.java)

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (mode != "r") {
            throw FileNotFoundException(context!!.getString(R.string.media_write_not_supported))
        }
        val id = try {
            MediaUris.idOf(uri)
        } catch (e: IllegalArgumentException) {
            throw FileNotFoundException(context!!.getString(R.string.media_error_invalid))
        }
        return try {
            val entryPoint = ep()
            runBlocking(entryPoint.ioDispatcher()) { safeOpenFile(entryPoint, uri, id) }
        } catch (e: CancellationException) {
            // 协程取消不得被转换成普通 Provider 错误。
            throw e
        } catch (_: Exception) {
            // 包括底层 FileNotFoundException（其 message 含文件路径）——不得把 message、
            // URI、路径或其他内部信息传播给 Provider 调用方，统一转换为安全文案。
            throw FileNotFoundException(context!!.getString(R.string.media_error_not_found))
        }
    }

    /**
     * 安全打开文件，所有内部异常在 openFile 的外层捕获并转换。
     * 从 ready_media 获取单行快照；internal PLAIN 走 PFD 快路径，
     * external CTR_V2 走 openProxyFileDescriptor + DecryptingFdCallback（专用 HandlerThread）。
     */
    private suspend fun safeOpenFile(entryPoint: MediaProviderEntryPoint, uri: Uri, id: Long): ParcelFileDescriptor {
        // 单一 entity 快照：后续全部判定基于同一行，避免中途行变更导致混合状态。
        val entity = entryPoint.appDatabase().videoItemDao().getByIdSync(id)
            ?: throw FileNotFoundException(context!!.getString(R.string.media_error_not_found))
        val store = entryPoint.mediaFileStore()
        return if (MediaUris.isMedia(uri)) {
            MediaUris.requireMedia(uri)
            openMedia(store, entity)
        } else {
            MediaUris.requireThumb(uri)
            openThumb(store, entity)
        }
    }

    private suspend fun openMedia(store: MediaFileStore, entity: VideoItemEntity): ParcelFileDescriptor {
        if (entity.volumeId == VolumeIds.INTERNAL) {
            if (entity.storageFormat != StorageFormat.PLAIN.name) {
                // 不一致组合 fail-closed：绝不把密文当明文供出。
                throw FileNotFoundException(context!!.getString(R.string.media_error_not_found))
            }
            // 快路径：明文本地文件直接 PFD（历史行为不变）。
            return ParcelFileDescriptor.open(
                store.mediaFile(entity.id),
                ParcelFileDescriptor.MODE_READ_ONLY
            )
        }
        val ref = refOf(entity)
        awaitExternalVolume(ref.volumeId)
        val key = store.contentKey(ref)
        val handle = store.openRead(ref)
        var handedOff = false
        try {
            val sm = context!!.getSystemService(StorageManager::class.java) ?: throw FileNotFoundException()
            val callback = DecryptingFdCallback(handle, key, ref.iv!!, ref.plainSize)
            return sm.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, proxyHandler())
                .also { handedOff = true }
        } finally {
            if (!handedOff) closeQuietly(handle)
        }
    }

    private fun closeQuietly(handle: cn.vectory.syncplayer.domain.io.SeekableReadHandle) {
        try {
            handle.close()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private suspend fun openThumb(store: MediaFileStore, entity: VideoItemEntity): ParcelFileDescriptor {
        if (entity.volumeId == VolumeIds.INTERNAL) {
            if (entity.storageFormat != StorageFormat.PLAIN.name) {
                throw FileNotFoundException(context!!.getString(R.string.media_error_not_found))
            }
            return ParcelFileDescriptor.open(
                store.thumbFile(entity.id),
                ParcelFileDescriptor.MODE_READ_ONLY
            )
        }
        val ref = refOf(entity)
        // Wait for the card before taking a writer slot: cold-start callers queue on the gate
        // instead of exhausting the slots, and a busy grid waits briefly instead of failing.
        awaitExternalVolume(ref.volumeId)
        if (!tryAcquireThumbSlot()) throw FileNotFoundException()
        var handedOff = false
        try {
            val bytes = store.readThumbBytes(ref) ?: throw FileNotFoundException()
            val (readSide, writeSide) = ParcelFileDescriptor.createPipe()
            try {
                // The read end must be returned before any potentially blocking write.
                thumbPipeWriters.execute {
                    try {
                        ParcelFileDescriptor.AutoCloseOutputStream(writeSide).use { it.write(bytes) }
                    } catch (_: IOException) {
                        // A closed reader ends the write. The stream closes the write descriptor.
                    } finally {
                        thumbPipeSlots.release()
                    }
                }
                handedOff = true
                return readSide
            } finally {
                if (!handedOff) {
                    try {
                        readSide.close()
                    } finally {
                        writeSide.close()
                    }
                }
            }
        } finally {
            if (!handedOff) thumbPipeSlots.release()
        }
    }

    @VisibleForTesting
    internal var volumeReadyTimeoutMs = VOLUME_READY_TIMEOUT_MS

    @VisibleForTesting
    internal var thumbSlotWaitMs = THUMB_SLOT_WAIT_MS

    /** Bounded wait for a pipe writer slot; interrupted callers fail like a missing thumbnail. */
    private fun tryAcquireThumbSlot(): Boolean = try {
        thumbPipeSlots.tryAcquire(thumbSlotWaitMs, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    private suspend fun awaitExternalVolume(volumeId: String) {
        val entryPoint = ep()
        val ready = withTimeoutOrNull(volumeReadyTimeoutMs) {
            entryPoint.volumeReadiness().awaitReady()
            val port = entryPoint.volumeRestorePort()
            if (!port.isVolumeAvailable(volumeId)) port.restoreVolumesAtStartup()
            true
        }
        if (ready != true) throw FileNotFoundException()
    }

    /** entity 单快照 → StorageRef（datasetId 来自 storage_dataset 单行）。 */
    private fun refOf(entity: VideoItemEntity): StorageRef = StorageRef(
        id = entity.id,
        volumeId = entity.volumeId,
        datasetId = ep().appDatabase().storageDatasetDao().getSync()?.datasetId,
        generation = entity.generation,
        format = StorageFormat.entries.firstOrNull { it.name == entity.storageFormat }
            // P2-16：未知格式精确拒绝（外层统一转安全 FileNotFoundException），绝不猜测
            // 降级为 PLAIN（供明文）或 CTR_V2（错误 key 解出垃圾）。
            ?: throw IllegalStateException("unknown storage format"),
        iv = entity.iv,
        plainSize = entity.fileSize
    )

    // ---- proxy 回调线程（懒启动；测试可关闭）----

    @Volatile
    private var handlerThread: HandlerThread? = null

    private fun proxyHandler(): Handler {
        val existing = handlerThread
        if (existing != null && existing.isAlive) return Handler(existing.looper)
        synchronized(this) {
            val t = handlerThread?.takeIf { it.isAlive } ?: HandlerThread("media-provider-io").apply {
                isDaemon = true
                start()
            }
            handlerThread = t
            return Handler(t.looper)
        }
    }

    @VisibleForTesting
    fun shutdownProxyThread() {
        synchronized(this) {
            handlerThread?.quitSafely()
            handlerThread = null
        }
    }

    private fun findReadyItem(id: Long): VideoItemEntity? {
        val entryPoint = ep()
        return runBlocking(entryPoint.ioDispatcher()) {
            entryPoint.appDatabase().videoItemDao().getByIdSync(id)
        }
    }

    override fun getType(uri: Uri): String? {
        val id = try {
            MediaUris.idOf(uri)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return try {
            findReadyItem(id)?.let { getMimeType(it.fileName) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 内部异常不泄露，返回 null 表示无法确定类型
            null
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val empty = MatrixCursor(projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), 0)
        val id = try {
            MediaUris.idOf(uri)
        } catch (_: IllegalArgumentException) {
            return empty
        }
        return try {
            val entity = findReadyItem(id) ?: return empty
            val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            val cur = MatrixCursor(cols, 1)
            val row = cur.newRow()
            cols.forEach { c ->
                row.add(
                    when (c) {
                        OpenableColumns.DISPLAY_NAME -> entity.fileName
                        OpenableColumns.SIZE -> entity.fileSize
                        else -> null
                    }
                )
            }
            cur
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 内部异常不泄露，返回空 Cursor
            empty
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        private const val VOLUME_READY_TIMEOUT_MS = 5_000L
        private const val MAX_THUMB_PIPE_WRITERS = 8
        private const val THUMB_SLOT_WAIT_MS = 2_000L
        /** 根据文件名返回准确的 MIME 类型。 */
        @JvmStatic
        fun getMimeType(fileName: String): String {
            val ext = fileName.substringAfterLast('.', "").lowercase()
            return when (ext) {
                "mp4", "mkv", "avi", "mov", "flv", "wmv", "webm", "ts", "m4v", "3gp", "mpeg", "mpg" -> "video/$ext"
                "jpg", "jpeg", "png", "gif", "bmp", "webp", "heic", "heif" -> "image/$ext"
                else -> "application/octet-stream"
            }
        }
    }
}
