package cn.vectory.syncplayer.settings

import android.content.Context
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.local.AppDatabase
import cn.vectory.syncplayer.data.local.clearMediaForStorageReset
import cn.vectory.syncplayer.data.local.dao.VideoItemDao
import cn.vectory.syncplayer.data.model.SyncProgress
import cn.vectory.syncplayer.storage.MediaFileStore
import cn.vectory.syncplayer.storage.StorageAccessFailure
import cn.vectory.syncplayer.sync.LegacySyncStoragePort
import cn.vectory.syncplayer.sync.OwnedRemovalResult
import cn.vectory.syncplayer.sync.SyncEngine
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.sync.SyncExternalCandidate
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.sync.SyncStoragePort
import cn.vectory.syncplayer.sync.SyncVolumeInfo
import cn.vectory.syncplayer.sync.VOLUME_ID_INTERNAL
import cn.vectory.syncplayer.sync.syncErrorResources
import dagger.Lazy
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * Verifies StorageManagementViewModel behavior, focusing on the non-leak contract:
 * the user-visible resetWarning MUST NOT carry e.message (no path / internal detail
 * leakage), and the refresh epoch ordering (stale refresh never overwrites newer).
 *
 * Asserts on state shape and the absence of leaked substrings — never on the exact
 * Chinese warning text (that lives in strings.xml).
 *
 * 使用 StandardTestDispatcher 通过 IoDispatcher 注入，使所有 IO 工作都在测试调度器上
 * 确定性执行，无需 Thread.sleep。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StorageManagementViewModelTest {

    private val context = mockk<Context>(relaxed = true)
    private val mediaFileStore = mockk<MediaFileStore>()
    private val videoItemDao = mockk<VideoItemDao>()
    private val database = mockk<AppDatabase>()
    private val syncEngine = mockk<SyncEngine>()

    // The secret internal message that MUST NOT leak into the UI.
    private val secretInternalMessage = "path=/data/data/secret/0/42.tmp errno=EACCES"

    private val testDispatcher = StandardTestDispatcher()
    private val storagePort = mockk<SyncStoragePort>(relaxed = true)
    private val firstCard = SyncExternalCandidate("external:ABCD-1234", "SD 1", isRegistered = true)
    private val secondCard = SyncExternalCandidate("external:EFAB-9876", "SD 2", isRegistered = false)
    private val internalVolume = SyncVolumeInfo(VOLUME_ID_INTERNAL, isExternal = false, isAvailable = true, isDefault = true)
    private val firstVolume = SyncVolumeInfo(firstCard.volumeId, isExternal = true, isAvailable = true, isDefault = false)
    private val secondVolume = SyncVolumeInfo(secondCard.volumeId, isExternal = true, isAvailable = true, isDefault = false)

    @Before
    fun setUp() {
        // 设置 Main dispatcher 使 viewModelScope.launch 在 testDispatcher 上运行
        Dispatchers.setMain(testDispatcher)
        mockkStatic(AppDatabase::clearMediaForStorageReset)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkStatic(AppDatabase::clearMediaForStorageReset)
    }

    private fun setUpMocks() {
        every { syncEngine.progress } returns MutableStateFlow(SyncProgress(isRunning = false))
        coEvery { videoItemDao.getTotalItemCount() } returns 1
        coEvery { videoItemDao.getVolumeUsage() } returns emptyList()
        coEvery { database.clearMediaForStorageReset() } returns Unit
        every { mediaFileStore.usableSpace() } returns 1_000_000L
        coEvery { mediaFileStore.deleteAllMedia() } returns (0 to 0)
        // Mutex: real Mutex so withLock runs the block synchronously
        every { syncEngine.storageOperationMutex } returns kotlinx.coroutines.sync.Mutex()

        // Stub getString to return a non-empty placeholder (resource resolution is
        // not under test here; we only verify the non-leak contract).
        every { context.getString(any<Int>()) } answers { "error-${firstArg<Int>()}" }
    }

    /**
     * Creates a VM with the StandardTestDispatcher.
     * 直接构造 VM（绕过 Hilt），注入 testDispatcher 作为 ioDispatcher。
     */
    private fun createVm(
        port: SyncStoragePort = LegacySyncStoragePort(Lazy { mediaFileStore }, ioDispatcher = testDispatcher),
    ): StorageManagementViewModel {
        return StorageManagementViewModel(
            context = context,
            videoItemDao = videoItemDao,
            database = database,
            syncEngine = syncEngine,
            ioDispatcher = testDispatcher,
            storagePort = port,
        )
    }

    @Test
    fun `reset failure warning does not leak e message`() = runTest(testDispatcher) {
        setUpMocks()

        // Arrange: deleteAllMedia throws an exception carrying a secret internal message
        coEvery { mediaFileStore.deleteAllMedia() } throws IOException(secretInternalMessage)

        val testVm = createVm()
        advanceUntilIdle()

        // Act
        testVm.resetStorage()
        advanceUntilIdle()

        // Assert: warning is non-null (failure reported) but does NOT contain the
        // secret internal message — no path/internal detail leakage.
        val state = testVm.state.value
        assertFalse("isResetting should be false after completion", state.isResetting)
        assertNotNull("resetWarning should be set on failure", state.resetWarning)
        val warning = state.resetWarning!!
        assertFalse(
            "resetWarning must not leak internal e.message",
            warning.contains(secretInternalMessage)
        )
        assertFalse(
            "resetWarning must not contain raw path segments",
            warning.contains("/data/")
        )
    }

    @Test
    fun `reset partial failure warning is set without leaking internals`() = runTest(testDispatcher) {
        setUpMocks()

        // Arrange: some files fail to delete
        coEvery { mediaFileStore.deleteAllMedia() } returns (7 to 3)

        val testVm = createVm()
        advanceUntilIdle()

        // Act
        testVm.resetStorage()
        advanceUntilIdle()

        // Assert: warning is set (partial failure) — warning is non-null only
        // when failed > 0, so non-null proves the partial-failure path ran.
        val state = testVm.state.value
        assertFalse("isResetting should be false after completion", state.isResetting)
        assertNotNull("resetWarning should be set on partial failure", state.resetWarning)
        val warning = state.resetWarning!!
        assertFalse(
            "resetWarning must not contain raw path segments",
            warning.contains("/data/")
        )
    }

    @Test
    fun `reset success clears warning`() = runTest(testDispatcher) {
        setUpMocks()

        // Arrange: clean delete
        coEvery { mediaFileStore.deleteAllMedia() } returns (5 to 0)

        val testVm = createVm()
        advanceUntilIdle()

        // Act
        testVm.resetStorage()
        advanceUntilIdle()

        // Assert: no warning on clean success
        val state = testVm.state.value
        assertFalse("isResetting should be false after completion", state.isResetting)
        assertNull("resetWarning should be null on clean success", state.resetWarning)
    }

    @Test
    fun `refresh db count failure degrades to fail-closed has-files semantics without crashing`() = runTest(testDispatcher) {
        // DAO count failure must degrade to "unknown → treat as has files" (fail-closed,
        // matching the historical contract) without crashing the process.
        setUpMocks()
        coEvery { videoItemDao.getTotalItemCount() } throws IOException("disk")

        val testVm = createVm()
        advanceUntilIdle()

        val state = testVm.state.value
        assertTrue("unknown count must degrade to has-files (canReset stays available)", state.canReset)
        assertTrue("unknown count must degrade to MAX (has-files)", state.mediaFileCount > 0)
        assertFalse("reset must not be left in-progress", state.isResetting)
    }

    @Test
    fun `failed volume listing disables reset even when ownership subsequently succeeds`() = runTest(testDispatcher) {
        setUpMocks()
        coEvery { storagePort.listVolumes() } throws IOException()
        coEvery { storagePort.ownedVolumeIds() } returns setOf(VOLUME_ID_INTERNAL)
        every { storagePort.isVolumeAvailable(VOLUME_ID_INTERNAL) } returns true
        val vm = createVm(storagePort)
        advanceUntilIdle()

        assertFalse(vm.state.value.canReset)
        assertTrue(vm.state.value.volumeListUnavailable)
        assertTrue(vm.state.value.volumes.isEmpty())
    }

    @Test
    fun `volume cards receive per volume capacity and usage without a second space query`() = runTest(testDispatcher) {
        setUpMocks()
        val internal = internalVolume.copy(usableBytes = 200L, totalBytes = 1000L, isDefault = false)
        val external = firstVolume.copy(usableBytes = 50L, totalBytes = 500L, isDefault = true)
        val usage = VideoItemDao.VolumeUsage(external.volumeId, 3, 120L)
        coEvery { storagePort.listVolumes() } returns listOf(internal, external)
        coEvery { videoItemDao.getVolumeUsage() } returns listOf(usage)
        val vm = createVm(storagePort)
        advanceUntilIdle()

        assertFalse(vm.state.value.volumeListUnavailable)
        assertEquals(listOf(internal, external), vm.state.value.volumes)
        assertEquals(usage, vm.state.value.volumeUsage?.get(external.volumeId))
        coVerify(exactly = 0) { storagePort.usableSpace(any()) }
    }

    @Test
    fun `failed refresh clears previous cards and unregister confirmation`() = runTest(testDispatcher) {
        setUpMocks()
        coEvery { storagePort.listVolumes() } returns listOf(internalVolume, firstVolume)
        val vm = createVm(storagePort)
        advanceUntilIdle()
        vm.requestUnregister(firstVolume.volumeId)
        coEvery { storagePort.listVolumes() } throws IOException()

        vm.refresh()
        advanceUntilIdle()
        vm.confirmUnregister(firstVolume.volumeId)
        advanceUntilIdle()

        assertTrue(vm.state.value.volumeListUnavailable)
        assertTrue(vm.state.value.volumes.isEmpty())
        assertNull(vm.state.value.pendingUnregisterVolumeId)
        assertFalse(vm.state.value.canReset)
        coVerify(exactly = 0) { storagePort.unregisterExternalVolume(any()) }
    }

    @Test
    fun `usage query failure remains unknown`() = runTest(testDispatcher) {
        setUpMocks()
        coEvery { videoItemDao.getVolumeUsage() } throws IOException()
        val testVm = createVm()
        advanceUntilIdle()
        assertNull(testVm.state.value.volumeUsage)
    }

    @Test
    fun `stale successful refresh cannot overwrite newer refresh result`() = runTest(testDispatcher) {
        // Epoch ordering: an older in-flight refresh (parked at the DAO call) must
        // not publish its result after a newer refresh already published state.
        setUpMocks()
        val gateA = CompletableDeferred<Unit>()
        var daoCalls = 0
        coEvery { videoItemDao.getTotalItemCount() } coAnswers {
            daoCalls++
            if (daoCalls == 1) gateA.await()  // A parks at the count read
            3
        }

        val testVm = createVm()
        // A parks; drive a newer refresh B that publishes the current state.
        advanceUntilIdle()
        testVm.refresh()
        advanceUntilIdle()

        assertTrue("B must have published canReset=true", testVm.state.value.canReset)

        // Release A — it now wants to publish its stale result.
        gateA.complete(Unit)
        advanceUntilIdle()

        // The stale result must not overwrite the newer one.
        assertTrue("stale refresh must not overwrite newer state", testVm.state.value.canReset)
    }

    @Test
    fun `refresh publishes candidates with safe labels and registration status`() = runTest(testDispatcher) {
        setUpMocks()
        coEvery { storagePort.listExternalCandidates() } returns listOf(firstCard, secondCard)
        val vm = createVm(storagePort)
        advanceUntilIdle()

        val candidates = vm.state.value.externalCandidates
        assertEquals(listOf(firstCard.volumeId, secondCard.volumeId), candidates.map { it.volumeId })
        assertEquals(listOf(true, false), candidates.map { it.isRegistered })
        assertTrue(candidates.none { it.label.contains(it.volumeId.substringAfter(':')) })
        coEvery { storagePort.listExternalCandidates() } returns listOf(secondCard)
        vm.refresh()
        advanceUntilIdle()
        assertEquals(listOf(secondCard.volumeId), vm.state.value.externalCandidates.map { it.volumeId })
    }

    @Test
    fun `registration delegates selected id and refreshes after success`() = runTest(testDispatcher) {
        setUpMocks()
        var registered = false
        coEvery { storagePort.listExternalCandidates() } coAnswers {
            listOf(firstCard, secondCard.copy(isRegistered = registered))
        }
        coEvery { storagePort.registerExternalVolume(secondCard.volumeId) } coAnswers {
            registered = true
            true
        }
        val vm = createVm(storagePort)
        advanceUntilIdle()

        vm.registerVolume(secondCard.volumeId)
        advanceUntilIdle()

        coVerify(exactly = 1) { storagePort.registerExternalVolume(secondCard.volumeId) }
        coVerify(exactly = 0) { storagePort.registerExternalVolume(firstCard.volumeId) }
        coVerify(exactly = 0) { storagePort.registerExternalVolume() }
        assertTrue(vm.state.value.externalCandidates.all { it.isRegistered })
        assertNull(vm.state.value.volumeOperationError)
    }

    @Test
    fun `failed registration retains error across refresh and a new operation clears it`() = runTest(testDispatcher) {
        setUpMocks()
        coEvery { storagePort.registerExternalVolume(secondCard.volumeId) } returns false
        coEvery { storagePort.setDefaultWriteVolume(firstCard.volumeId) } throws
            SyncException(SyncErrorCode.STORAGE_UNAVAILABLE, SyncOperation.DOWNLOAD, path = secretInternalMessage)
        val vm = createVm(storagePort)
        advanceUntilIdle()

        vm.registerVolume(secondCard.volumeId)
        advanceUntilIdle()
        val error = checkNotNull(vm.state.value.volumeOperationError)
        assertEquals(VolumeOperation.REGISTER, error.operation)
        assertNull(error.code)

        vm.refresh()
        advanceUntilIdle()
        assertEquals(error, vm.state.value.volumeOperationError)

        vm.setDefaultVolume(firstCard.volumeId)
        assertNull(vm.state.value.volumeOperationError)
        advanceUntilIdle()
        val nextError = checkNotNull(vm.state.value.volumeOperationError)
        assertEquals(
            VolumeOperationError(error.seq + 1, VolumeOperation.SET_DEFAULT, SyncErrorCode.STORAGE_UNAVAILABLE),
            nextError,
        )
    }

    @Test
    fun `unregister requires confirmation and stays bound to the requested id`() = runTest(testDispatcher) {
        setUpMocks()
        val other = secondCard.copy(isRegistered = true)
        coEvery { storagePort.listVolumes() } returns listOf(internalVolume, firstVolume, secondVolume)
        coEvery { storagePort.listExternalCandidates() } returns listOf(firstCard, other)
        coEvery { storagePort.unregisterExternalVolume(firstCard.volumeId) } returns true
        val vm = createVm(storagePort)
        advanceUntilIdle()

        vm.requestUnregister(firstCard.volumeId)
        vm.requestUnregister(other.volumeId)
        vm.confirmUnregister(other.volumeId)
        advanceUntilIdle()

        assertEquals(firstCard.volumeId, vm.state.value.pendingUnregisterVolumeId)
        coVerify(exactly = 0) { storagePort.unregisterExternalVolume(any()) }
        vm.confirmUnregister()
        vm.confirmUnregister()
        advanceUntilIdle()
        coVerify(exactly = 1) { storagePort.unregisterExternalVolume(firstCard.volumeId) }
        coVerify(exactly = 0) { storagePort.unregisterExternalVolume(other.volumeId) }
        assertNull(vm.state.value.pendingUnregisterVolumeId)
    }

    @Test
    fun `refresh invalidates unregister confirmation when its candidate disappears`() = runTest(testDispatcher) {
        setUpMocks()
        coEvery { storagePort.listVolumes() } returns listOf(internalVolume, firstVolume, secondVolume)
        coEvery { storagePort.listExternalCandidates() } returns listOf(firstCard, secondCard)
        val vm = createVm(storagePort)
        advanceUntilIdle()
        vm.requestUnregister(firstCard.volumeId)

        coEvery { storagePort.listVolumes() } returns listOf(internalVolume, secondVolume)
        coEvery { storagePort.listExternalCandidates() } returns listOf(secondCard)
        vm.refresh()
        advanceUntilIdle()
        assertNull(vm.state.value.pendingUnregisterVolumeId)

        vm.confirmUnregister(firstCard.volumeId)
        advanceUntilIdle()
        coVerify(exactly = 0) { storagePort.unregisterExternalVolume(any()) }
        assertNull(vm.state.value.volumeOperationError)
    }

    @Test
    fun `unregister rechecks its candidate at confirmation before changing registration`() = runTest(testDispatcher) {
        setUpMocks()
        coEvery { storagePort.listVolumes() } returns listOf(internalVolume, firstVolume, secondVolume)
        coEvery { storagePort.listExternalCandidates() } returns listOf(firstCard, secondCard)
        val vm = createVm(storagePort)
        advanceUntilIdle()
        vm.requestUnregister(firstCard.volumeId)

        coEvery { storagePort.listVolumes() } returns listOf(internalVolume, secondVolume)
        coEvery { storagePort.listExternalCandidates() } returns listOf(secondCard)
        vm.confirmUnregister()
        advanceUntilIdle()

        coVerify(exactly = 0) { storagePort.unregisterExternalVolume(any()) }
        assertNull(vm.state.value.volumeOperationError)
    }

    @Test
    fun `in flight operation disables actions and ignores reentry until completion`() = runTest(testDispatcher) {
        setUpMocks()
        val registered = CompletableDeferred<Boolean>()
        coEvery { storagePort.listVolumes() } returns listOf(internalVolume, firstVolume)
        coEvery { storagePort.listExternalCandidates() } returns listOf(firstCard, secondCard)
        coEvery { storagePort.registerExternalVolume(secondCard.volumeId) } coAnswers { registered.await() }
        val vm = createVm(storagePort)
        advanceUntilIdle()

        vm.registerVolume(secondCard.volumeId)
        vm.registerVolume(secondCard.volumeId)
        vm.setDefaultVolume(firstCard.volumeId)
        vm.requestUnregister(firstCard.volumeId)
        vm.confirmUnregister()
        vm.resetStorage()
        vm.refresh()
        runCurrent()

        assertEquals(VolumeOperation.REGISTER, vm.state.value.inFlightOperation)
        assertFalse(vm.state.value.volumeOperationsEnabled)
        assertNull(vm.state.value.pendingUnregisterVolumeId)
        assertFalse(vm.state.value.isResetting)
        coVerify(exactly = 1) { storagePort.registerExternalVolume(secondCard.volumeId) }
        coVerify(exactly = 0) { storagePort.setDefaultWriteVolume(any()) }
        coVerify(exactly = 0) { storagePort.unregisterExternalVolume(any()) }

        registered.complete(true)
        advanceUntilIdle()
        assertNull(vm.state.value.inFlightOperation)
        assertTrue(vm.state.value.volumeOperationsEnabled)
    }

    @Test
    fun `cancelled volume operation releases guard without publishing failure`() = runTest(testDispatcher) {
        setUpMocks()
        coEvery { storagePort.registerExternalVolume(secondCard.volumeId) } throws CancellationException()
        val vm = createVm(storagePort)
        advanceUntilIdle()

        vm.registerVolume(secondCard.volumeId)
        advanceUntilIdle()

        assertNull(vm.state.value.volumeOperationError)
        assertTrue(vm.state.value.volumeOperationsEnabled)
    }

    @Test
    fun `offline external volume can be unregistered after confirmation`() = runTest(testDispatcher) {
        setUpMocks()
        val offlineFirst = firstVolume.copy(isAvailable = false)
        var volumes = listOf(internalVolume, offlineFirst)
        coEvery { storagePort.listVolumes() } coAnswers { volumes }
        coEvery { storagePort.listExternalCandidates() } returns emptyList()
        coEvery { storagePort.unregisterExternalVolume(firstCard.volumeId) } coAnswers {
            volumes = listOf(internalVolume)
            true
        }
        val vm = createVm(storagePort)
        advanceUntilIdle()

        vm.requestUnregister(firstCard.volumeId)
        assertEquals(firstCard.volumeId, vm.state.value.pendingUnregisterVolumeId)

        vm.confirmUnregister()
        advanceUntilIdle()

        coVerify(exactly = 1) { storagePort.unregisterExternalVolume(firstCard.volumeId) }
        assertEquals(listOf(internalVolume), vm.state.value.volumes)
        assertNull(vm.state.value.volumeOperationError)
    }

    @Test
    fun `volume operation maps StorageAccessFailure and generic exception`() = runTest(testDispatcher) {
        setUpMocks()
        coEvery { storagePort.registerExternalVolume(secondCard.volumeId) } throws
            StorageAccessFailure(StorageAccessFailure.Reason.KEY_UNAVAILABLE)
        coEvery { storagePort.setDefaultWriteVolume(firstCard.volumeId) } throws IOException(secretInternalMessage)
        val vm = createVm(storagePort)
        advanceUntilIdle()

        vm.registerVolume(secondCard.volumeId)
        advanceUntilIdle()
        val firstError = checkNotNull(vm.state.value.volumeOperationError)
        assertEquals(VolumeOperation.REGISTER, firstError.operation)
        assertEquals(SyncErrorCode.KEY_UNAVAILABLE, firstError.code)

        vm.setDefaultVolume(firstCard.volumeId)
        advanceUntilIdle()
        val secondError = checkNotNull(vm.state.value.volumeOperationError)
        assertEquals(VolumeOperation.SET_DEFAULT, secondError.operation)
        assertNull(secondError.code)
        assertTrue(secondError.seq > firstError.seq)
    }

    @Test
    fun `reset in progress blocks volume operations and clears pending unregister`() = runTest(testDispatcher) {
        setUpMocks()
        var holdReset = false
        val resetGate = CompletableDeferred<Unit>()
        coEvery { storagePort.ownedVolumeIds() } coAnswers {
            if (holdReset) resetGate.await()
            setOf(VOLUME_ID_INTERNAL)
        }
        coEvery { storagePort.isVolumeAvailable(VOLUME_ID_INTERNAL) } returns true
        coEvery { storagePort.removeOwned(VOLUME_ID_INTERNAL, null) } returns OwnedRemovalResult.Complete(1)
        coEvery { storagePort.listVolumes() } returns listOf(internalVolume, firstVolume)
        coEvery { storagePort.listExternalCandidates() } returns listOf(firstCard, secondCard)
        val vm = createVm(storagePort)
        advanceUntilIdle()

        vm.requestUnregister(firstCard.volumeId)
        assertEquals(firstCard.volumeId, vm.state.value.pendingUnregisterVolumeId)

        holdReset = true
        vm.resetStorage()
        runCurrent()
        assertTrue(vm.state.value.isResetting)
        assertFalse(vm.state.value.volumeOperationsEnabled)
        assertNull(vm.state.value.pendingUnregisterVolumeId)

        vm.registerVolume(secondCard.volumeId)
        vm.setDefaultVolume(firstCard.volumeId)
        vm.requestUnregister(firstCard.volumeId)
        vm.confirmUnregister(firstCard.volumeId)
        runCurrent()

        coVerify(exactly = 0) { storagePort.registerExternalVolume(any<String>()) }
        coVerify(exactly = 0) { storagePort.setDefaultWriteVolume(any()) }
        coVerify(exactly = 0) { storagePort.unregisterExternalVolume(any()) }

        holdReset = false
        resetGate.complete(Unit)
        advanceUntilIdle()
        assertFalse(vm.state.value.isResetting)
        assertTrue(vm.state.value.volumeOperationsEnabled)
    }

    @Test
    fun `in flight operation stays active until post action refresh completes`() = runTest(testDispatcher) {
        setUpMocks()
        var holdRefresh = false
        val refreshGate = CompletableDeferred<Unit>()
        coEvery { storagePort.listVolumes() } coAnswers {
            if (holdRefresh) refreshGate.await()
            listOf(internalVolume, firstVolume)
        }
        coEvery { storagePort.listExternalCandidates() } returns listOf(firstCard, secondCard)
        coEvery { storagePort.registerExternalVolume(secondCard.volumeId) } returns true
        val vm = createVm(storagePort)
        advanceUntilIdle()

        holdRefresh = true
        vm.registerVolume(secondCard.volumeId)
        runCurrent()

        assertEquals(VolumeOperation.REGISTER, vm.state.value.inFlightOperation)
        assertFalse(vm.state.value.volumeOperationsEnabled)
        assertTrue(vm.state.value.isRefreshing)

        refreshGate.complete(Unit)
        advanceUntilIdle()
        assertNull(vm.state.value.inFlightOperation)
        assertTrue(vm.state.value.volumeOperationsEnabled)
        assertFalse(vm.state.value.isRefreshing)
    }

    @Test
    fun `volumeOperationErrorResource maps structured codes and fallbacks`() {
        assertEquals(
            R.string.storage_set_default_failed,
            volumeOperationErrorResource(VolumeOperationError(1L, VolumeOperation.SET_DEFAULT, null)),
        )
        assertEquals(
            R.string.storage_register_failed,
            volumeOperationErrorResource(VolumeOperationError(2L, VolumeOperation.REGISTER, SyncErrorCode.UNKNOWN)),
        )
        assertEquals(
            R.string.storage_unregister_failed,
            volumeOperationErrorResource(VolumeOperationError(3L, VolumeOperation.UNREGISTER, null)),
        )
        assertEquals(
            R.string.sync_error_database_error,
            volumeOperationErrorResource(VolumeOperationError(4L, VolumeOperation.REGISTER, SyncErrorCode.DATABASE_ERROR)),
        )
        for (code in listOf(
            SyncErrorCode.STORAGE_UNAVAILABLE,
            SyncErrorCode.INSUFFICIENT_SPACE,
            SyncErrorCode.KEY_UNAVAILABLE,
        )) {
            assertEquals(
                syncErrorResources(code).previewIssue,
                volumeOperationErrorResource(VolumeOperationError(5L, VolumeOperation.SET_DEFAULT, code)),
            )
        }
    }
}
