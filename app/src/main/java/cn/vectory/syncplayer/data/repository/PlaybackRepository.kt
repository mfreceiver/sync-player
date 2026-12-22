package cn.vectory.syncplayer.data.repository

import cn.vectory.syncplayer.data.local.dao.PlaybackRecordDao
import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PlaybackRepository @Inject constructor(
    private val playbackRecordDao: PlaybackRecordDao,
    private val appDatabase: cn.vectory.syncplayer.data.local.AppDatabase
) {

    suspend fun getByVideoId(videoItemId: Long): PlaybackRecordEntity? =
        playbackRecordDao.getByVideoId(videoItemId)

    fun getByVideoIdFlow(videoItemId: Long): Flow<PlaybackRecordEntity?> =
        playbackRecordDao.getByVideoIdFlow(videoItemId)

    fun getAllFlow(): Flow<List<PlaybackRecordEntity>> = playbackRecordDao.getAllFlow()

    fun getTrashedFlow(): Flow<List<PlaybackRecordEntity>> = playbackRecordDao.getTrashedFlow()

    fun getByFolderFlow(folderPath: String): Flow<List<PlaybackRecordEntity>> =
        playbackRecordDao.getByFolderFlow(folderPath)

    suspend fun getTrashed(): List<PlaybackRecordEntity> = playbackRecordDao.getTrashed()

    suspend fun upsert(record: PlaybackRecordEntity) = playbackRecordDao.upsert(record)

    suspend fun saveProgress(videoItemId: Long, position: Long, duration: Long) {
        playbackRecordDao.saveProgress(
            PlaybackRecordEntity(
                videoItemId = videoItemId,
                position = position,
                duration = duration,
                lastPlayedTime = System.currentTimeMillis(),
                isCompleted = duration > 0 && position >= (duration * 0.95)
            )
        )
    }

    suspend fun toggleTrashed(videoItemId: Long) {
        appDatabase.withTransaction {
            val affected = playbackRecordDao.toggleTrashed(videoItemId)
            if (affected == 0) {
                playbackRecordDao.upsert(
                    PlaybackRecordEntity(
                        videoItemId = videoItemId,
                        position = 0,
                        duration = 0,
                        lastPlayedTime = System.currentTimeMillis(),
                        isCompleted = false,
                        isTrashed = true
                    )
                )
            }
        }
    }

    suspend fun setTrashed(videoItemId: Long, trashed: Boolean) {
        playbackRecordDao.updateTrashed(videoItemId, trashed)
    }

    suspend fun setTrashedCreatingRecord(videoItemId: Long, trashed: Boolean) {
        appDatabase.withTransaction {
            val affected = playbackRecordDao.updateTrashed(videoItemId, trashed)
            if (affected == 0 && trashed) {
                playbackRecordDao.upsert(
                    PlaybackRecordEntity(
                        videoItemId = videoItemId,
                        position = 0,
                        duration = 0,
                        lastPlayedTime = System.currentTimeMillis(),
                        isCompleted = false,
                        isTrashed = true
                    )
                )
            }
        }
    }

    suspend fun deleteByVideoId(videoItemId: Long) =
        playbackRecordDao.deleteByVideoId(videoItemId)

    // Phase 2: ensure folder has corresponding playback records and mark all as completed/uncompleted
    suspend fun markFolderCompleted(folderPath: String, completed: Boolean) {
        appDatabase.withTransaction {
            val dao = playbackRecordDao
            val videoIdsWithoutRecord = dao.getVideoIdsWithoutRecord(folderPath)
            if (videoIdsWithoutRecord.isNotEmpty()) {
                val now = System.currentTimeMillis()
                val records = videoIdsWithoutRecord.map { videoId ->
                    PlaybackRecordEntity(
                        videoItemId = videoId,
                        position = 0,
                        duration = 0,
                        lastPlayedTime = now,
                        isCompleted = completed,
                        isTrashed = false
                    )
                }
                dao.upsertAllBatch(records)
            }
            dao.updateCompletedByFolder(folderPath, completed)
        }
    }
}
