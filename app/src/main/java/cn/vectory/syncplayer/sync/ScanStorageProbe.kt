package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.dao.VideoItemDao
import cn.vectory.syncplayer.domain.coroutines.IoDispatcher
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.storage.DatasetIdSource
import cn.vectory.syncplayer.storage.MediaFinalProbe
import cn.vectory.syncplayer.storage.MediaProbeState
import cn.vectory.syncplayer.storage.StorageFormat
import cn.vectory.syncplayer.storage.VolumeResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** Fits Android SQLite's bind parameter limit, including on engines limited to 999. */
internal const val STORAGE_LOOKUP_BATCH_SIZE = 900

class ScanStorageProbe @Inject constructor(
    private val dao: VideoItemDao,
    private val datasetIdSource: DatasetIdSource,
    private val volumes: VolumeResolver,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    /** Stage 7b：store 只经端口触达——卷恢复与 final 探测都走这里。 */
    private val storagePort: SyncStoragePort,
) {
    suspend fun load(ids: List<Long>): MediaFinalProbe {
        // P1-3: join the shared, throttled volume restoration before the first probe. A cold
        // dryRun must neither race SyncPlayerApp.initStorage nor miss a card re-inserted after
        // a failed restore (retry is throttled to 10s; a still-missing card fails closed below).
        storagePort.restoreVolumesAtStartup()
        val rows = ids.chunked(STORAGE_LOOKUP_BATCH_SIZE)
            .flatMap { dao.getStorageByIds(it) }
            .associateBy { it.id }
        val datasetId = if (rows.values.any {
            it.storageFormat == StorageFormat.CTR_V2.name && it.generation != null && it.iv != null
        }) {
            try {
                datasetIdSource()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        } else null
        return MediaFinalProbe { id, size ->
            val row = rows[id] ?: return@MediaFinalProbe MediaProbeState.IO_ERROR
            withContext(ioDispatcher) { probe(row, size, datasetId) }
        }
    }

    /**
     * Same row classification as [SyncStoragePort.resolveRemovalRef] / [SyncStoragePort.probeFinalized]:
     * only an explicit PENDING row (no IV, no generation) on a reachable volume reports
     * [MediaProbeState.MISSING]. Every malformed combination — READY without IV or generation,
     * wrong format for the volume, unknown state — is [MediaProbeState.IO_ERROR], which the
     * scanner turns into an E8 abort instead of deriving a repair download over a live file.
     * The volume is re-checked after the probe so a card unmounted mid-read is not reported
     * as "missing" (NoSuchFileException on a vanished mount point).
     *
     * The file probe itself goes through [SyncStoragePort.probeFinalized] (ref level, no DB
     * read): the port folds storage failures into [MediaProbeState.IO_ERROR], so this class
     * no longer maps store exceptions to precise sync codes — the scanner only ever sees
     * IO_ERROR (→ `STORAGE_ERROR`, E8) or a cancellation.
     */
    private suspend fun probe(row: VideoItemDao.StorageRow, size: Long, datasetId: String?): MediaProbeState {
        // The scanner always probes with the row's own size; anything else is a caller bug.
        if (size != row.fileSize) return MediaProbeState.IO_ERROR
        val ref = when (val resolved = resolveRowRef(
            row.id, row.volumeId, row.storageFormat, row.storageState, row.fileSize, row.generation, row.iv, datasetId
        )) {
            RowRefResolution.Invalid -> return MediaProbeState.IO_ERROR
            is RowRefResolution.Pending ->
                return if (volumes.isAvailable(resolved.volumeId)) MediaProbeState.MISSING else MediaProbeState.IO_ERROR
            is RowRefResolution.Ready -> resolved.ref
        }
        if (!volumes.isAvailable(ref.volumeId)) return MediaProbeState.IO_ERROR
        val outcome = try {
            storagePort.probeFinalized(ref, size)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SyncException) {
            throw e
        } catch (e: Exception) {
            // 端口契约是「仅 CE 传播」；这里是契约之外的兜底（非合规实现/替身），fail-closed。
            throw SyncException(SyncErrorCode.STORAGE_IO_TRANSIENT, SyncOperation.SCAN, cause = e)
        }
        return if (volumes.isAvailable(ref.volumeId)) outcome else MediaProbeState.IO_ERROR
    }
}
