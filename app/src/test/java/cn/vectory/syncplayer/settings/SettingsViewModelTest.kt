package cn.vectory.syncplayer.settings

import android.util.Log
import cn.vectory.syncplayer.data.repository.SyncLogRepository
import cn.vectory.syncplayer.data.repository.UserPreferencesRepository
import cn.vectory.syncplayer.security.AuthCapabilityInfo
import cn.vectory.syncplayer.security.BiometricAuthManager
import cn.vectory.syncplayer.sync.SyncStoragePort
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * CE guard regression lock for the settings init collection: a CancellationException
 * raised while collecting the preferences flows MUST be rethrown, not swallowed by
 * the generic catch (which logs "Failed to load settings" and treats cancellation
 * as a failure).
 *
 * Asserts on call counts and state shape only — never on user-facing string text.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {

    private val syncLogRepository = mockk<SyncLogRepository>(relaxed = true)
    private val userPrefs = mockk<UserPreferencesRepository>(relaxed = true)
    private val biometricAuthManager = mockk<BiometricAuthManager>(relaxed = true)

    private val storagePort = mockk<SyncStoragePort>(relaxed = true)

    private fun TestScope.createVm() = SettingsViewModel(
        context = mockk(relaxed = true),
        syncLogRepository = syncLogRepository,
        userPrefs = userPrefs,
        biometricAuthManager = biometricAuthManager,
        storagePort = storagePort,
        ioDispatcher = StandardTestDispatcher(testScheduler),
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        mockkStatic(Log::class)
        every { Log.e(any(), any(), any()) } returns 0
        // combine() in init now includes the orientation preference flow (AND-089);
        // it must emit for the first snapshot to be delivered.
        every { userPrefs.orientation } returns MutableStateFlow(null)
        every { userPrefs.volumeBalance } returns MutableStateFlow(false)
        every { userPrefs.quickRecycle } returns MutableStateFlow(true)
        every { userPrefs.secureLockEnabled } returns MutableStateFlow(false)
        coEvery { storagePort.defaultWriteVolumeId() } returns "internal"
        coEvery { storagePort.listVolumes() } returns emptyList()
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
        Dispatchers.resetMain()
    }

    @Test
    fun `init collect cancelled does not run failure log`() = runTest {
        // Arrange: three prefs emit normally; the fourth flow throws CancellationException
        // on collection, cancelling the combine/collect in init.
        every { userPrefs.volumeBalance } returns MutableStateFlow(false)
        every { userPrefs.quickRecycle } returns MutableStateFlow(true)
        every { userPrefs.secureLockEnabled } returns flow {
            throw CancellationException("collect cancelled")
        }

        // Act: construct the VM — init runs eagerly on UnconfinedTestDispatcher.
        createVm()

        // Assert: cancellation must NOT fall into the generic catch — no failure log,
        // and no state was published from the cancelled collection.
        verify(exactly = 0) { Log.e(any(), any(), any<Throwable>()) }
    }

    @Test
    fun `init collect survives transient datastore IOException and reflects later change`() = runTest {
        // T1 (BUG-003): a single transient DataStore read IOException must not
        // permanently freeze the settings state — the collector must resubscribe
        // (with backoff) and eventually reflect later preference changes.
        // Arrange: volumeBalance is a flaky flow — first collection emits false
        // then throws IOException; second collection emits true. The other three
        // flows are plain state flows with default values.
        var collections = 0
        val flakyVolumeBalance = flow {
            collections++
            if (collections == 1) {
                emit(false)
                throw IOException("transient")
            } else {
                emit(true)
            }
        }
        every { userPrefs.volumeBalance } returns flakyVolumeBalance
        every { userPrefs.quickRecycle } returns MutableStateFlow(true)
        every { userPrefs.secureLockEnabled } returns MutableStateFlow(false)

        // Act: construct the VM (init starts eagerly on Unconfined Main) and let
        // the virtual clock digest the backoff delay before resubscription.
        val vm = createVm()
        advanceUntilIdle()

        // Assert: after retry the state reflects the recovered value, and the
        // collector never fell into the generic failure branch.
        assertTrue(
            "state should reflect the recovered volumeBalance=true after transient IOException",
            vm.settingsState.value?.volumeBalance == true,
        )
        verify(exactly = 0) { Log.e(any(), any(), any<Throwable>()) }
    }

    @Test
    fun `init collect non-IOException keeps current fail-fast semantics`() = runTest {
        // T2 (behavior lock): non-IOException failures must keep the existing
        // fail-fast semantics — generic catch logs once, coroutine ends normally,
        // last snapshot is retained. The gate guarantees the combine's first full
        // snapshot (all four flows emitting) is delivered before the exception.
        val gate = CompletableDeferred<Unit>()
        every { userPrefs.volumeBalance } returns MutableStateFlow(false)
        every { userPrefs.quickRecycle } returns MutableStateFlow(true)
        every { userPrefs.secureLockEnabled } returns flow {
            emit(false)
            gate.await()
            throw IllegalStateException("bug")
        }

        // Act₁: construct VM and wait for the first full snapshot (synchronization
        // point — the barrier guarantees combine delivered before the exception).
        val vm = createVm()
        advanceUntilIdle()
        assertNotNull("first snapshot must be delivered before the failure", vm.settingsState.value)

        // Act₂: release the failure.
        gate.complete(Unit)
        advanceUntilIdle()

        // Assert: last snapshot retained, generic failure branch ran exactly once.
        assertNotNull("last snapshot must be retained after non-IO failure", vm.settingsState.value)
        verify(exactly = 1) { Log.e(any(), any(), any<Throwable>()) }
    }

    @Test
    fun `refreshAuthCapability updates authCapabilityInfo state`() = runTest {
        val initialInfo = AuthCapabilityInfo(canAuthenticate = false, description = "none")
        val updatedInfo = AuthCapabilityInfo(canAuthenticate = true, description = "biometric")
        every { biometricAuthManager.getAuthCapabilityInfo() } returns initialInfo

        val vm = createVm()
        assertEquals(initialInfo, vm.authCapabilityInfo.value)

        every { biometricAuthManager.getAuthCapabilityInfo() } returns updatedInfo
        vm.refreshAuthCapability()

        assertEquals(updatedInfo, vm.authCapabilityInfo.value)
    }

    @Test
    fun `default volume is read on explicit refresh after restoring storage`() = runTest {
        val vm = createVm()
        advanceUntilIdle()
        // No probe from init: the screen triggers it on resume, once per entry.
        assertEquals(DefaultWriteVolumeState.LOADING, vm.defaultWriteVolume.value)
        coVerify(exactly = 0) { storagePort.restoreVolumesAtStartup() }

        vm.refreshDefaultWriteVolume()
        assertEquals(DefaultWriteVolumeState.LOADING, vm.defaultWriteVolume.value)
        advanceUntilIdle()

        assertEquals(DefaultWriteVolumeState.INTERNAL, vm.defaultWriteVolume.value)
        coVerifyOrder {
            storagePort.restoreVolumesAtStartup()
            storagePort.defaultWriteVolumeId()
            storagePort.isExternalVolume("internal")
        }
        coVerify(exactly = 1) { storagePort.restoreVolumesAtStartup() }
        coVerify(exactly = 0) { storagePort.listVolumes(); storagePort.isVolumeAvailable(any()) }
    }

    @Test
    fun `a refresh during a slow probe replaces it instead of being dropped`() = runTest {
        val externalId = "external:test"
        coEvery { storagePort.defaultWriteVolumeId() } returns externalId
        every { storagePort.isExternalVolume(externalId) } returns true
        var probes = 0
        every { storagePort.isVolumeAvailable(externalId) } answers { probes == 1 }
        val firstProbeStarted = CompletableDeferred<Unit>()
        val firstProbeGate = CompletableDeferred<Unit>()
        coEvery { storagePort.restoreVolumesAtStartup() } coAnswers {
            probes++
            if (probes == 1) {
                firstProbeStarted.complete(Unit)
                firstProbeGate.await()
            }
        }
        val vm = createVm()
        advanceUntilIdle()

        vm.refreshDefaultWriteVolume()
        runCurrent()
        assertTrue(firstProbeStarted.isCompleted)
        assertEquals(DefaultWriteVolumeState.LOADING, vm.defaultWriteVolume.value)

        vm.refreshDefaultWriteVolume() // second trigger arrives while the first is blocked
        advanceUntilIdle()

        assertEquals(DefaultWriteVolumeState.EXTERNAL_UNAVAILABLE, vm.defaultWriteVolume.value)
        coVerify(exactly = 2) { storagePort.restoreVolumesAtStartup() }
    }

    @Test
    fun `default external volume remains selected after the card becomes unavailable`() = runTest {
        val externalId = "external:test"
        coEvery { storagePort.defaultWriteVolumeId() } returns externalId
        every { storagePort.isExternalVolume(externalId) } returns true
        every { storagePort.isVolumeAvailable(externalId) } returns true
        val vm = createVm()
        vm.refreshDefaultWriteVolume()
        advanceUntilIdle()
        assertEquals(DefaultWriteVolumeState.EXTERNAL_READY, vm.defaultWriteVolume.value)

        every { storagePort.isVolumeAvailable(externalId) } returns false
        vm.refreshDefaultWriteVolume()
        advanceUntilIdle()

        assertEquals(DefaultWriteVolumeState.EXTERNAL_UNAVAILABLE, vm.defaultWriteVolume.value)
    }

    @Test
    fun `ioRetryBackoffMs returns capped exponential sequence`() {
        // T2a (BUG-003): direct unit test of the backoff helper — exponential
        // 1s→30s capped, and large attempts are clamped without overflow/throw.
        assertEquals(1_000L, SettingsViewModel.ioRetryBackoffMs(0L))
        assertEquals(2_000L, SettingsViewModel.ioRetryBackoffMs(1L))
        assertEquals(4_000L, SettingsViewModel.ioRetryBackoffMs(2L))
        assertEquals(8_000L, SettingsViewModel.ioRetryBackoffMs(3L))
        assertEquals(16_000L, SettingsViewModel.ioRetryBackoffMs(4L))
        assertEquals(30_000L, SettingsViewModel.ioRetryBackoffMs(5L))  // 1_000 shl 5 = 32_000 → capped
        assertEquals(30_000L, SettingsViewModel.ioRetryBackoffMs(6L))
        assertEquals(30_000L, SettingsViewModel.ioRetryBackoffMs(100L))
        assertEquals(30_000L, SettingsViewModel.ioRetryBackoffMs(Long.MAX_VALUE))
    }
}
