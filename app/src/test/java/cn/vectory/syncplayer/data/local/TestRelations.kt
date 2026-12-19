package cn.vectory.syncplayer.data.local

import cn.vectory.syncplayer.data.local.entity.SyncRelationEntity
import cn.vectory.syncplayer.data.local.entity.SyncSourceEntity

internal suspend fun AppDatabase.insertTestRelations(vararg ids: Long) {
    val sourceId = syncSourceDao().upsert(SyncSourceEntity(
        name = "source", protocol = "SMB", host = "localhost", port = 445,
        username = "", encryptedPassword = ""
    ))
    for (id in ids) {
        syncRelationDao().upsert(SyncRelationEntity(
            id = id, name = "relation-$id", syncSourceId = sourceId,
            remotePath = "remote", localBasePath = "media-$id"
        ))
    }
}
