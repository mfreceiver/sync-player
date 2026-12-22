package cn.vectory.syncplayer.data.local.dao

import androidx.room.*
import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface PlaybackRecordDao {
    @Query("SELECT * FROM playback_record WHERE videoItemId = :videoItemId")
    suspend fun getByVideoId(videoItemId: Long): PlaybackRecordEntity?

    @Query("SELECT * FROM playback_record WHERE videoItemId = :videoItemId")
    fun getByVideoIdFlow(videoItemId: Long): Flow<PlaybackRecordEntity?>

    @Query("SELECT * FROM playback_record ORDER BY lastPlayedTime DESC")
    fun getAllFlow(): Flow<List<PlaybackRecordEntity>>

    @Query("SELECT * FROM playback_record WHERE isTrashed = 1 ORDER BY lastPlayedTime DESC")
    fun getTrashedFlow(): Flow<List<PlaybackRecordEntity>>

    @Query("SELECT * FROM playback_record WHERE isTrashed = 1")
    suspend fun getTrashed(): List<PlaybackRecordEntity>

    @Query("""
        UPDATE playback_record SET position = :position, duration = :duration,
            lastPlayedTime = :lastPlayedTime, isCompleted = :isCompleted
        WHERE videoItemId = :videoItemId
    """)
    suspend fun updateProgress(
        videoItemId: Long, position: Long, duration: Long, lastPlayedTime: Long, isCompleted: Boolean
    ): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertProgressRecord(record: PlaybackRecordEntity)

    @Transaction
    suspend fun saveProgress(record: PlaybackRecordEntity) {
        val updated = updateProgress(
            record.videoItemId, record.position, record.duration, record.lastPlayedTime, record.isCompleted
        )
        if (updated == 0) {
            insertProgressRecord(record)
        }
    }

    @Upsert
    suspend fun upsert(record: PlaybackRecordEntity)

    @Upsert
    suspend fun upsertAll(records: List<PlaybackRecordEntity>)

    @Query("DELETE FROM playback_record WHERE videoItemId = :videoItemId")
    suspend fun deleteByVideoId(videoItemId: Long)

    @Query("""
        UPDATE playback_record 
        SET isCompleted = :completed 
        WHERE videoItemId = :videoItemId
    """)
    suspend fun updateCompleted(videoItemId: Long, completed: Boolean)

    @Query("""
        UPDATE playback_record 
        SET isTrashed = :trashed
        WHERE videoItemId = :videoItemId
    """)
    suspend fun updateTrashed(videoItemId: Long, trashed: Boolean): Int

    @Query("UPDATE playback_record SET isTrashed = NOT isTrashed WHERE videoItemId = :videoItemId")
    suspend fun toggleTrashed(videoItemId: Long): Int

    @Query("""
        SELECT pr.* FROM playback_record pr
        INNER JOIN ready_media vi ON pr.videoItemId = vi.id
        WHERE CASE
            WHEN :folderPath = '' THEN vi.relativePath NOT LIKE '%/%'
            ELSE (substr(vi.relativePath, 1, length(:folderPath) + 1) = :folderPath || '/'
                  AND SUBSTR(vi.relativePath, LENGTH(:folderPath) + 2) NOT LIKE '%/%')
        END
    """)
    fun getByFolderFlow(folderPath: String): Flow<List<PlaybackRecordEntity>>

    // Batch mark as completed (mark read) for all videos in a folder recursively
    @Query("""
        UPDATE playback_record SET isCompleted = :completed
        WHERE videoItemId IN (
            SELECT id FROM ready_media WHERE CASE
                WHEN :folderPath = '' THEN 1
                ELSE substr(relativePath, 1, length(:folderPath) + 1) = :folderPath || '/'
            END
        )
    """)
    suspend fun updateCompletedByFolder(folderPath: String, completed: Boolean)

    // Get video IDs in a folder that don't have playback records
    @Query("""
        SELECT vi.id FROM ready_media vi
        LEFT JOIN playback_record pr ON pr.videoItemId = vi.id
        WHERE CASE
            WHEN :folderPath = '' THEN 1
            ELSE substr(vi.relativePath, 1, length(:folderPath) + 1) = :folderPath || '/'
        END
        AND pr.id IS NULL
    """)
    suspend fun getVideoIdsWithoutRecord(folderPath: String): List<Long>

    @Transaction
    suspend fun upsertAllBatch(records: List<PlaybackRecordEntity>) {
        upsertAll(records)
    }

    @Query("DELETE FROM playback_record")
    suspend fun deleteAll()
}
