package cn.vectory.syncplayer.sync

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.util.Log
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.provider.MediaUris
import cn.vectory.syncplayer.storage.DatasetIdSource
import cn.vectory.syncplayer.storage.StorageFormat
import cn.vectory.syncplayer.storage.StorageRef
import cn.vectory.syncplayer.storage.VolumeIds
import cn.vectory.syncplayer.sync.SyncSafeLog.ThumbRouteUnavailable
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

@Singleton
class VideoMetadataExtractor @Inject constructor(
    private val videoRepository: VideoRepository,
    // Stage 7c：缩略图写入经 [SyncStoragePort]（不变量 7「sync 只经端口触存储」），
    // 不再直连 MediaFileStore；端口成员必填、无默认实现。
    private val storagePort: SyncStoragePort,
    // P1-11（sol）：外部 CTR_V2 行的缩略图需按已提交 ref 定位（datasetId 参与
    // 加密路径）；DI 绑定见 di/StorageModule.kt（provideDatasetIdSource）。
    private val datasetIdSource: DatasetIdSource,
    @ApplicationContext private val context: Context
) {
    private companion object { const val TAG = "VideoMetadataExtractor" }

    /** 经 MediaContentProvider 读取，提取时长/尺寸/码率/帧率并生成缩略图。 */
    suspend fun extractAndSave(videoItem: VideoItemEntity): VideoItemEntity {
        var duration: Long? = null
        var width: Int? = null
        var height: Int? = null
        var bitrate: Long? = null
        var frameRate: Float? = null
        try {
            // A1-04：uri 构造纳入保护区——初始化失败即提取失败（早退不触 DB），
            // 与读取阶段同一受保护边界（测试经 mockkObject(MediaUris) 在此注入故障）。
            val uri = MediaUris.mediaUri(videoItem.id)
            MediaMetadataRetriever().use { mmr ->
                mmr.setDataSource(context, uri)
                duration = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                width = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
                height = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
                bitrate = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()
                frameRate = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull()
                generateThumbnail(mmr, videoItem)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A1 敏感日志红线：安全摘要（仅异常类别），不拼 fileName、不传原始 Throwable。
            Log.w(TAG, SyncSafeLog.metadataExtractionFailed(e))
            return videoItem
        }
        // A1 列所有权：五列按列提交（含显式 null 清除陈旧值）。整行 upsert 会覆盖
        // 用户列（star/audioGainDb）且可能复活被删行；0 行 = 行已消失 ⇒ 不复活，
        // 原实体原样返回。提取失败 ⇒ 上方 early-return，不触 DB（既有列值保留）。
        val updated = videoItem.copy(
            duration = duration, width = width, height = height,
            bitrate = bitrate, frameRate = frameRate
        )
        val committedRows = videoRepository.updateVideoMetadata(
            id = videoItem.id,
            duration = duration,
            width = width,
            height = height,
            bitrate = bitrate,
            frameRate = frameRate
        )
        return if (committedRows > 0) updated else videoItem
    }

    /** 仅重新生成缩略图（不重新提取尺寸等元数据）。 */
    suspend fun repairThumbnailIfNeeded(videoItem: VideoItemEntity): VideoItemEntity {
        try {
            // A1-04：与 extractAndSave 对齐——uri 构造也在保护区内，失败按提取失败收敛。
            val uri = MediaUris.mediaUri(videoItem.id)
            MediaMetadataRetriever().use { mmr ->
                mmr.setDataSource(context, uri)
                generateThumbnail(mmr, videoItem)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A1 敏感日志红线：安全摘要，不拼 fileName、不传原始 Throwable。
            Log.w(TAG, SyncSafeLog.metadataExtractionFailed(e))
        }
        return videoItem
    }

    private suspend fun generateThumbnail(mmr: MediaMetadataRetriever, videoItem: VideoItemEntity) {
        // H1（闪退最小修复集）：缩略帧解码是提取链路中唯一的大额像素分配点。
        // 1) getScaledFrameAtTime 限定 640×640（API 27+，minSdk 34 直接可用）——
        //    4K/8K 源不再按原始分辨率分配帧位图；
        // 2) recycle 移入 finally 且判空——compress/writeThumb 抛出（含 CE）时
        //    位图内存必被回收；
        // 3) 局部 catch(OutOfMemoryError)：best-effort 语义允许失败（缩略图缺失
        //    无损数据），转提取失败跳过缩略，不崩进程。
        var bitmap: Bitmap? = null
        try {
            // P2-10（opus 复审，参照 player/SeekPreviewExtractor 的既有回退模式）：
            // quirky 设备的 getScaledFrameAtTime 已知会返回 null 或抛异常——回退
            // getFrameAtTime（全量帧，OPTION_CLOSEST_SYNC）。inner catch 只接
            // Exception：CE 必须先传播（红线），Error/OOM 落到外层局部兜底而不是
            // 静默降级到一次更差的全量分配。
            val scaled = try {
                mmr.getScaledFrameAtTime(
                    1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 640, 640
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            bitmap = scaled ?: mmr.getFrameAtTime(
                1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            )
            if (bitmap != null) {
                val baos = ByteArrayOutputStream()
                bitmap.compress(Bitmap.CompressFormat.JPEG, 90, baos)
                writeThumbRouted(videoItem.id, baos.toByteArray())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A1 敏感日志红线：安全摘要，不拼 fileName、不传原始 Throwable。
            Log.w(TAG, SyncSafeLog.metadataExtractionFailed(e))
        } catch (_: OutOfMemoryError) {
            // 局部 OOM 兜底：缩略图 pass 失败可接受，元数据/正文不受影响。
            // P2-10：OOM 路径不做额外分配——常量串，与 SyncSafeLog 输出格式一致。
            Log.w(TAG, "metadata extraction failed: OutOfMemoryError")
        } finally {
            bitmap?.recycle()
        }
    }

    /**
     * P1-11（sol）：缩略图按**当前已提交 ref** 路由——外部 CTR_V2 行的加密缩略图
     * 路径含 datasetId/generation，by-id 的 `writeThumb(id, bytes)` 写的是内部明文路径。
     *
     * fail-closed 三态（ADR-030）——by-id 重载绝不能接外部卷的内容：
     *  - 行取不到（查询异常 / 行不存在）⇒ 无法判断卷归属：记安全日志，不写；
     *  - 行在外部卷：`CTR_V2` + iv + generation 齐全 ⇒ 按 ref 写；否则（未提交 / 列缺失）
     *    ⇒ 记安全日志，不写；
     *  - 行是确切的 internal + PLAIN ⇒ by-id；
     *  - 其余组合（未知卷 ID、内部卷但非 PLAIN）⇒ 不猜卷归属：记安全日志，不写。
     * [CancellationException] 原样传播（CE-first）。
     */
    private suspend fun writeThumbRouted(id: Long, bytes: ByteArray) {
        val entity = try {
            videoRepository.getById(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // fail-closed：行读不到就无法判断卷归属——不写（by-id 落的是内部明文路径）。
            Log.w(TAG, SyncSafeLog.thumbRouteUnavailable(id, ThumbRouteUnavailable.ROW_UNREADABLE, e))
            return
        }
        if (entity != null && VolumeIds.isExternal(entity.volumeId)) {
            val iv = entity.iv
            val generation = entity.generation
            if (entity.storageFormat != StorageFormat.CTR_V2.name || iv == null || generation.isNullOrBlank()) {
                // fail-closed：外部卷行元数据不全 ⇒ 构造不出加密路径，绝不回退到内部明文。
                Log.w(TAG, SyncSafeLog.thumbRouteUnavailable(id, ThumbRouteUnavailable.METADATA_INCOMPLETE, null))
                return
            }
            val ref = StorageRef(
                id = id,
                volumeId = entity.volumeId,
                datasetId = datasetIdSource(),
                generation = generation,
                format = StorageFormat.CTR_V2,
                iv = iv,
                plainSize = entity.fileSize,
            )
            storagePort.writeThumb(ref, bytes)
        } else if (
            entity != null && entity.volumeId == VolumeIds.INTERNAL && entity.storageFormat == StorageFormat.PLAIN.name
        ) {
            // 内部卷明文行：by-id 写的就是内部明文路径（只接受确切的 internal+PLAIN）。
            storagePort.writeThumb(id, bytes)
        } else if (entity != null) {
            // fail-closed：卷/格式组合既不是外部 CTR_V2 也不是 internal + PLAIN（未知卷 ID、
            // 内部卷但非 PLAIN）⇒ 不猜卷归属，绝不落入内部明文路径。
            Log.w(TAG, SyncSafeLog.thumbRouteUnavailable(id, ThumbRouteUnavailable.ROUTE_MISMATCH, null))
        } else {
            // fail-closed：行不存在 ⇒ 不写。
            Log.w(TAG, SyncSafeLog.thumbRouteUnavailable(id, ThumbRouteUnavailable.ROW_MISSING, null))
        }
    }
}
