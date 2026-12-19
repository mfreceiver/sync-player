package cn.vectory.syncplayer.sync

import android.content.Context
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.local.dao.StorageDatasetDao
import cn.vectory.syncplayer.data.local.entity.StorageDatasetEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.repository.UserPreferencesRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.storage.MediaFileStore
import cn.vectory.syncplayer.storage.MediaProbeState
import cn.vectory.syncplayer.storage.StorageAccessFailure
import cn.vectory.syncplayer.storage.StorageFormat
import cn.vectory.syncplayer.storage.StorageRef
import cn.vectory.syncplayer.storage.VolumeReadiness
import cn.vectory.syncplayer.storage.VolumeIds
import cn.vectory.syncplayer.storage.VolumeTarget
import cn.vectory.syncplayer.storage.ExternalCandidate
import cn.vectory.syncplayer.storage.MediaVolumeRegistry
import dagger.Lazy
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * P2-18 / P1-6（sol）· 缺卡重插与冷启动登记恢复：
 *  - 缺卡：持久化登记集合**不被裁剪**（拔卡≠注销），默认卷选择保留、绝不回落 internal。
 *  - 插回/冷启动：restoreVolumesAtStartup 按 persisted 集重登记，并恢复用户默认卷选择。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class DualVolumeSyncStoragePortTest {

    private val store = mockk<MediaFileStore>(relaxed = true)
    private val storeLazy = mockk<Lazy<MediaFileStore>>()
    private val registry = mockk<MediaVolumeRegistry>(relaxed = true)
    private val videoRepository = mockk<VideoRepository>(relaxed = true)
    private val datasetDao = mockk<StorageDatasetDao>()
    private val prefs = mockk<UserPreferencesRepository>(relaxed = true)
    private val context = mockk<Context>()
    private val dispatcher: TestDispatcher = StandardTestDispatcher()
    private val readiness = VolumeReadiness()
    private var mounted = false
    private var elapsedMs = 0L

    private val candidate = ExternalCandidate(uuid = "u1", dir = File("/tmp/ext"))
    private val otherCandidate = ExternalCandidate(uuid = "u2", dir = File("/tmp/ext2"))
    private val row = VideoItemEntity(
        id = 42, relativePath = "f.mp4", fileName = "f.mp4", fileSize = 10,
        volumeId = "external:u1", storageFormat = "CTR_V2", generation = "gen", iv = ByteArray(8)
    )

    private lateinit var sut: DualVolumeSyncStoragePort

    /** [row] 的规范 ref：ref 级探测入口的入参（调用方已分类行、持有 ref，不再读 DB）。 */
    private fun rowRef() = StorageRef(
        row.id, row.volumeId, "ds", row.generation, StorageFormat.CTR_V2, ByteArray(8), row.fileSize
    )

    @Before
    fun setUp() {
        every { storeLazy.get() } returns store
        coEvery { datasetDao.get() } returns StorageDatasetEntity(datasetId = "ds")
        coEvery { prefs.getRegisteredExternalVolumes() } returns setOf("u1")
        coEvery { prefs.getDefaultWriteVolume() } returns "external:u1"
        every { registry.enumerateExternalCandidates() } returns emptyList() // 缺卡
        every { registry.registerExternal(candidate, "ds") } answers {
            mounted = true
            row.volumeId
        }
        every { registry.setDefaultWriteVolume(any()) } returns true
        every { registry.defaultWriteTarget() } returns VolumeTarget(VolumeIds.INTERNAL)
        every { registry.isAvailable(row.volumeId) } answers { mounted }
        every { registry.resolve(row.volumeId) } returns null
        every { registry.registeredVolumeIds() } returns listOf(VolumeIds.INTERNAL)
        sut = DualVolumeSyncStoragePort(
            storeLazy, registry, videoRepository, datasetDao, prefs, dispatcher, readiness, context, { elapsedMs },
        )
    }

    @Test
    fun `volume configuration writers wait for the sync commit gate`() = runTest(dispatcher) {
        sut.restoreVolumesAtStartup()
        every { registry.enumerateExternalCandidates() } returns listOf(otherCandidate)
        val selectedId = VolumeIds.external(otherCandidate.uuid)
        every { registry.registerExternal(otherCandidate, "ds") } returns selectedId
        val operations = SyncConfigurationWrites.mutex.withLock {
            val switch = async { sut.setDefaultWriteVolume(VolumeIds.INTERNAL) }
            val register = async { sut.registerExternalVolume(selectedId) }
            val unregister = async { sut.unregisterExternalVolume(row.volumeId) }
            runCurrent()

            verify(exactly = 0) { registry.setDefaultWriteVolume(VolumeIds.INTERNAL) }
            verify(exactly = 0) { registry.registerExternal(any(), any()) }
            verify(exactly = 0) { registry.unregisterExternal(any()) }
            listOf(switch, register, unregister)
        }
        assertTrue(operations.all { it.await() })
    }

    @Test
    fun `candidate listing marks persisted registrations and distinguishes equal descriptions`() = runTest(dispatcher) {
        val storageManager = mockk<StorageManager>()
        val systemVolume = mockk<StorageVolume>()
        val otherSystemVolume = mockk<StorageVolume>()
        every { context.getSystemService(StorageManager::class.java) } returns storageManager
        every { storageManager.getStorageVolume(candidate.dir) } returns systemVolume
        every { storageManager.getStorageVolume(otherCandidate.dir) } returns otherSystemVolume
        every { systemVolume.uuid } returns candidate.uuid
        every { otherSystemVolume.uuid } returns otherCandidate.uuid
        every { systemVolume.getDescription(context) } returns "SD card"
        every { otherSystemVolume.getDescription(context) } returns "SD card"
        every { context.getString(R.string.storage_volume_numbered, any<String>(), any<Int>()) } answers {
            secondArg<Array<*>>().joinToString(" ")
        }
        every { registry.enumerateExternalCandidates() } returns listOf(otherCandidate, candidate)

        val cards = sut.listExternalCandidates()

        assertEquals(listOf(row.volumeId, VolumeIds.external(otherCandidate.uuid)), cards.map { it.volumeId })
        assertEquals(listOf(true, false), cards.map { it.isRegistered })
        assertEquals(2, cards.map { it.label }.distinct().size)
        verify(exactly = 1) { context.getString(R.string.storage_volume_numbered, any<String>(), 1) }
        verify(exactly = 1) { context.getString(R.string.storage_volume_numbered, any<String>(), 2) }
        verify(exactly = 0) { registry.registerExternal(any(), any()) }
    }

    @Test
    fun `candidate label falls back when system description exposes a path or UUID`() = runTest(dispatcher) {
        val storageManager = mockk<StorageManager>()
        val systemVolume = mockk<StorageVolume>()
        every { context.getSystemService(StorageManager::class.java) } returns storageManager
        every { storageManager.getStorageVolume(candidate.dir) } returns systemVolume
        every { systemVolume.uuid } returns candidate.uuid
        every { systemVolume.getDescription(context) } returnsMany listOf(candidate.dir.path, candidate.uuid.uppercase())
        every { context.getString(R.string.storage_volume_external) } returns "SD card"
        every { registry.enumerateExternalCandidates() } returns listOf(candidate)

        repeat(2) {
            val card = sut.listExternalCandidates().single()
            assertFalse(card.label.contains(candidate.dir.path))
            assertFalse(card.label.contains(candidate.uuid, ignoreCase = true))
        }
        verify(exactly = 2) { context.getString(R.string.storage_volume_external) }
    }

    @Test
    fun `registration probes only the selected candidate and preserves default volume preference`() = runTest(dispatcher) {
        val selectedId = VolumeIds.external(otherCandidate.uuid)
        every { registry.enumerateExternalCandidates() } returns listOf(candidate, otherCandidate)
        every { registry.registerExternal(otherCandidate, "ds") } returns selectedId

        assertTrue(sut.registerExternalVolume(selectedId))

        verify(exactly = 1) { registry.registerExternal(otherCandidate, "ds") }
        verify(exactly = 0) { registry.registerExternal(candidate, any()) }
        coVerify(exactly = 1) { prefs.setRegisteredExternalVolumes(setOf(candidate.uuid, otherCandidate.uuid)) }
        coVerify(exactly = 0) { prefs.setDefaultWriteVolume(any()) }
    }

    @Test
    fun `registration refuses a missing candidate or failed capability probe`() = runTest(dispatcher) {
        every { registry.enumerateExternalCandidates() } returns listOf(otherCandidate)
        every { registry.registerExternal(otherCandidate, "ds") } returns null

        assertFalse(sut.registerExternalVolume(row.volumeId))
        assertFalse(sut.registerExternalVolume(VolumeIds.external(otherCandidate.uuid)))

        verify(exactly = 1) { registry.registerExternal(otherCandidate, "ds") }
        verify(exactly = 0) { registry.registerExternal(candidate, any()) }
        coVerify(exactly = 0) { prefs.setRegisteredExternalVolumes(any()) }
    }

    @Test
    fun `registration rolls back the runtime change when saving its preference fails`() = runTest(dispatcher) {
        val selectedId = VolumeIds.external(otherCandidate.uuid)
        val error = SyncException(SyncErrorCode.DATABASE_ERROR, SyncOperation.DOWNLOAD)
        every { registry.enumerateExternalCandidates() } returns listOf(otherCandidate)
        every { registry.registerExternal(otherCandidate, "ds") } returns selectedId
        coEvery { prefs.setRegisteredExternalVolumes(any()) } throws error

        assertEquals(error, runCatching { sut.registerExternalVolume(selectedId) }.exceptionOrNull())
        verify(exactly = 1) { registry.unregisterExternal(selectedId) }
        coVerify(exactly = 0) { prefs.setDefaultWriteVolume(any()) }
    }

    @Test
    fun `no argument registration delegates only when one unregistered candidate exists`() = runTest(dispatcher) {
        val selectedId = VolumeIds.external(otherCandidate.uuid)
        every { context.getSystemService(StorageManager::class.java) } returns null
        every { context.getString(R.string.storage_volume_external) } returns "SD card"
        every { context.getString(R.string.storage_volume_numbered, any<String>(), any<Int>()) } returns "SD"
        every { registry.enumerateExternalCandidates() } returns listOf(candidate, otherCandidate)
        every { registry.registerExternal(otherCandidate, "ds") } returns selectedId

        coEvery { prefs.getRegisteredExternalVolumes() } returns emptySet()
        assertEquals(null, sut.registerExternalVolume())
        verify(exactly = 0) { registry.registerExternal(any(), any()) }

        coEvery { prefs.getRegisteredExternalVolumes() } returns setOf(candidate.uuid)
        assertEquals(selectedId, sut.registerExternalVolume())
        verify(exactly = 1) { registry.registerExternal(otherCandidate, "ds") }
    }

    @Test
    fun `unregistering the default card restores internal storage without deleting media`() = runTest(dispatcher) {
        assertTrue(sut.unregisterExternalVolume(row.volumeId))

        verify(exactly = 1) { registry.unregisterExternal(row.volumeId) }
        coVerify(exactly = 1) { prefs.setRegisteredExternalVolumes(emptySet()) }
        coVerify(exactly = 1) { prefs.setDefaultWriteVolume(VolumeIds.INTERNAL) }
        verify { store wasNot Called }
    }

    @Test
    fun `missing card keeps persisted registration and default volume choice`() = runTest(dispatcher) {
        sut.restoreVolumesAtStartup()

        // P1-6：缺卡不清登记——绝不把 persisted 集合改写为空。
        coVerify(exactly = 0) { prefs.setRegisteredExternalVolumes(any()) }
        // 默认卷选择保留（恢复尝试失败可接受），且绝不回落+持久化 internal。
        verify(atLeast = 1) { registry.setDefaultWriteVolume("external:u1") }
        coVerify(exactly = 0) { prefs.setDefaultWriteVolume(VolumeIds.INTERNAL) }

        // 快照仍返回用户选择的卷（后续按 STORAGE_UNAVAILABLE 结构化停派），不静默写内部。
        assertEquals("external:u1", sut.snapshotDefaultVolume().volumeId)
    }

    @Test
    fun `reinserted card is re-registered from persisted set at startup`() = runTest(dispatcher) {
        every { registry.enumerateExternalCandidates() } returns listOf(candidate)

        sut.restoreVolumesAtStartup()

        // 冷启动恢复：按 persisted uuid 重登记，并尝试恢复默认卷。
        verify(atLeast = 1) { registry.registerExternal(candidate, "ds") }
        verify(atLeast = 1) { registry.setDefaultWriteVolume("external:u1") }
    }

    @Test
    fun coldScanAndStartupShareRecoveryEvenWhenOneWaiterCancels() = runTest(dispatcher) {
        val allowRestore = CompletableDeferred<Unit>()
        coEvery { prefs.getRegisteredExternalVolumes() } coAnswers {
            allowRestore.await()
            setOf(candidate.uuid)
        }
        every { registry.enumerateExternalCandidates() } returns listOf(candidate)
        coEvery { videoRepository.getById(row.id) } returns row
        coEvery { store.probeFinalized(any<StorageRef>(), row.fileSize) } returns MediaProbeState.VALID

        val startup = async { sut.restoreVolumesAtStartup() }
        val firstProbe = async { sut.probeFinalized(row.id, row.fileSize) }
        val secondProbe = async { sut.probeFinalized(row.id, row.fileSize) }
        runCurrent()
        assertFalse(firstProbe.isCompleted)
        assertFalse(secondProbe.isCompleted)
        startup.cancelAndJoin()
        allowRestore.complete(Unit)

        assertEquals(MediaProbeState.VALID, firstProbe.await())
        assertEquals(MediaProbeState.VALID, secondProbe.await())
        withTimeout(1) { readiness.awaitReady() }
        verify(exactly = 1) { registry.enumerateExternalCandidates() }
        verify(exactly = 1) { registry.registerExternal(candidate, "ds") }
    }

    @Test
    fun missingVolumeFailsClosedAndRetryWaitsTenSeconds() = runTest(dispatcher) {
        coEvery { videoRepository.getById(row.id) } returns row
        val probe = suspend { sut.probeFinalized(row.id, row.fileSize) }

        assertEquals(MediaProbeState.IO_ERROR, probe())
        val error = runCatching { sut.checkMediaExistence(row.id) }.exceptionOrNull() as SyncException
        assertEquals(SyncErrorCode.STORAGE_UNAVAILABLE, error.code)
        every { registry.enumerateExternalCandidates() } returns listOf(candidate)
        elapsedMs = 9_999L
        assertEquals(MediaProbeState.IO_ERROR, probe())
        verify(exactly = 1) { registry.enumerateExternalCandidates() }

        elapsedMs = 10_000L
        coEvery { store.probeFinalized(any<StorageRef>(), row.fileSize) } returns MediaProbeState.VALID
        assertEquals(MediaProbeState.VALID, probe())
        elapsedMs = 30_000L
        assertEquals(MediaProbeState.VALID, probe())
        verify(exactly = 2) { registry.enumerateExternalCandidates() }
        verify(exactly = 1) { registry.registerExternal(candidate, "ds") }
    }

    @Test
    fun bothPortsReadOnlyDistinctVolumeProjection() = runTest(dispatcher) {
        val ids = setOf(VolumeIds.INTERNAL, row.volumeId)
        coEvery { videoRepository.getDistinctVolumeIds() } returns ids
        val legacy = LegacySyncStoragePort(storeLazy, videoRepository)

        assertEquals(ids, sut.ownedVolumeIds())
        assertEquals(ids, legacy.ownedVolumeIds())
        assertFalse(legacy.isVolumeAvailable(row.volumeId))
        coVerify(exactly = 2) { videoRepository.getDistinctVolumeIds() }
        coVerify(exactly = 0) { videoRepository.getAll() }
    }

    @Test
    fun cancelledOwnedRemovalDoesNotRunPostDeleteChecks() = runTest(dispatcher) {
        every { registry.resolve(VolumeIds.INTERNAL) } returns mockk()
        coEvery { store.deleteAllMedia() } throws CancellationException()

        val failure = runCatching { sut.removeOwned(VolumeIds.INTERNAL) }.exceptionOrNull()

        assertTrue(failure is CancellationException)
        verify(exactly = 0) { registry.isAvailable(VolumeIds.INTERNAL) }
    }

    @Test
    fun cancelledRestorationPropagatesAndSkipsProbe() = runTest(dispatcher) {
        coEvery { prefs.getRegisteredExternalVolumes() } throws CancellationException()
        coEvery { videoRepository.getById(row.id) } returns row

        val failure = runCatching { sut.probeFinalized(row.id, row.fileSize) }.exceptionOrNull()

        assertTrue(failure is CancellationException)
        coVerify(exactly = 0) { store.probeFinalized(any<StorageRef>(), any()) }
        verify(exactly = 0) { registry.enumerateExternalCandidates() }
    }

    // ---- ref 级 final 探测（Stage 7b：ScanStorageProbe 只经端口触达 store）----

    @Test
    fun `ref level final probe fails closed while the volume is unavailable`() = runTest(dispatcher) {
        mounted = false

        assertEquals(MediaProbeState.IO_ERROR, sut.probeFinalized(rowRef(), row.fileSize))
        coVerify(exactly = 0) { store.probeFinalized(any<StorageRef>(), any()) }
    }

    @Test
    fun `ref level final probe returns the store outcome on an available volume`() = runTest(dispatcher) {
        mounted = true
        val ref = rowRef()
        coEvery { store.probeFinalized(ref, row.fileSize) } returns MediaProbeState.SIZE_MISMATCH

        assertEquals(MediaProbeState.SIZE_MISMATCH, sut.probeFinalized(ref, row.fileSize))
        coVerify(exactly = 1) { store.probeFinalized(ref, row.fileSize) }
    }

    @Test
    fun `ref level final probe folds a store failure into IO_ERROR`() = runTest(dispatcher) {
        mounted = true
        coEvery { store.probeFinalized(any<StorageRef>(), row.fileSize) } throws
            StorageAccessFailure(StorageAccessFailure.Reason.VOLUME_UNAVAILABLE)

        assertEquals(MediaProbeState.IO_ERROR, sut.probeFinalized(rowRef(), row.fileSize))
    }

    @Test
    fun `ref level final probe reports a volume lost during the probe as IO_ERROR`() = runTest(dispatcher) {
        mounted = true
        coEvery { store.probeFinalized(any<StorageRef>(), row.fileSize) } answers {
            mounted = false // card unmounted while the attribute read was in flight
            MediaProbeState.MISSING
        }

        assertEquals(MediaProbeState.IO_ERROR, sut.probeFinalized(rowRef(), row.fileSize))
    }

    @Test
    fun `cancellation inside the ref level final probe propagates`() = runTest(dispatcher) {
        mounted = true
        coEvery { store.probeFinalized(any<StorageRef>(), row.fileSize) } throws CancellationException()

        val failure = runCatching { sut.probeFinalized(rowRef(), row.fileSize) }.exceptionOrNull()

        assertTrue(failure is CancellationException)
    }

    @Test
    fun `id level final probe shares the ref level guards`() = runTest(dispatcher) {
        // 按 id 入口的 Ready 分支就是 ref 级成员：store 异常折叠、探测后卷丢失复核都不因入口不同而不同。
        coEvery { videoRepository.getById(row.id) } returns row
        mounted = true
        coEvery { store.probeFinalized(any<StorageRef>(), row.fileSize) } answers {
            mounted = false
            MediaProbeState.MISSING
        }

        assertEquals(MediaProbeState.IO_ERROR, sut.probeFinalized(row.id, row.fileSize))
        mounted = true
        coEvery { store.probeFinalized(any<StorageRef>(), row.fileSize) } throws
            StorageAccessFailure(StorageAccessFailure.Reason.VOLUME_UNAVAILABLE)
        assertEquals(MediaProbeState.IO_ERROR, sut.probeFinalized(row.id, row.fileSize))
    }

    @Test
    fun cancelledOrErroredFirstRestoreStillOpensVolumeReadinessGate() = runTest(dispatcher) {
        coEvery { prefs.getRegisteredExternalVolumes() } throws CancellationException()

        val cancelFailure = runCatching { sut.restoreVolumesAtStartup() }.exceptionOrNull()
        assertTrue(cancelFailure is CancellationException)
        withTimeout(1) { readiness.awaitReady() }

        val freshReadiness = VolumeReadiness()
        val freshPrefs = mockk<UserPreferencesRepository>(relaxed = true)
        coEvery { freshPrefs.getRegisteredExternalVolumes() } throws AssertionError("oom-like")
        val freshSut = DualVolumeSyncStoragePort(
            storeLazy, registry, videoRepository, datasetDao, freshPrefs,
            dispatcher, freshReadiness, context, { elapsedMs },
        )

        val errorFailure = runCatching { freshSut.restoreVolumesAtStartup() }.exceptionOrNull()
        assertTrue(errorFailure is AssertionError)
        withTimeout(1) { freshReadiness.awaitReady() }
    }

    @Test
    fun `idempotent registration of available persisted card skips probe and prefs write`() = runTest(dispatcher) {
        mounted = true
        every { registry.enumerateExternalCandidates() } returns listOf(candidate)

        assertTrue(sut.registerExternalVolume(row.volumeId))

        verify(exactly = 0) { registry.registerExternal(any(), any()) }
        coVerify(exactly = 0) { prefs.setRegisteredExternalVolumes(any()) }
        verify(exactly = 1) { registry.setDefaultWriteVolume(row.volumeId) }
    }

    @Test
    fun `reactivating persisted default card restores default and clears retry backoff`() = runTest(dispatcher) {
        coEvery { prefs.getRegisteredExternalVolumes() } returns setOf("u1", "u2")
        sut.restoreVolumesAtStartup()
        verify(exactly = 1) { registry.enumerateExternalCandidates() }

        every { registry.enumerateExternalCandidates() } returns listOf(candidate)
        assertTrue(sut.registerExternalVolume(row.volumeId))

        verify(exactly = 1) { registry.registerExternal(candidate, "ds") }
        verify(atLeast = 2) { registry.setDefaultWriteVolume(row.volumeId) }

        // Backoff was cleared, so an immediate restore attempt retries without advancing elapsedMs.
        sut.restoreVolumesAtStartup()
        verify(exactly = 3) { registry.enumerateExternalCandidates() }
    }

    @Test
    fun `listVolumes forces restore during retry backoff and includes offline persisted cards`() = runTest(dispatcher) {
        sut.restoreVolumesAtStartup()
        verify(exactly = 1) { registry.enumerateExternalCandidates() }

        elapsedMs = 2_000L
        val offline = sut.listVolumes()
        assertEquals(listOf(VolumeIds.INTERNAL, row.volumeId), offline.map { it.volumeId })
        assertFalse(offline.last().isAvailable)
        assertTrue(offline.last().isDefault)
        verify(exactly = 2) { registry.enumerateExternalCandidates() }

        elapsedMs = 3_000L
        every { registry.enumerateExternalCandidates() } returns listOf(candidate)
        every { registry.registeredVolumeIds() } returns listOf(VolumeIds.INTERNAL, row.volumeId)
        val online = sut.listVolumes()
        assertTrue(online.first { it.volumeId == row.volumeId }.isAvailable)
        verify(exactly = 1) { registry.registerExternal(candidate, "ds") }
    }

    @Test
    fun `registration failure does not unregister previously registered runtime volume`() = runTest(dispatcher) {
        val selectedId = VolumeIds.external(otherCandidate.uuid)
        every { registry.enumerateExternalCandidates() } returns listOf(otherCandidate)
        every { registry.registeredVolumeIds() } returns listOf(VolumeIds.INTERNAL, selectedId)
        every { registry.registerExternal(otherCandidate, "ds") } returns selectedId
        coEvery { prefs.setRegisteredExternalVolumes(any()) } throws IllegalStateException("prefs")

        val thrown = runCatching { sut.registerExternalVolume(selectedId) }.exceptionOrNull()

        assertTrue(thrown is IllegalStateException)
        verify(exactly = 0) { registry.unregisterExternal(any()) }
    }

    @Test
    fun `registration pref write completes under NonCancellable when caller cancels`() = runTest(dispatcher) {
        val selectedId = VolumeIds.external(otherCandidate.uuid)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var savedSet: Set<String>? = null
        every { registry.enumerateExternalCandidates() } returns listOf(otherCandidate)
        every { registry.registerExternal(otherCandidate, "ds") } returns selectedId
        coEvery { prefs.setRegisteredExternalVolumes(any()) } coAnswers {
            entered.complete(Unit)
            release.await()
            savedSet = firstArg()
        }

        val job = async { sut.registerExternalVolume(selectedId) }
        runCurrent()
        entered.await()
        job.cancel()
        runCurrent()
        release.complete(Unit)
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(setOf(candidate.uuid, otherCandidate.uuid), savedSet)
        verify(exactly = 0) { registry.unregisterExternal(any()) }
    }

    @Test
    fun `candidate label sanitization rejects backslash blank cross card uuid mismatched uuid and control chars`() = runTest(dispatcher) {
        val storageManager = mockk<StorageManager>()
        val systemVolume = mockk<StorageVolume>()
        val otherSystemVolume = mockk<StorageVolume>()
        coEvery { prefs.getRegisteredExternalVolumes() } returns setOf("u3")
        every { context.getSystemService(StorageManager::class.java) } returns storageManager
        every { storageManager.getStorageVolume(candidate.dir) } returns systemVolume
        every { storageManager.getStorageVolume(otherCandidate.dir) } returns otherSystemVolume
        every { otherSystemVolume.uuid } returns otherCandidate.uuid
        every { otherSystemVolume.getDescription(context) } returns "Valid Card"
        every { context.getString(R.string.storage_volume_external) } returns "Fallback"
        every { registry.enumerateExternalCandidates() } returns listOf(candidate, otherCandidate)

        every { systemVolume.uuid } returnsMany listOf(
            candidate.uuid,
            candidate.uuid,
            candidate.uuid,
            candidate.uuid,
            candidate.uuid,
            otherCandidate.uuid, // mismatched uuid
        )
        every { systemVolume.getDescription(context) } returnsMany listOf(
            "bad\\path",
            "   ",
            "card-${otherCandidate.uuid.uppercase()}",
            "mounted-u3",
            "bad\u0007name",
            "Looks Fine",
        )

        repeat(6) {
            val cards = sut.listExternalCandidates()
            assertEquals(2, cards.size)
            assertFalse(cards.first().label.contains("\\"))
        }
        verify(exactly = 6) { context.getString(R.string.storage_volume_external) }

        every { storageManager.getStorageVolume(candidate.dir) } throws CancellationException("cancelled")
        val thrown = runCatching { sut.listExternalCandidates() }.exceptionOrNull()
        assertTrue(thrown is CancellationException)
    }

    @Test
    fun `duplicate label numbering avoids collision with native numbered label`() = runTest(dispatcher) {
        val thirdCandidate = ExternalCandidate(uuid = "u3", dir = File("/tmp/ext3"))
        val storageManager = mockk<StorageManager>()
        val v1 = mockk<StorageVolume>()
        val v2 = mockk<StorageVolume>()
        val v3 = mockk<StorageVolume>()
        every { context.getSystemService(StorageManager::class.java) } returns storageManager
        every { storageManager.getStorageVolume(candidate.dir) } returns v1
        every { storageManager.getStorageVolume(otherCandidate.dir) } returns v2
        every { storageManager.getStorageVolume(thirdCandidate.dir) } returns v3
        every { v1.uuid } returns candidate.uuid
        every { v2.uuid } returns otherCandidate.uuid
        every { v3.uuid } returns thirdCandidate.uuid
        every { v1.getDescription(context) } returns "SD card 1"
        every { v2.getDescription(context) } returns "SD card"
        every { v3.getDescription(context) } returns "SD card"
        every { context.getString(R.string.storage_volume_numbered, any<String>(), any<Int>()) } answers {
            secondArg<Array<*>>().joinToString(" ")
        }
        every { registry.enumerateExternalCandidates() } returns listOf(candidate, otherCandidate, thirdCandidate)

        val cards = sut.listExternalCandidates()

        assertEquals(3, cards.map { it.label }.distinct().size)
        verify(exactly = 1) { context.getString(R.string.storage_volume_numbered, "SD card", 1) }
        verify(exactly = 1) { context.getString(R.string.storage_volume_numbered, "SD card", 2) }
        verify(exactly = 1) { context.getString(R.string.storage_volume_numbered, "SD card", 3) }
    }
}
