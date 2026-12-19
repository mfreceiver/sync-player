package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.dao.VideoItemDao
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.storage.DatasetIdSource
import cn.vectory.syncplayer.storage.MediaProbeState
import cn.vectory.syncplayer.storage.StorageRef
import cn.vectory.syncplayer.storage.VolumeResolver
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.Runs
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanStorageProbeTest {

    /**
     * 端口替身（Stage 7b：探针只经 [SyncStoragePort] 触达 store）。严格桩：卷恢复按端口默认
     * no-op 桩上；探测结果由各测试按需追加，未桩即调用会以 MockKException 失败。
     */
    private fun port(): SyncStoragePort = mockk<SyncStoragePort>().also {
        coEvery { it.restoreVolumesAtStartup() } just Runs
    }

    @Test
    fun `row lookup splits IDs at the SQLite bind limit`() = runTest {
        val dao = mockk<VideoItemDao>()
        coEvery { dao.getStorageByIds(any()) } returns emptyList()
        val probe = ScanStorageProbe(
            dao, DatasetIdSource { error("No encrypted rows") }, mockk(),
            StandardTestDispatcher(testScheduler), port()
        )
        val ids = (1L..1_801L).toList()

        probe.load(ids)

        coVerifyOrder {
            dao.getStorageByIds(ids.subList(0, 900))
            dao.getStorageByIds(ids.subList(900, 1_800))
            dao.getStorageByIds(ids.subList(1_800, 1_801))
        }
        coVerify(exactly = 3) { dao.getStorageByIds(any()) }
    }

    @Test
    fun `batches row lookup and preserves plain external pending and missing row probes`() = runTest {
        val dao = mockk<VideoItemDao>()
        val storagePort = port()
        val resolver = mockk<VolumeResolver>()
        var datasetReads = 0
        val probe = ScanStorageProbe(
            dao, DatasetIdSource { datasetReads++; "dataset" }, resolver,
            StandardTestDispatcher(testScheduler), storagePort
        )
        coEvery { dao.getStorageByIds(listOf(1L, 2L, 3L, 4L, 5L, 6L)) } returns listOf(
            StorageRow(1, "internal", "PLAIN", "READY", null, null),
            StorageRow(2, "external:test", "CTR_V2", "READY", "a".repeat(32), ByteArray(8)),
            StorageRow(3, "external:test", "CTR_V2", "READY", "b".repeat(32), ByteArray(8)),
            StorageRow(4, "external:test", "CTR_V2", "PENDING", null, null),
            StorageRow(5, "external:offline", "CTR_V2", "PENDING", null, null),
            // 6: never returned by the DAO
        )
        every { resolver.isAvailable(any()) } answers { firstArg<String>() != "external:offline" }
        coEvery { storagePort.probeFinalized(any<StorageRef>(), 42) } returns MediaProbeState.VALID

        val batch = probe.load((1L..6L).toList())

        assertEquals(List(3) { MediaProbeState.VALID }, (1L..3L).map { batch.probe(it, 42) })
        assertEquals(MediaProbeState.MISSING, batch.probe(4, 42))
        assertEquals(MediaProbeState.IO_ERROR, batch.probe(5, 42))
        assertEquals(MediaProbeState.IO_ERROR, batch.probe(6, 42))
        assertEquals(1, datasetReads)
        coVerify(exactly = 1) { dao.getStorageByIds(any()) }
        coVerify(exactly = 3) { storagePort.probeFinalized(any<StorageRef>(), 42) }
    }

    @Test
    fun `malformed ready rows are IO_ERROR and never reach the file probe`() = runTest {
        val dao = mockk<VideoItemDao>()
        val storagePort = port()
        val resolver = mockk<VolumeResolver>()
        val probe = ScanStorageProbe(
            dao, DatasetIdSource { "dataset" }, resolver,
            StandardTestDispatcher(testScheduler), storagePort
        )
        coEvery { dao.getStorageByIds(any()) } returns listOf(
            // READY without IV/generation: previously probed as MISSING → repair download.
            StorageRow(1, "external:test", "CTR_V2", "READY", null, null),
            // Encrypted layout on the internal volume / plain layout on an external one.
            StorageRow(2, "internal", "CTR_V2", "READY", "a".repeat(32), ByteArray(8)),
            StorageRow(3, "external:test", "PLAIN", "READY", null, null),
            // PENDING that already carries a generation.
            StorageRow(4, "external:test", "CTR_V2", "PENDING", "a".repeat(32), null),
            // Unknown state value.
            StorageRow(5, "external:test", "CTR_V2", "PAUSED", "b".repeat(32), ByteArray(8)),
            // Illegal path components.
            StorageRow(6, "external:test", "CTR_V2", "READY", "../x", ByteArray(8)),
            StorageRow(7, "external:test", "CTR_V2", "READY", "c".repeat(32), ByteArray(7))
        )
        every { resolver.isAvailable(any()) } returns true

        val batch = probe.load((1L..7L).toList())

        assertEquals(List(7) { MediaProbeState.IO_ERROR }, (1L..7L).map { batch.probe(it, 42) })
        coVerify(exactly = 0) { storagePort.probeFinalized(any<StorageRef>(), any()) }
    }

    @Test
    fun `volume that disappears during the probe is IO_ERROR not missing`() = runTest {
        val dao = mockk<VideoItemDao>()
        val storagePort = port()
        val resolver = mockk<VolumeResolver>()
        var available = true
        val probe = ScanStorageProbe(
            dao, DatasetIdSource { "dataset" }, resolver,
            StandardTestDispatcher(testScheduler), storagePort
        )
        coEvery { dao.getStorageByIds(any()) } returns listOf(
            StorageRow(1, "external:test", "CTR_V2", "READY", "a".repeat(32), ByteArray(8))
        )
        every { resolver.isAvailable("external:test") } answers { available }
        coEvery { storagePort.probeFinalized(any<StorageRef>(), 42) } answers {
            available = false // card unmounted while the attribute read was in flight
            MediaProbeState.MISSING
        }

        val batch = probe.load(listOf(1L))

        assertEquals(MediaProbeState.IO_ERROR, batch.probe(1, 42))
    }

    @Test
    fun `size mismatch between caller and row is not probed`() = runTest {
        val dao = mockk<VideoItemDao>()
        val storagePort = port()
        val resolver = mockk<VolumeResolver>()
        val probe = ScanStorageProbe(
            dao, DatasetIdSource { "dataset" }, resolver,
            StandardTestDispatcher(testScheduler), storagePort
        )
        coEvery { dao.getStorageByIds(any()) } returns listOf(
            StorageRow(1, "external:test", "CTR_V2", "READY", "a".repeat(32), ByteArray(8))
        )
        every { resolver.isAvailable(any()) } returns true
        coEvery { storagePort.probeFinalized(any<StorageRef>(), 42) } returns MediaProbeState.VALID

        val batch = probe.load(listOf(1L))

        assertEquals(MediaProbeState.VALID, batch.probe(1, 42))
        assertEquals(MediaProbeState.IO_ERROR, batch.probe(1, 41))
        coVerify(exactly = 1) { storagePort.probeFinalized(any<StorageRef>(), any()) }
    }

    @Test
    fun `cold dryRun with external rows restores volumes before probing`() = runTest {
        val dao = mockk<VideoItemDao>()
        val resolver = mockk<VolumeResolver>()
        val storagePort = port()
        var available = false
        coEvery { storagePort.restoreVolumesAtStartup() } answers { available = true }
        coEvery { dao.getStorageByIds(listOf(1L)) } returns listOf(
            StorageRow(1, "external:test", "CTR_V2", "READY", "a".repeat(32), ByteArray(8))
        )
        every { resolver.isAvailable("external:test") } answers { available }
        coEvery { storagePort.probeFinalized(any<StorageRef>(), 42) } returns MediaProbeState.VALID
        val probe = ScanStorageProbe(
            dao, DatasetIdSource { "dataset" }, resolver,
            StandardTestDispatcher(testScheduler), storagePort
        )

        val batch = probe.load(listOf(1L))

        assertEquals(MediaProbeState.VALID, batch.probe(1, 42))
        coVerifyOrder {
            storagePort.restoreVolumesAtStartup()
            dao.getStorageByIds(listOf(1L))
        }
        coVerify(exactly = 1) { storagePort.probeFinalized(any<StorageRef>(), 42) }

        val offlinePort = mockk<SyncStoragePort>(relaxed = true)
        available = false
        val offlineProbe = ScanStorageProbe(
            dao, DatasetIdSource { "dataset" }, resolver,
            StandardTestDispatcher(testScheduler), offlinePort
        )
        assertEquals(MediaProbeState.IO_ERROR, offlineProbe.load(listOf(1L)).probe(1, 42))
        coVerify(exactly = 1) { offlinePort.restoreVolumesAtStartup() }
        coVerify(exactly = 0) { offlinePort.probeFinalized(any<StorageRef>(), any()) }
    }

    // ---- Stage 7b：探针只经端口 ----

    @Test
    fun `probe goes through the port and never touches the store directly`() = runTest {
        // 构造签名里已经没有 store：文件探测只能经端口的 ref 级成员（不走会读 DB 的按 id 成员）。
        val dao = mockk<VideoItemDao>()
        val resolver = mockk<VolumeResolver>()
        val storagePort = port()
        coEvery { dao.getStorageByIds(any()) } returns listOf(
            StorageRow(1, "external:test", "CTR_V2", "READY", "a".repeat(32), ByteArray(8))
        )
        every { resolver.isAvailable(any()) } returns true
        coEvery { storagePort.probeFinalized(any<StorageRef>(), 42) } returns MediaProbeState.VALID
        val probe = ScanStorageProbe(
            dao, DatasetIdSource { "dataset" }, resolver,
            StandardTestDispatcher(testScheduler), storagePort
        )

        val batch = probe.load(listOf(1L))

        assertEquals(MediaProbeState.VALID, batch.probe(1, 42))
        coVerify(exactly = 1) {
            storagePort.probeFinalized(
                match<StorageRef> { it.id == 1L && it.volumeId == "external:test" && it.datasetId == "dataset" }, 42
            )
        }
        coVerify(exactly = 0) { storagePort.probeFinalized(any<Long>(), any()) }
    }

    @Test
    fun `cancellation thrown by the port propagates unchanged`() = runTest {
        val dao = mockk<VideoItemDao>()
        val storagePort = port()
        val resolver = mockk<VolumeResolver>()
        val ce = CancellationException("probe-ce")
        coEvery { dao.getStorageByIds(any()) } returns listOf(
            StorageRow(1, "external:test", "CTR_V2", "READY", "a".repeat(32), ByteArray(8))
        )
        every { resolver.isAvailable(any()) } returns true
        coEvery { storagePort.probeFinalized(any<StorageRef>(), 42) } throws ce
        val probe = ScanStorageProbe(
            dao, DatasetIdSource { "dataset" }, resolver,
            StandardTestDispatcher(testScheduler), storagePort
        )

        val thrown = try {
            probe.load(listOf(1L)).probe(1, 42)
            null
        } catch (t: Throwable) {
            t
        }

        // CE 穿过 withContext(ioDispatcher) 边界时会被协程机制做栈恢复拷贝：类型与 message 不变，身份不保证。
        assertTrue(thrown is CancellationException)
        assertEquals("probe-ce", thrown?.message)
    }

    @Test
    fun `an exception escaping the port is reported as a transient storage error`() = runTest {
        // 端口契约是「仅 CE 传播」；非合规实现漏出的异常不得变成 MISSING/VALID，也不得原样裸抛。
        val dao = mockk<VideoItemDao>()
        val storagePort = port()
        val resolver = mockk<VolumeResolver>()
        coEvery { dao.getStorageByIds(any()) } returns listOf(
            StorageRow(1, "external:test", "CTR_V2", "READY", "a".repeat(32), ByteArray(8))
        )
        every { resolver.isAvailable(any()) } returns true
        coEvery { storagePort.probeFinalized(any<StorageRef>(), 42) } throws IOException("boom")
        val probe = ScanStorageProbe(
            dao, DatasetIdSource { "dataset" }, resolver,
            StandardTestDispatcher(testScheduler), storagePort
        )

        val thrown = try {
            probe.load(listOf(1L)).probe(1, 42)
            null
        } catch (t: Throwable) {
            t
        }

        assertTrue(thrown is SyncException)
        assertEquals(SyncErrorCode.STORAGE_IO_TRANSIENT, (thrown as SyncException).code)
        assertEquals(SyncOperation.SCAN, thrown.operation)
    }

    private fun StorageRow(
        id: Long,
        volumeId: String,
        format: String,
        state: String,
        generation: String?,
        iv: ByteArray?,
        size: Long = 42L
    ) = VideoItemDao.StorageRow(id, volumeId, format, state, generation, iv, size)
}
