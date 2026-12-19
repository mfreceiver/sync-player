package cn.vectory.syncplayer.data.local

import androidx.room.withTransaction

internal suspend fun AppDatabase.clearMediaForStorageReset() = withTransaction {
    videoItemDao().deleteAll()
    pendingSyncActionDao().deleteAll()
    playbackRecordDao().deleteAll()
}
