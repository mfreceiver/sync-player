package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.storage.StorageFormat
import org.junit.Assert.assertEquals
import org.junit.Test

class RemovalContractTest {
    private val plain = VideoItemEntity(id = 1, relativePath = "a", fileName = "a", fileSize = 4)
    private val ctr = plain.copy(volumeId = "external:card", storageFormat = "CTR_V2", generation = "g", iv = ByteArray(8))

    @Test fun historicalDefaultsArePlainReady() {
        val ready = classifyRemovalRef(plain, null) as RefResolution.Ready
        assertEquals(StorageFormat.PLAIN, ready.snapshot.ref.format)
    }

    @Test fun distinguishesAbsentPendingAndReady() {
        assertEquals(RefResolution.NoRow, classifyRemovalRef(null, null))
        for (row in listOf(plain, ctr)) {
            val pending = row.copy(storageState = "PENDING", generation = null, iv = null)
            assertEquals(RefResolution.Pending(row.id, row.volumeId), classifyRemovalRef(pending, null))
        }
        val ready = classifyRemovalRef(ctr, "ds") as RefResolution.Ready
        assertEquals(StorageFormat.CTR_V2, ready.snapshot.ref.format)
    }

    @Test fun snapshotMatchesOnlyTheOriginalVersion() {
        fun snapshot(row: VideoItemEntity, dataset: String) =
            (classifyRemovalRef(row, dataset) as RefResolution.Ready).snapshot

        val expected = snapshot(ctr, "ds")
        val candidates = listOf(
            snapshot(ctr.copy(iv = ctr.iv?.copyOf()), "ds"),
            snapshot(ctr, "other"),
            snapshot(ctr.copy(generation = "next"), "ds"),
            snapshot(ctr.copy(iv = ByteArray(8) { 1 }), "ds"),
            snapshot(ctr.copy(dateSynced = ctr.dateSynced + 1), "ds"),
        )
        assertEquals(1, candidates.take(1).count(expected::matches))
        assertEquals(0, candidates.drop(1).count(expected::matches))
    }

    @Test fun rejectsInvalidCombinations() {
        for (row in listOf(
            ctr.copy(storageFormat = "?"), ctr.copy(storageState = "?"),
            ctr.copy(iv = null), ctr.copy(generation = null), ctr.copy(iv = ByteArray(7)),
            ctr.copy(storageState = "PENDING", generation = null), ctr.copy(generation = "../g"),
            plain.copy(volumeId = ctr.volumeId), ctr.copy(volumeId = plain.volumeId),
            plain.copy(generation = "g"), plain.copy(fileSize = -1),
        )) {
            assertEquals(SyncErrorCode.STORAGE_ERROR, (classifyRemovalRef(row, "ds") as RefResolution.Invalid).code)
        }
        for (dataset in listOf(null, "", ".", "..", "other/ds")) {
            assertEquals(SyncErrorCode.STORAGE_ERROR, (classifyRemovalRef(ctr, dataset) as RefResolution.Invalid).code)
        }
    }
}
