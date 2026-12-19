package cn.vectory.syncplayer.data.local

import androidx.room.withTransaction
import cn.vectory.syncplayer.data.local.entity.ScanEntity
import cn.vectory.syncplayer.data.local.entity.ScanEntryEntity
import cn.vectory.syncplayer.domain.model.MediaKind
import java.util.UUID
import javax.inject.Inject

data class ScanEntry(
    val remoteRelativePath: String,
    val name: String,
    val sizeBytes: Long,
    val mtimeMillis: Long,
    val isDirectory: Boolean,
    val mediaKind: MediaKind
)

class ScanStagingStore @Inject constructor(private val db: AppDatabase) {
    private val dao = db.scanStagingDao()

    suspend fun openScan(relationId: Long): Long =
        dao.insertScan(ScanEntity(relationId, sessionId))

    suspend fun appendEntries(scanId: Long, entries: List<ScanEntry>) {
        db.withTransaction {
            check(dao.getState(scanId) == "OPEN")
            dao.insertEntries(entries.map { entry ->
                ScanEntryEntity(
                    scanId = scanId,
                    remoteRelativePath = entry.remoteRelativePath,
                    name = entry.name,
                    sizeBytes = entry.sizeBytes,
                    mtimeMillis = entry.mtimeMillis,
                    isDirectory = entry.isDirectory,
                    mediaKind = entry.mediaKind
                )
            })
        }
    }

    suspend fun markComplete(scanId: Long) {
        check(dao.finishScan(scanId, "COMPLETE") == 1)
    }

    suspend fun markFailed(scanId: Long) {
        dao.finishScan(scanId, "FAILED")
    }

    /** Throws if the snapshot is unavailable. An empty list means a complete, empty scan. */
    suspend fun loadCompleteEntries(scanId: Long): List<ScanEntry> =
        db.withTransaction {
            check(dao.getState(scanId) == "COMPLETE")
            dao.getEntries(scanId).map { entity ->
                ScanEntry(
                    remoteRelativePath = entity.remoteRelativePath,
                    name = entity.name,
                    sizeBytes = entity.sizeBytes,
                    mtimeMillis = entity.mtimeMillis,
                    isDirectory = entity.isDirectory,
                    mediaKind = entity.mediaKind
                )
            }
        }

    suspend fun purgeStaleScans(keep: Int = 3) {
        require(keep >= 0)
        dao.purgeStaleScans(sessionId, keep)
    }

    private companion object {
        // A different session means its OPEN scans were interrupted by process exit.
        val sessionId: String = UUID.randomUUID().toString()
    }
}
