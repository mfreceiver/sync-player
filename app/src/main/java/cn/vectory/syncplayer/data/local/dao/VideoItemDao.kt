package cn.vectory.syncplayer.data.local.dao

import androidx.room.*
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.flow.Flow

@Dao
interface VideoItemDao {
    @Query("SELECT * FROM ready_media WHERE parentPath = :folderPath ORDER BY fileName COLLATE NOCASE ASC")
    fun getItemsInFolder(folderPath: String): Flow<List<VideoItemEntity>>

    @Query("""
        SELECT DISTINCT folderName FROM (
            SELECT SUBSTR(
                CASE WHEN :folderPath = '' THEN parentPath
                ELSE SUBSTR(parentPath, LENGTH(:folderPath) + 2)
                END,
                1,
                INSTR(
                    CASE WHEN :folderPath = '' THEN parentPath
                    ELSE SUBSTR(parentPath, LENGTH(:folderPath) + 2)
                    END || '/',
                    '/'
                ) - 1
            ) AS folderName
            FROM ready_media
            WHERE CASE
                WHEN :folderPath = '' THEN parentPath != ''
                ELSE substr(parentPath, 1, length(:folderPath) + 1) = :folderPath || '/'
            END
        )
        WHERE folderName != ''
    """)
    fun getSubFolders(folderPath: String): Flow<List<String>>

    @Query("""
        SELECT DISTINCT folderName FROM (
            SELECT SUBSTR(
                CASE WHEN :folderPath = '' THEN parentPath
                ELSE SUBSTR(parentPath, LENGTH(:folderPath) + 2)
                END,
                1,
                INSTR(
                    CASE WHEN :folderPath = '' THEN parentPath
                    ELSE SUBSTR(parentPath, LENGTH(:folderPath) + 2)
                    END || '/',
                    '/'
                ) - 1
            ) AS folderName
            FROM ready_media
            WHERE CASE
                WHEN :folderPath = '' THEN parentPath != ''
                ELSE substr(parentPath, 1, length(:folderPath) + 1) = :folderPath || '/'
            END
        )
        WHERE folderName != ''
    """)
    suspend fun getSubFoldersOnce(folderPath: String): List<String>

    @Query("SELECT * FROM video_item WHERE id = :id")
    suspend fun getById(id: Long): VideoItemEntity?

    data class StorageRow(
        val id: Long,
        val volumeId: String,
        val storageFormat: String,
        val storageState: String,
        val generation: String?,
        val iv: ByteArray?,
        val fileSize: Long
    )

    /** Projection for storage-only lookups; feeds the shared row classification in sync. */
    @Query("SELECT id, volumeId, storageFormat, storageState, generation, iv, fileSize FROM video_item WHERE id IN (:ids)")
    suspend fun getStorageByIds(ids: List<Long>): List<StorageRow>

    /** READY-only lookup for MediaContentProvider. */
    @Query("SELECT * FROM ready_media WHERE id = :id")
    fun getByIdSync(id: Long): VideoItemEntity?

    @Query("SELECT * FROM video_item WHERE relativePath = :relativePath")
    suspend fun getByRelativePath(relativePath: String): VideoItemEntity?

    @Query("SELECT * FROM video_item")
    suspend fun getAll(): List<VideoItemEntity>

    @Query("SELECT * FROM video_item WHERE syncRelationId = :relationId")
    suspend fun getBySyncRelationId(relationId: Long): List<VideoItemEntity>

    @Query("SELECT * FROM video_item WHERE relativePath = :relativePath AND syncRelationId = :syncRelationId")
    suspend fun getByRelativePathAndRelationId(relativePath: String, syncRelationId: Long): VideoItemEntity?

    @Upsert
    suspend fun upsert(item: VideoItemEntity): Long

    @Upsert
    suspend fun upsertAll(items: List<VideoItemEntity>)

    @Query("DELETE FROM video_item WHERE id = :id")
    suspend fun deleteById(id: Long)

    /** Roll back only the original uncommitted placeholder. */
    @Query("""
        DELETE FROM video_item
        WHERE id = :id AND dateSynced = :dateSynced
          AND storageState = 'PENDING' AND generation IS NULL
    """)
    suspend fun deletePendingSyncPlaceholder(id: Long, dateSynced: Long): Int

    @Query("DELETE FROM video_item WHERE relativePath = :relativePath")
    suspend fun deleteByRelativePath(relativePath: String)

    @Query("DELETE FROM video_item WHERE relativePath = :relativePath AND syncRelationId = :syncRelationId")
    suspend fun deleteByRelativePathAndRelationId(relativePath: String, syncRelationId: Long)

    @Query("DELETE FROM video_item")
    suspend fun deleteAll()

    /** Items under [folderPath] (exact or descendants). Binary-exact prefix (no LIKE wildcards/case folding). */
    @Query("""
        SELECT * FROM video_item
        WHERE CASE
            WHEN :folderPath = '' THEN 1
            ELSE (relativePath = :folderPath
                  OR substr(relativePath, 1, length(:folderPath) + 1) = :folderPath || '/')
        END
    """)
    suspend fun getByPathPrefix(folderPath: String): List<VideoItemEntity>

    /** Relation-scoped path prefix query for deleteFolder isolation. Binary-exact prefix. */
    @Query("""
        SELECT * FROM video_item
        WHERE syncRelationId = :syncRelationId
          AND CASE
              WHEN :folderPath = '' THEN 1
              ELSE (relativePath = :folderPath
                    OR substr(relativePath, 1, length(:folderPath) + 1) = :folderPath || '/')
          END
    """)
    suspend fun getByPathPrefixAndRelation(folderPath: String, syncRelationId: Long): List<VideoItemEntity>

    /**
     * ParentPaths of all descendants under [folderPath] that have at least one more path segment
     * after the direct child. Used to compute folderHasSubDirs in one query.
     */
    @Query("""
        SELECT DISTINCT parentPath FROM ready_media
        WHERE CASE
            WHEN :folderPath = '' THEN parentPath LIKE '%/%'
            ELSE (substr(parentPath, 1, length(:folderPath) + 1) = :folderPath || '/'
                  AND instr(substr(parentPath, length(:folderPath) + 2), '/') > 0)
        END
    """)
    suspend fun getDeepParentPaths(folderPath: String): List<String>

    @Query("SELECT id FROM ready_media ORDER BY fileName ASC")
    suspend fun getAllIdsSorted(): List<Long>

    data class VideoItemWithPlayback(
        val id: Long,
        val relativePath: String,
        val fileName: String,
        val fileSize: Long,
        val duration: Long?,
        val width: Int?,
        val height: Int?,
        val bitrate: Long?,
        val frameRate: Float?,
        val audioGainDb: Float?,
        val star: Int,
        val mediaType: String,
        val dateTaken: Long?,
        val playbackPosition: Long,
        val playbackDuration: Long,
        val isCompleted: Boolean,
        val isTrashed: Boolean
    )

    @Query("""
        SELECT v.id, v.fileName, v.relativePath, v.fileSize, v.duration, v.width, v.height,
               v.bitrate, v.frameRate, v.audioGainDb, v.star, v.mediaType, v.dateTaken,
               COALESCE(pr.position, 0) as playbackPosition,
               COALESCE(pr.duration, 0) as playbackDuration,
               COALESCE(pr.isCompleted, 0) as isCompleted,
               COALESCE(pr.isTrashed, 0) as isTrashed
        FROM ready_media v
        LEFT JOIN playback_record pr ON pr.videoItemId = v.id
        WHERE v.fileName LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\', '\\'), '%', '\%'), '_', '\_') || '%' COLLATE NOCASE ESCAPE '\'
    """)
    fun searchByFileName(query: String): Flow<List<VideoItemWithPlayback>>

    @Query("""
        SELECT v.id, v.fileName, v.relativePath, v.fileSize, v.duration, v.width, v.height,
               v.bitrate, v.frameRate, v.audioGainDb, v.star, v.mediaType, v.dateTaken,
               COALESCE(pr.position, 0) as playbackPosition,
               COALESCE(pr.duration, 0) as playbackDuration,
               COALESCE(pr.isCompleted, 0) as isCompleted,
               COALESCE(pr.isTrashed, 0) as isTrashed
        FROM ready_media v
        LEFT JOIN playback_record pr ON pr.videoItemId = v.id
        WHERE v.fileName LIKE '%' || REPLACE(REPLACE(REPLACE(:query, '\', '\\'), '%', '\%'), '_', '\_') || '%' COLLATE NOCASE ESCAPE '\'
        AND CASE
            WHEN :folder = '' THEN 1
            ELSE (v.parentPath = :folder
                  OR substr(v.parentPath, 1, length(:folder) + 1) = :folder || '/')
        END
    """)
    fun searchByFileNameInFolder(query: String, folder: String): Flow<List<VideoItemWithPlayback>>

    @Query("SELECT DISTINCT volumeId FROM video_item")
    suspend fun getDistinctVolumeIds(): List<String>

    @Query("SELECT DISTINCT relativePath FROM ready_media")
    fun getAllRelativePaths(): Flow<List<String>>

    @Query("SELECT DISTINCT parentPath FROM ready_media")
    fun getAllParentPaths(): Flow<List<String>>

    @Query("""
        SELECT DISTINCT parentPath FROM ready_media
        WHERE CASE
            WHEN :folder = '' THEN 1
            ELSE (parentPath = :folder
                  OR substr(parentPath, 1, length(:folder) + 1) = :folder || '/')
        END
    """)
    fun getParentPathsInFolder(folder: String): Flow<List<String>>

    // Recursive folder statistics for requirement 1 (all files under a folder path)
    data class VolumeUsage(val volumeId: String, val fileCount: Int, val totalBytes: Long)

    @Query("""
        SELECT volumeId, COUNT(*) AS fileCount, COALESCE(SUM(fileSize), 0) AS totalBytes
        FROM ready_media GROUP BY volumeId
    """)
    suspend fun getVolumeUsage(): List<VolumeUsage>

    data class RecursiveFolderStat(
        val totalFileCount: Int,
        val totalVideoCount: Int,
        val totalImageCount: Int,
        val totalSize: Long
    )

    @Query("""
        SELECT 
            COUNT(*) as totalFileCount,
            COUNT(CASE WHEN mediaType = 'VIDEO' THEN 1 END) as totalVideoCount,
            COUNT(CASE WHEN mediaType = 'IMAGE' THEN 1 END) as totalImageCount,
            COALESCE(SUM(fileSize), 0) as totalSize
        FROM ready_media
        WHERE CASE
            WHEN :folderPath = '' THEN 1
            ELSE substr(relativePath, 1, length(:folderPath) + 1) = :folderPath || '/'
        END
    """
    )
    suspend fun getRecursiveFolderStats(folderPath: String): RecursiveFolderStat

    // Flat mode: get all items for file browsing mode
    @Query("SELECT * FROM ready_media")
    fun getAllItemsFlow(): Flow<List<VideoItemEntity>>

    /**
     * Efficient boolean flow indicating if any video items exist in the library.
     * Avoids loading and mapping all entities when only emptiness is needed.
     */
    @Query("SELECT EXISTS(SELECT 1 FROM ready_media)")
    fun hasAnyItemsFlow(): Flow<Boolean>

    // Flat mode: get total count for scrollbar estimation
    @Query("SELECT COUNT(*) FROM ready_media")
    suspend fun getTotalItemCount(): Int

    // Get all distinct directory paths for directory tree building
    @Query("SELECT DISTINCT relativePath FROM ready_media")
    suspend fun getAllRelativePathsList(): List<String>

    @Query("UPDATE video_item SET star = :star WHERE id = :id AND storageState = 'READY'")
    suspend fun rateReadyItem(id: Long, star: Int): Int

    // Update star rating for a video item
    @Query("UPDATE video_item SET star = :star WHERE id = :id")
    suspend fun updateStar(id: Long, star: Int)

    // Update loudness gain for a video item (single-column write: never resurrects a
    // deleted row and never clobbers concurrent column updates).
    @Query("UPDATE video_item SET audioGainDb = :audioGainDb WHERE id = :id")
    suspend fun updateAudioGain(id: Long, audioGainDb: Float?)

    // ------------------------------------------------------------------ A1 按列更新（列所有权）

    /**
     * A1: 同步引擎列提交——只动 fileSize/remoteModifiedTime/dateSynced（下载管线
     * finalize 成功后的最终元数据）。返回受影响行数；行不存在（含并发删除）⇒ 0，
     * 绝不插入、绝不复活。整行 upsert 会用下载前快照覆盖用户列（star/audioGainDb）
     * 且 @Upsert 带已知 id 会复活被删行——禁止用于此场景。
     */
    @Query(
        "UPDATE video_item SET fileSize = :fileSize, remoteModifiedTime = :remoteModifiedTime, dateSynced = :dateSynced WHERE id = :id"
    )
    suspend fun updateSyncMetadata(id: Long, fileSize: Long, remoteModifiedTime: Long?, dateSynced: Long): Int

    /**
     * v5 双卷存储列提交（冻结契约「接口先行」）：一次 UPDATE 同步提交
     * volumeId/storageFormat/iv/generation/storageState + fileSize/remoteModifiedTime/dateSynced。
     *
     * CAS：仅当行存在且 generation 仍等于 [expectedOldGeneration]（含双方均为 null 的
     * 新建 PENDING 行）时更新。返回 0 = 行已被并发提交/删除 —— 调用方必须失败本 attempt
     * （回滚文件），绝不 upsert 复活、绝不覆盖 star/audioGainDb。
     */
    @Query(
        """
        UPDATE video_item SET
            volumeId = :volumeId,
            storageFormat = :storageFormat,
            iv = :iv,
            generation = :generation,
            storageState = :storageState,
            fileSize = :fileSize,
            remoteModifiedTime = :remoteModifiedTime,
            dateSynced = :dateSynced
        WHERE id = :id
          AND ((:expectedOldGeneration IS NULL AND generation IS NULL) OR generation = :expectedOldGeneration)
        """
    )
    suspend fun updateSyncStorageMetadata(
        id: Long,
        expectedOldGeneration: String?,
        volumeId: String,
        storageFormat: String,
        iv: ByteArray?,
        generation: String?,
        storageState: String,
        fileSize: Long,
        remoteModifiedTime: Long?,
        dateSynced: Long
    ): Int

    /**
     * A1: 视频提取器列提交——完整覆盖五个所有列（含显式 null 清除陈旧值：
     * 「成功但字段缺失」语义；提取失败则调用方不得触 DB）。行不存在 ⇒ 0，绝不复活。
     */
    @Query(
        "UPDATE video_item SET duration = :duration, width = :width, height = :height, bitrate = :bitrate, frameRate = :frameRate WHERE id = :id"
    )
    suspend fun updateVideoMetadata(
        id: Long,
        duration: Long?,
        width: Int?,
        height: Int?,
        bitrate: Long?,
        frameRate: Float?
    ): Int

    /**
     * A1: 图片提取器列提交——width/height/dateTaken 三列（null 语义同上）。
     * 行不存在 ⇒ 0，绝不复活；绝不动 video 专属列/用户列/同步列。
     */
    @Query(
        "UPDATE video_item SET width = :width, height = :height, dateTaken = :dateTaken WHERE id = :id"
    )
    suspend fun updateImageMetadata(id: Long, width: Int?, height: Int?, dateTaken: Long?): Int

    @Query("SELECT * FROM ready_media ORDER BY fileName ASC")
    fun getFlatItemsFlow(): Flow<List<VideoItemEntity>>

    @Query("""
        SELECT vi.id, vi.relativePath, vi.fileName, vi.audioGainDb,
               pr.position, pr.isCompleted, pr.isTrashed
        FROM ready_media vi
        LEFT JOIN playback_record pr ON pr.videoItemId = vi.id
        WHERE vi.mediaType IN ('VIDEO', 'IMAGE')
        AND CASE
            WHEN :folderPath = '' THEN
                vi.parentPath != '' AND vi.parentPath NOT LIKE '%/%'
            ELSE
                (substr(vi.parentPath, 1, length(:folderPath) + 1) = :folderPath || '/'
                AND LENGTH(SUBSTR(vi.parentPath, LENGTH(:folderPath) + 2))
                    - LENGTH(REPLACE(SUBSTR(vi.parentPath, LENGTH(:folderPath) + 2), '/', '')) = 0)
        END
    """)
    suspend fun getChildVideoStats(folderPath: String): List<ChildVideoStat>

    data class ChildVideoStat(
        val id: Long,
        val relativePath: String,
        val fileName: String,
        val audioGainDb: Float?,
        val position: Long,
        val isCompleted: Boolean,
        val isTrashed: Boolean
    )

    /**
     * U2-4a: [folderPath] 的**任意深度**后代媒体行（relativePath 前缀 folder+'/'，含递归层级，
     * 直接位于 [folderPath] 内的文件同样计入）。与 [getChildVideoStats] 的区别是去掉了
     * 「恰好直接子目录一层」的深度限制；单次扫描服务当前文件夹全部直接子文件夹的缩略图
     * 合成，绝不按文件夹逐个查询（无 N+1）。注意前缀匹配用 relativePath（parentPath 前缀
     * 会漏掉 folder 本身的直属文件）；根目录（''）= parentPath 非空（排除根散落文件）。
     */
    @Query("""
        SELECT vi.id, vi.relativePath, vi.fileName, vi.audioGainDb,
               pr.position, pr.isCompleted, pr.isTrashed
        FROM ready_media vi
        LEFT JOIN playback_record pr ON pr.videoItemId = vi.id
        WHERE vi.mediaType IN ('VIDEO', 'IMAGE')
        AND CASE
            WHEN :folderPath = '' THEN vi.parentPath != ''
            ELSE substr(vi.relativePath, 1, length(:folderPath) + 1) = :folderPath || '/'
        END
        ORDER BY vi.fileName COLLATE NOCASE ASC, vi.relativePath COLLATE BINARY ASC, vi.id ASC
    """)
    suspend fun getDescendantVideoStats(folderPath: String): List<ChildVideoStat>

    /**
     * READY 后代的播放进度、星级与媒体类型投影。路径口径与
     * [getDescendantVideoStats] 相同；包含所有媒体类型，供浏览器应用当前筛选。
     */
    data class DescendantFilterStat(
        val id: Long,
        val relativePath: String,
        val fileName: String,
        val mediaType: String,
        val star: Int,
        val playbackPosition: Long,
        val playbackDuration: Long,
        val isCompleted: Boolean,
        val isTrashed: Boolean = false
    )

    @Query("""
        SELECT vi.id, vi.relativePath, vi.fileName, vi.mediaType, vi.star,
               COALESCE(pr.position, 0) AS playbackPosition,
               COALESCE(pr.duration, 0) AS playbackDuration,
               COALESCE(pr.isCompleted, 0) AS isCompleted,
               COALESCE(pr.isTrashed, 0) AS isTrashed
        FROM ready_media vi
        LEFT JOIN playback_record pr ON pr.videoItemId = vi.id
        WHERE CASE
            WHEN :folderPath = '' THEN vi.parentPath != ''
            ELSE substr(vi.relativePath, 1, length(:folderPath) + 1) = :folderPath || '/'
        END
        ORDER BY vi.relativePath COLLATE NOCASE ASC
    """)
    suspend fun getDescendantFilterStats(folderPath: String): List<DescendantFilterStat>

    /** Bounded mosaic projection, ordered identically to the legacy descendant scan. */
    data class FolderMosaicId(val folderName: String, val id: Long)

    @RawQuery(observedEntities = [VideoItemEntity::class, PlaybackRecordEntity::class])
    suspend fun queryFolderMosaicIds(query: SupportSQLiteQuery): List<FolderMosaicId>

    suspend fun getFolderMosaicIds(folderPath: String): List<FolderMosaicId> =
        queryFolderMosaicIds(SimpleSQLiteQuery(FOLDER_MOSAIC_SQL, arrayOf(folderPath)))

    /** Filtered READY descendant counts, aggregated before crossing the database boundary. */
    data class FolderDescendantCount(val folderName: String, val count: Int)

    @RawQuery(observedEntities = [VideoItemEntity::class, PlaybackRecordEntity::class])
    suspend fun queryFolderDescendantCounts(query: SupportSQLiteQuery): List<FolderDescendantCount>

    suspend fun getFolderDescendantCounts(
        folderPath: String, filter: String, starMode: String, starValue: Int
    ): List<FolderDescendantCount> = queryFolderDescendantCounts(
        SimpleSQLiteQuery(FOLDER_COUNTS_SQL, arrayOf<Any>(folderPath, filter, starMode, starValue))
    )

    companion object {
        // Keep extension suffixes aligned with MediaKind.fromFileName; SQLite lower() only folds
        // ASCII, so explicitly fold the Kelvin sign, whose Unicode lowercase is ASCII k.
        private const val FOLDER_MOSAIC_SQL = """
        WITH folders AS (
            SELECT DISTINCT substr(remainder, 1, instr(remainder || '/', '/') - 1) AS folderName
            FROM (
                SELECT CASE WHEN ?1 = '' THEN parentPath
                            ELSE substr(parentPath, length(?1) + 2) END AS remainder
                FROM ready_media
                WHERE CASE WHEN ?1 = '' THEN parentPath != ''
                           ELSE substr(parentPath, 1, length(?1) + 1) = ?1 || '/' END
            )
        ), candidates AS (
            SELECT vi.id, vi.fileName, vi.relativePath,
                   substr(
                       CASE WHEN ?1 = '' THEN vi.relativePath
                            ELSE substr(vi.relativePath, length(?1) + 2) END,
                       1, instr(CASE WHEN ?1 = '' THEN vi.relativePath
                            ELSE substr(vi.relativePath, length(?1) + 2) END || '/', '/') - 1
                   ) AS folderName
            FROM ready_media vi
            WHERE vi.mediaType IN ('VIDEO', 'IMAGE')
              AND CASE WHEN ?1 = '' THEN vi.parentPath != ''
                       ELSE substr(vi.relativePath, 1, length(?1) + 1) = ?1 || '/' END
              AND (lower(replace(substr(vi.fileName, -4), 'K', 'K')) IN
                       ('.mp4', '.mkv', '.mov', '.m4v', '.avi', '.flv', '.wmv',
                        '.3gp', '.mpg', '.jpg', '.png', '.gif', '.bmp') OR
                   lower(replace(substr(vi.fileName, -5), 'K', 'K')) IN
                       ('.webm', '.mpeg', '.jpeg', '.webp', '.heic', '.heif') OR
                   lower(replace(substr(vi.fileName, -3), 'K', 'K')) = '.ts')
        ), ranked AS (
            SELECT id, folderName, fileName, relativePath,
                   row_number() OVER (PARTITION BY folderName COLLATE BINARY
                       ORDER BY fileName COLLATE NOCASE, relativePath COLLATE BINARY, id) AS rowNumber
            FROM candidates WHERE folderName IN (SELECT folderName FROM folders)
        )
        SELECT folderName, id FROM ranked WHERE rowNumber <= 9
        ORDER BY fileName COLLATE NOCASE, relativePath COLLATE BINARY, id
    """
        private const val FOLDER_COUNTS_SQL = """
        WITH folders AS (
            SELECT DISTINCT substr(remainder, 1, instr(remainder || '/', '/') - 1) AS folderName
            FROM (
                SELECT CASE WHEN ?1 = '' THEN parentPath
                            ELSE substr(parentPath, length(?1) + 2) END AS remainder
                FROM ready_media
                WHERE CASE WHEN ?1 = '' THEN parentPath != ''
                           ELSE substr(parentPath, 1, length(?1) + 1) = ?1 || '/' END
            )
        ), candidates AS (
            SELECT substr(
                       CASE WHEN ?1 = '' THEN vi.relativePath
                            ELSE substr(vi.relativePath, length(?1) + 2) END,
                       1, instr(CASE WHEN ?1 = '' THEN vi.relativePath
                            ELSE substr(vi.relativePath, length(?1) + 2) END || '/', '/') - 1
                   ) AS folderName,
                   (lower(replace(substr(vi.fileName, -4), 'K', 'K')) IN
                       ('.mp4', '.mkv', '.mov', '.m4v', '.avi', '.flv', '.wmv',
                        '.3gp', '.mpg', '.jpg', '.png', '.gif', '.bmp') OR
                   lower(replace(substr(vi.fileName, -5), 'K', 'K')) IN
                       ('.webm', '.mpeg', '.jpeg', '.webp', '.heic', '.heif') OR
                   lower(replace(substr(vi.fileName, -3), 'K', 'K')) = '.ts') AS media,
                   vi.star, COALESCE(pr.position, 0) AS position,
                   COALESCE(pr.duration, 0) AS duration,
                   COALESCE(pr.isCompleted, 0) AS completed,
                   COALESCE(pr.isTrashed, 0) AS trashed
            FROM ready_media vi LEFT JOIN playback_record pr ON pr.videoItemId = vi.id
            WHERE CASE WHEN ?1 = '' THEN vi.parentPath != ''
                       ELSE substr(vi.relativePath, 1, length(?1) + 1) = ?1 || '/' END
        )
        SELECT folderName, count(*) AS count FROM candidates
        WHERE folderName IN (SELECT folderName FROM folders) AND (CASE ?2
                 WHEN 'ALL' THEN 1
                 WHEN 'MEDIA_ONLY' THEN media
                 WHEN 'UNWATCHED' THEN media AND position = 0 AND duration = 0 AND completed = 0
                 WHEN 'IN_PROGRESS' THEN media AND completed = 0 AND (position > 0 OR duration > 0)
                 WHEN 'COMPLETED' THEN media AND completed != 0
                 WHEN 'TRASHED' THEN trashed != 0
                 ELSE 0 END)
          AND (?3 = 'OFF' OR NOT media OR
               (?3 = 'EQ' AND star = ?4) OR
               (?3 = 'GT' AND star > ?4) OR
               (?3 = 'LT' AND star < ?4))
        GROUP BY folderName COLLATE BINARY
    """
    }


    data class FlatItemWithPlayback(
        val id: Long,
        val fileName: String,
        val relativePath: String,
        val fileSize: Long,
        val duration: Long?,
        val width: Int?,
        val height: Int?,
        val bitrate: Long?,
        val frameRate: Float?,
        val audioGainDb: Float?,
        val star: Int,
        val mediaType: String,
        val dateTaken: Long?,
        val playbackPosition: Long,
        val playbackDuration: Long,
        val isCompleted: Boolean,
        val isTrashed: Boolean
    )

    /**
     * Returns the admitted flat rows in deterministic query order (relativePath, id).
     * The builder consumes these candidates for FILE-mode display.
     */
    @Query("""
        SELECT vi.id, vi.fileName, vi.relativePath, vi.fileSize, vi.duration, vi.width, vi.height,
               vi.bitrate, vi.frameRate, vi.audioGainDb, vi.star, vi.mediaType, vi.dateTaken,
               COALESCE(pr.position, 0) AS playbackPosition,
               COALESCE(pr.duration, 0) AS playbackDuration,
               COALESCE(pr.isCompleted, 0) AS isCompleted,
               COALESCE(pr.isTrashed, 0) AS isTrashed
        FROM ready_media vi
        LEFT JOIN playback_record pr ON pr.videoItemId = vi.id
        WHERE (:mediaOnly = 0 OR vi.mediaType IN ('VIDEO', 'IMAGE'))
          AND (:unwatchedOnly = 0 OR
               (COALESCE(pr.position, 0) = 0 AND COALESCE(pr.duration, 0) = 0
                AND COALESCE(pr.isCompleted, 0) = 0))
          AND (:starMode = 'OFF' OR
               (:starMode = 'EQ' AND vi.star = :starValue) OR
               (:starMode = 'GT' AND vi.star > :starValue) OR
               (:starMode = 'LT' AND vi.star < :starValue))
        ORDER BY vi.relativePath ASC, vi.id ASC
    """)
    suspend fun getFlatItemsFiltered(
        mediaOnly: Int,
        unwatchedOnly: Int,
        starMode: String,
        starValue: Int
    ): List<FlatItemWithPlayback>
}
