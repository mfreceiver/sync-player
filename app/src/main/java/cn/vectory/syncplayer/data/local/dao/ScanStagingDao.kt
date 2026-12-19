package cn.vectory.syncplayer.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import cn.vectory.syncplayer.data.local.entity.ScanEntity
import cn.vectory.syncplayer.data.local.entity.ScanEntryEntity

@Dao
interface ScanStagingDao {
    @Insert
    suspend fun insertScan(scan: ScanEntity): Long

    @Insert
    suspend fun insertEntries(entries: List<ScanEntryEntity>)

    @Query("SELECT state FROM scan WHERE id = :scanId")
    suspend fun getState(scanId: Long): String?

    @Query("UPDATE scan SET state = :state WHERE id = :scanId AND state = 'OPEN'")
    suspend fun finishScan(scanId: Long, state: String): Int

    @Query("SELECT * FROM scan_entry WHERE scanId = :scanId ORDER BY remoteRelativePath")
    suspend fun getEntries(scanId: Long): List<ScanEntryEntity>

    @Query("""
        DELETE FROM scan
        WHERE (state = 'OPEN' AND sessionId != :sessionId)
           OR (state != 'OPEN' AND id NOT IN (
                SELECT id FROM scan WHERE state != 'OPEN' ORDER BY id DESC LIMIT :keep
           ))
    """)
    suspend fun purgeStaleScans(sessionId: String, keep: Int)
}
