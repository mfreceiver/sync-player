package cn.vectory.syncplayer.sync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.util.Log
import androidx.exifinterface.media.ExifInterface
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
import java.io.IOException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/** AND-011: 薄解码层，便于 JVM 单测注入 fake；prod 实现包装 BitmapFactory。 */
interface BitmapDecoder {
    /** inJustDecodeBounds=true 只读宽高（不分配像素内存）。返回 [w, h]；无法解析为负值。 */
    fun decodeBounds(stream: InputStream): IntArray

    /**
     * 以 inSampleSize 解码缩略图，并按 EXIF 显示方向 [orientation]（`ExifInterface.ORIENTATION_*`）
     * 把像素转正——BitmapFactory 本身不应用 EXIF，而转正后的 JPEG 不再带方向标签；
     * 数据损坏返回 null（与 BitmapFactory 语义一致）。
     */
    fun decodeSampled(stream: InputStream, sampleSize: Int, orientation: Int): Bitmap?
}

/** prod 实现：全尺寸像素从不进内存（bounds 走 inJustDecodeBounds，缩略走 inSampleSize）。 */
@Singleton
class BitmapFactoryDecoder @Inject constructor() : BitmapDecoder {
    override fun decodeBounds(stream: InputStream): IntArray {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeStream(stream, null, opts)
        return intArrayOf(opts.outWidth, opts.outHeight)
    }

    override fun decodeSampled(stream: InputStream, sampleSize: Int, orientation: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val stored = BitmapFactory.decodeStream(stream, null, opts) ?: return null
        val matrix = orientationMatrix(orientation) ?: return stored
        val upright = Bitmap.createBitmap(stored, 0, 0, stored.width, stored.height, matrix, true)
        if (upright !== stored) stored.recycle()
        return upright
    }

    /**
     * EXIF 方向 → 像素变换矩阵（与 Coil / Glide 的映射一致）；NORMAL / 未定义 / 未知方向
     * 返回 null（无需变换）。TRANSPOSE / TRANSVERSE = 旋转 90° / 270° 再水平镜像。
     */
    private fun orientationMatrix(orientation: Int): Matrix? {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.setRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(270f)
            else -> return null
        }
        return matrix
    }
}

/**
 * EXIF 解析结果。[dateTaken]：null = 解析成功但无拍摄时间（合法缺失，按列提交 null 清除陈旧值）；
 * [orientation]：显示方向（`ExifInterface.ORIENTATION_*`；缺失 / 非法按 NORMAL）。
 */
data class ExifTags(val dateTaken: Long?, val orientation: Int) {
    /** 方向 5–8（转置 / 旋转 90°、270°）：存储宽高与显示宽高互换。 */
    val swapsAxes: Boolean
        get() = orientation in ExifInterface.ORIENTATION_TRANSPOSE..ExifInterface.ORIENTATION_ROTATE_270
}

/**
 * AND-011 同型薄 EXIF 读取层，便于 JVM 单测注入 fake（ExifInterface 无 shadow 可控）。
 * 契约：返回值 = 解析成功的标签（拍摄时间可合法缺失）；
 * 抛异常 = EXIF 读取失败（提取失败，保留既有列值，绝不当成功）。
 */
interface ExifDateReader {
    fun readTags(stream: InputStream): ExifTags
}

/** prod 实现：读三个 DATETIME 标签与 Orientation，日期解析失败降级 null（合法缺失）。 */
@Singleton
class AndroidExifDateReader @Inject constructor() : ExifDateReader {
    override fun readTags(stream: InputStream): ExifTags {
        val exif = ExifInterface(stream)
        val dateTaken = listOf(
            ExifInterface.TAG_DATETIME_ORIGINAL,
            ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_DATETIME
        ).firstNotNullOfOrNull { tag -> exif.getAttribute(tag)?.let(::parseDateString) }
        val orientation = exif.getAttribute(ExifInterface.TAG_ORIENTATION)
            ?.toIntOrNull()
            ?.takeIf { it in ExifInterface.ORIENTATION_NORMAL..ExifInterface.ORIENTATION_ROTATE_270 }
            ?: ExifInterface.ORIENTATION_NORMAL
        return ExifTags(dateTaken, orientation)
    }

    // A3（rev-gpt）：SimpleDateFormat 非线程安全——并发提取共享实例有串台风险，
    // 改为每次局部实例（仅在解析路径构造，成本可忽略），同文件内消除，不扩大架构。
    private fun parseDateString(dateStr: String): Long? {
        return try {
            SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).parse(dateStr)?.time
        } catch (_: Exception) {
            try {
                SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).parse(dateStr)?.time
            } catch (_: Exception) {
                null
            }
        }
    }
}

@Singleton
class ImageMetadataExtractor @Inject constructor(
    private val videoRepository: VideoRepository,
    // Stage 7c：缩略图写入经 [SyncStoragePort]（不变量 7「sync 只经端口触存储」），
    // 不再直连 MediaFileStore；端口成员必填、无默认实现。
    private val storagePort: SyncStoragePort,
    // P1-11（sol）：外部 CTR_V2 行的缩略图需按已提交 ref 定位（datasetId 参与
    // 加密路径）；DI 绑定见 di/StorageModule.kt（provideDatasetIdSource）。
    private val datasetIdSource: DatasetIdSource,
    @ApplicationContext private val context: Context,
    private val bitmapDecoder: BitmapDecoder,
    private val exifDateReader: ExifDateReader,
) {
    private companion object {
        const val TAG = "ImageMetadataExtractor"
        const val THUMB_MAX_WIDTH = 640
    }

    /**
     * 经 MediaContentProvider 读取，提取宽高/拍摄时间/显示方向并生成缩略图。
     *
     * A1-05 失败语义（rev-gpt）：null 流（bounds/EXIF 打不开）、非法 bounds、
     * EXIF 读取异常都是**提取失败**——不触 DB，既有列值保留；只有
     * 「解析成功但字段缺失」（无 DATETIME 标签）才按成功缺失提交 null 清除陈旧值。
     * 旧实现把 null 流/非法 bounds 当成功缺失 ⇒ 提交 (null,null,null) 清空既有元数据。
     * 缩略图 pass 是 best-effort：宽高已确认可解码，缩略流打不开/解码 null 只跳过缩略；
     * 但缩略**写入**失败仍按提取失败处理。
     *
     * EXIF 显示方向（ORIENTATION 1–8）：BitmapFactory 不应用 EXIF，落盘的缩略图 JPEG 也不再
     * 带方向标签 ⇒ EXIF pass 先于缩略图 pass，解码时按方向把像素转正；方向 5–8 存储宽高
     * 与显示宽高互换 ⇒ 提交**显示宽高**（格子宽高比 / 详情用显示宽高）。
     */
    suspend fun extractAndSave(item: VideoItemEntity): VideoItemEntity {
        var width: Int? = null
        var height: Int? = null
        var dateTaken: Long? = null
        try {
            // A1-04：uri 构造纳入保护区——初始化失败即提取失败（早退不触 DB）。
            val uri = MediaUris.mediaUri(item.id)
            // pass1 bounds：流打不开/尺寸非法 ⇒ 提取失败（绝不是「成功但缺失」）
            val boundsIn = context.contentResolver.openInputStream(uri)
                ?: throw IOException("open bounds stream failed")
            val bounds = boundsIn.use { bitmapDecoder.decodeBounds(it) }
            val w = bounds.getOrElse(0) { -1 }
            val h = bounds.getOrElse(1) { -1 }
            if (w <= 0 || h <= 0) throw IOException("image bounds not decodable")
            width = w
            height = h
            // pass2 EXIF：拍摄时间 + 显示方向（先于缩略图；读取失败不早退，见 [readExif]）。
            val exif = readExif(uri)
            dateTaken = exif.tags.dateTaken
            // 方向 5–8：存储宽高与显示宽高互换 ⇒ 提交**显示宽高**。
            if (exif.tags.swapsAxes) {
                width = h
                height = w
            }
            // pass3 缩略图（best-effort，见方法注释）；每遍重开流是预期形态（加密流不可 reset）。
            // 采样按存储宽高计算（算法对 w/h 对称），转正由解码层按 orientation 完成。
            context.contentResolver.openInputStream(uri)?.use { input ->
                val thumb = bitmapDecoder.decodeSampled(
                    input,
                    computeInSampleSize(w, h, THUMB_MAX_WIDTH),
                    exif.tags.orientation,
                )
                if (thumb != null) {
                    // A3（rev-gpt）：finally recycle——compress/writeThumb 抛出（含 CE）时
                    // 位图内存必被回收。异常语义不变：写缩略失败仍按提取失败上抛处理。
                    try {
                        val baos = ByteArrayOutputStream()
                        thumb.compress(Bitmap.CompressFormat.JPEG, 90, baos)
                        writeThumbRouted(item.id, baos.toByteArray())
                    } finally {
                        thumb.recycle()
                    }
                }
            }
            // EXIF 失败在此收敛为提取失败：不触 DB、既有列值保留（缩略图已按已知方向落盘）。
            if (exif.failure != null) throw exif.failure
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A1 敏感日志红线：安全摘要（仅异常类别），不拼 fileName、不传原始 Throwable。
            Log.w(TAG, SyncSafeLog.metadataExtractionFailed(e))
            return item
        }
        // A1 列所有权：三列按列提交（含显式 null 清除陈旧值）。整行 upsert 会覆盖
        // 用户列（star/audioGainDb）且可能复活被删行；0 行 = 行已消失 ⇒ 不复活，
        // 原实体原样返回。提取失败 ⇒ 上方 early-return，不触 DB（既有列值保留）。
        val updated = item.copy(width = width, height = height, dateTaken = dateTaken)
        val committedRows = videoRepository.updateImageMetadata(
            id = item.id,
            width = width,
            height = height,
            dateTaken = dateTaken
        )
        return if (committedRows > 0) updated else item
    }

    /** EXIF pass 结果：[tags] 恒非空（读取失败时方向按 NORMAL）；[failure] 非空 = 读取失败。 */
    private data class ExifRead(val tags: ExifTags, val failure: Exception?)

    /**
     * pass2 EXIF：拍摄时间 + 显示方向（缩略图要按方向转正，故先于缩略图 pass）。
     * 失败语义（A1-05 / H1）：null 流、OOM、读取异常 ⇒ 返回 [ExifRead.failure]，由调用方在
     * 缩略图 pass **之后**收敛为提取失败（既有列值保留）——不早退：EXIF 失败时缩略图仍按
     * 原像素落盘，与换序前「缩略图先于 EXIF」的可观察结果一致（GIF/BMP/HEIC 解析不了
     * EXIF 仍有缩略图）。
     * CE-first：取消立即传播，绝不被记成「稍后收敛」的失败。
     */
    private fun readExif(uri: Uri): ExifRead {
        val unknown = ExifTags(dateTaken = null, orientation = ExifInterface.ORIENTATION_NORMAL)
        val tags = try {
            val exifIn = context.contentResolver.openInputStream(uri)
                ?: throw IOException("open exif stream failed")
            // A1-03：readTags 内抛出的 CE 经下方 CE-first 分支立即上抛。
            exifIn.use { exifDateReader.readTags(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: OutOfMemoryError) {
            // H1（闪退最小修复集）：ExifInterface 解析畸形图片可瞬时大额分配——转提取
            // 失败（既有列值保留），不崩进程。
            return ExifRead(unknown, IOException("exif read oom"))
        } catch (e: Exception) {
            return ExifRead(unknown, e)
        }
        return ExifRead(tags, null)
    }

    /** 标准 inSampleSize 算法：2 幂向下取，使缩略图两边均 ≤ maxSize。 */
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

    private fun computeInSampleSize(width: Int, height: Int, maxSize: Int): Int {
        var sampleSize = 1
        while (width / sampleSize > maxSize || height / sampleSize > maxSize) {
            sampleSize *= 2
        }
        return sampleSize
    }
}
