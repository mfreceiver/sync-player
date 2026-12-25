package cn.vectory.syncplayer.settings

import androidx.lifecycle.SavedStateHandle
import cn.vectory.syncplayer.sync.RemoteFileClient
import cn.vectory.syncplayer.sync.RemoteFileClientFactory
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.data.repository.SyncSourceRepository
import cn.vectory.syncplayer.data.repository.HostFingerprint
import cn.vectory.syncplayer.data.repository.HostFingerprintForgetResult
import cn.vectory.syncplayer.data.repository.SyncSourceCredentialUncertainException
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.data.model.SyncProtocol
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * F09 contract tests — typed [SourceTestResult]/[SourceSaveResult] emissions from
 * [SyncSourceEditViewModel].
 *
 * The ViewModel carries ONLY the type + structured [SyncErrorCode]; display copy is
 * mapped at the Screen via stringResource against existing entries. Code fallbacks
 * for non-SyncException throwables mirror syncErrorMessage's classification
 * (SocketTimeout → TIMEOUT, UnknownHost → UNKNOWN_HOST, else → UNKNOWN).
 *
 * Delete contract: a source still referenced by sync relations is NEVER deleted —
 * the result is BlockedByRelations and delete is not called (fail-closed against
 * orphan ciphertext). CancellationException propagates (red line 3): it must never
 * be converted into a typed failure result.
 *
 * Conventions: assert types/enums/call counts, never user-visible text.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncSourceEditViewModelResultTest {

    private val syncSourceRepository = mockk<SyncSourceRepository>(relaxed = true)
    private val remoteFileClientFactory = mockk<RemoteFileClientFactory>(relaxed = true)
    private val client = mockk<RemoteFileClient>(relaxed = true)

    private lateinit var vm: SyncSourceEditViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        every { remoteFileClientFactory.create(any()) } returns client
        // sourceId defaults to 0L with an empty SavedStateHandle (create mode).
        vm = SyncSourceEditViewModel(
            syncSourceRepository = syncSourceRepository,
            remoteFileClientFactory = remoteFileClientFactory,
            savedStateHandle = SavedStateHandle()
        )
    }

    @After
    fun tearDown() {
        unmockkAll()
        Dispatchers.resetMain()
    }

    @Test
    fun invalidPortsNeverReachConnectionOrSave() = runTest {
        for (port in listOf("", "0", "65536", "bad")) {
            vm.setPort(port)
            vm.testConnection()
            vm.save()
            advanceUntilIdle()
        }
        coVerify(exactly = 0) { client.testConnection(any(), any()) }
        coVerify(exactly = 0) { syncSourceRepository.save(any()) }
    }

    // --- testConnection typed emissions ---

    private fun editVm() = SyncSourceEditViewModel(
        syncSourceRepository, remoteFileClientFactory, SavedStateHandle(mapOf("sourceId" to 7L))
    )

    private val info = SyncSource(7L, "nas", SyncProtocol.SFTP, "host", 22, "user", "untrusted")

    // Intentionally non-cancellable: completion resumes even after the VM cancels its job.
    private suspend fun <T> CompletableDeferred<T>.lateResult(): T = suspendCoroutine { continuation ->
        invokeOnCompletion { failure ->
            if (failure == null) continuation.resume(getCompleted())
            else continuation.resumeWithException(failure)
        }
    }

    @Test
    fun `old load success or failure cannot replace newer load and edits`() = runTest {
        for (failOld in listOf(false, true)) {
            val old = CompletableDeferred<SyncSource?>()
            val fresh = CompletableDeferred<SyncSource?>()
            var calls = 0
            coEvery { syncSourceRepository.getById(7L) } coAnswers {
                if (calls++ == 0) old.lateResult() else fresh.await()
            }
            try {
                val edit = editVm()
                edit.retryLoad()
                fresh.complete(info.copy(name = "fresh", password = "fresh-password"))
                edit.setName("user edit")
                if (failOld) old.completeExceptionally(IllegalStateException()) else old.complete(info)
                advanceUntilIdle()
                assertEquals(SourceEditLoadState.READY, edit.loadState.value)
                assertEquals("user edit", edit.name.value)
                assertEquals("fresh-password", edit.password.value)
                edit.retryLoad().join()
                assertEquals("user edit", edit.name.value)
                assertEquals(2, calls)
            } finally {
                old.complete(null)
                fresh.complete(null)
                advanceUntilIdle()
            }
        }
    }

    @Test
    fun `saving synchronously freezes all source inputs and prevents double submit`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val save = CompletableDeferred<Long>()
        coEvery { syncSourceRepository.save(any()) } coAnswers { save.await() }
        vm.setName("name")
        vm.setHost("original")
        vm.setPassword("original-password")
        try {
        vm.save()
        vm.save()
        assertTrue(vm.isSaving.value)
        runCurrent()
        vm.setHost("changed")
        vm.setPassword("changed")
        vm.setName("changed")
        vm.setProtocol(SyncProtocol.SFTP)
        vm.setPort("99")
        vm.setUsername("changed")
        vm.confirmEmptyPassword(true)
        assertEquals("original", vm.host.value)
        assertEquals("original-password", vm.password.value)
        assertEquals("name", vm.name.value)
        assertEquals(SyncProtocol.SMB, vm.protocol.value)
        assertEquals("445", vm.port.value)
        assertEquals("", vm.username.value)
        assertFalse(vm.emptyPasswordConfirmed.value)
        save.complete(7L)
        advanceUntilIdle()
        assertEquals(SourceSaveResult.Saved, vm.saveResult.value)
        assertFalse(vm.isSaving.value)
        coVerify(exactly = 1) { syncSourceRepository.save(match { it.host == "original" && it.password == "original-password" }) }
        } finally {
            save.complete(7L)
            advanceUntilIdle()
        }
    }

    @Test
    fun `identity edits revoke empty confirmation but name edit does not`() = runTest {
        vm.confirmEmptyPassword(true)
        vm.setName("renamed")
        assertTrue(vm.emptyPasswordConfirmed.value)
        val changes = listOf<() -> Unit>(
            { vm.setHost("new") }, { vm.setPort("99") },
            { vm.setUsername("new") }, { vm.setProtocol(SyncProtocol.SFTP) }
        )
        changes.forEach { change ->
            vm.confirmEmptyPassword(true)
            change()
            assertFalse(vm.emptyPasswordConfirmed.value)
        }
    }

    @Test
    fun `late connection test cannot override changed identity and newer test`() = runTest {
        val old = CompletableDeferred<Boolean>()
        val fresh = CompletableDeferred<Boolean>()
        coEvery { client.testConnection(any(), any()) } coAnswers { old.lateResult() }
        try {
        vm.testConnection()
        vm.setHost("new")
        coEvery { client.testConnection(any(), any()) } coAnswers { fresh.await() }
        vm.testConnection()
        old.completeExceptionally(IllegalStateException())
        advanceUntilIdle()
        assertTrue(vm.isTesting.value)
        assertNull(vm.testResult.value)
        fresh.complete(true)
        advanceUntilIdle()
        assertEquals(SourceTestResult.Connected, vm.testResult.value)
        assertFalse(vm.isTesting.value)
        } finally {
            old.complete(false)
            fresh.complete(false)
            advanceUntilIdle()
        }
    }

    @Test
    fun `uncertain load uses metadata clears password and blocks implicit empty save`() = runTest {
        coEvery { syncSourceRepository.getById(7L) } throws SyncSourceCredentialUncertainException(7L)
        coEvery { syncSourceRepository.getAll() } returns listOf(info)
        val edit = editVm()
        assertEquals(SourceEditLoadState.CREDENTIAL_RECOVERY, edit.loadState.value)
        assertEquals(info.name, edit.name.value)
        assertEquals(info.host, edit.host.value)
        assertEquals(info.protocol, edit.protocol.value)
        assertEquals(info.username, edit.username.value)
        assertEquals("22", edit.port.value)
        assertEquals("", edit.password.value)
        edit.save()
        edit.testConnection()
        coVerify(exactly = 0) { syncSourceRepository.save(any()) }
        coVerify(exactly = 0) { client.testConnection(any(), any()) }
        edit.setPassword("replacement")
        coEvery { syncSourceRepository.save(any()) } throws IllegalStateException()
        edit.save()
        assertEquals(SourceEditLoadState.CREDENTIAL_RECOVERY, edit.loadState.value)
        assertTrue(edit.saveResult.value is SourceSaveResult.SaveFailed)
        coEvery { syncSourceRepository.save(any()) } returns 7L
        edit.save()
        assertEquals(SourceSaveResult.Saved, edit.saveResult.value)
        assertEquals(SourceEditLoadState.READY, edit.loadState.value)
        coVerify(exactly = 2) { syncSourceRepository.save(match { it.id == 7L && it.password == "replacement" }) }
    }

    @Test
    fun `recovery empty password requires explicit confirmation`() = runTest {
        coEvery { syncSourceRepository.getById(7L) } throws SyncSourceCredentialUncertainException(7L)
        coEvery { syncSourceRepository.getAll() } returns listOf(info)
        val edit = editVm()
        edit.confirmEmptyPassword(true)
        edit.save()
        coVerify(exactly = 1) { syncSourceRepository.save(match { it.password.isEmpty() }) }
        assertEquals(SourceEditLoadState.READY, edit.loadState.value)
    }

    @Test
    fun `metadata recovery failure blocks form and metadata cancellation propagates`() = runTest {
        coEvery { syncSourceRepository.getById(7L) } throws SyncSourceCredentialUncertainException(7L)
        coEvery { syncSourceRepository.getAll() } throws IllegalStateException()
        val edit = editVm()
        assertEquals(SourceEditLoadState.FAILED, edit.loadState.value)
        assertEquals("", edit.password.value)
        coEvery { syncSourceRepository.getAll() } throws CancellationException()
        val job = edit.retryLoad()
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(SourceEditLoadState.LOADING, edit.loadState.value)
        coVerify(exactly = 0) { syncSourceRepository.save(any()) }
    }

    @Test
    fun `ordinary initialization failure is retryable and cancellation is not failure`() = runTest {
        coEvery { syncSourceRepository.getById(7L) } throws IllegalStateException("private detail")
        val edit = editVm()
        assertEquals(SourceEditLoadState.FAILED, edit.loadState.value)
        edit.save()
        coVerify(exactly = 0) { syncSourceRepository.save(any()) }
        coEvery { syncSourceRepository.getById(7L) } throws CancellationException()
        val job = edit.retryLoad()
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(SourceEditLoadState.LOADING, edit.loadState.value)
        coEvery { syncSourceRepository.getById(7L) } returns info
        edit.retryLoad().join()
        assertEquals(SourceEditLoadState.READY, edit.loadState.value)
    }

    @Test
    fun `connection success emits Connected and clears testing flag`() = runTest {
        coEvery { client.testConnection(any(), any()) } returns true
        vm.testConnection()

        assertEquals(SourceTestResult.Connected, vm.testResult.value)
        assertFalse(vm.isTesting.value)
        coVerify(exactly = 1) { client.testConnection(any(), any()) }
    }

    @Test
    fun `connection failure emits TestFailed with structured code`() = runTest {
        coEvery { client.testConnection(any(), any()) } throws
            SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.CONNECT)
        vm.testConnection()

        assertEquals(
            SourceTestResult.TestFailed(SyncErrorCode.AUTHENTICATION_FAILED),
            vm.testResult.value
        )
        assertFalse(vm.isTesting.value)
    }

    @Test
    fun `socket timeout maps to TIMEOUT code`() = runTest {
        coEvery { client.testConnection(any(), any()) } throws SocketTimeoutException("timed out")
        vm.testConnection()

        assertEquals(SourceTestResult.TestFailed(SyncErrorCode.TIMEOUT), vm.testResult.value)
    }

    @Test
    fun `unknown host maps to UNKNOWN_HOST code`() = runTest {
        coEvery { client.testConnection(any(), any()) } throws UnknownHostException("nope")
        vm.testConnection()

        assertEquals(SourceTestResult.TestFailed(SyncErrorCode.UNKNOWN_HOST), vm.testResult.value)
    }

    // --- save typed emissions ---

    @Test
    fun `save success emits Saved exactly once`() = runTest {
        vm.save()

        assertEquals(SourceSaveResult.Saved, vm.saveResult.value)
        coVerify(exactly = 1) { syncSourceRepository.save(any()) }
        assertFalse(vm.isSaving.value)
    }

    @Test
    fun `save failure emits SaveFailed with structured code`() = runTest {
        coEvery { syncSourceRepository.save(any()) } throws
            SyncException(SyncErrorCode.DATABASE_ERROR, SyncOperation.DOWNLOAD)
        vm.save()

        assertEquals(SourceSaveResult.SaveFailed(SyncErrorCode.DATABASE_ERROR), vm.saveResult.value)
        assertFalse(vm.isSaving.value)
    }

    @Test
    fun `save cancellation propagates and never writes a result`() = runTest {
        // Red line 3: CE must be rethrown; if swallowed by catch(Exception) it would
        // surface as a SaveFailed result — saveResult must stay null.
        coEvery { syncSourceRepository.save(any()) } throws CancellationException("cancelled")
        vm.save()
        advanceUntilIdle()

        assertNull(vm.saveResult.value)
        assertFalse(vm.isSaving.value)
    }

    // --- deleteSource typed emissions ---

    @Test
    fun `delete with relations emits BlockedByRelations and never deletes`() = runTest {
        coEvery { syncSourceRepository.getRelationCount(any()) } returns 3
        vm.deleteSource()

        assertEquals(SourceSaveResult.BlockedByRelations(3), vm.saveResult.value)
        coVerify(exactly = 0) { syncSourceRepository.delete(any()) }
        assertFalse(vm.isSaving.value)
    }

    @Test
    fun `delete success emits Deleted and deletes once`() = runTest {
        coEvery { syncSourceRepository.getRelationCount(any()) } returns 0
        vm.deleteSource()

        assertEquals(SourceSaveResult.Deleted, vm.saveResult.value)
        coVerify(exactly = 1) { syncSourceRepository.delete(any()) }
        assertFalse(vm.isSaving.value)
    }

    @Test
    fun `delete failure emits DeleteFailed with structured code`() = runTest {
        coEvery { syncSourceRepository.getRelationCount(any()) } returns 0
        coEvery { syncSourceRepository.delete(any()) } throws
            SyncException(SyncErrorCode.REMOTE_DELETE_FAILED, SyncOperation.DELETE)
        vm.deleteSource()

        assertEquals(
            SourceSaveResult.DeleteFailed(SyncErrorCode.REMOTE_DELETE_FAILED),
            vm.saveResult.value
        )
        assertFalse(vm.isSaving.value)
    }

    // --- re-trust host key (S1) ---

    /** 指纹卡片上的内容：跟随表单的 (host, port)。 */
    private fun cardFingerprint(port: Int = 22) = HostFingerprint(
        host = "host",
        port = port,
        keyAlgo = "ssh-ed25519",
        sha256Fingerprint = "26:28:14:47:30:f1:56:5b:f3:4a:94:e7:76:91:cc:ca",
        acceptedAtEpochMs = 1L,
    )

    private fun stubLoadedEditForm() {
        coEvery { syncSourceRepository.forgetHostFingerprint(any()) } returns HostFingerprintForgetResult.CLEARED
        coEvery { syncSourceRepository.getById(7L) } returns info
        every { syncSourceRepository.observeHostFingerprint("host", 22) } returns flowOf(cardFingerprint())
    }

    /** `hostFingerprint` 是 WhileSubscribed 流：替屏幕收集它，卡片才有内容。 */
    private fun TestScope.showCard(edit: SyncSourceEditViewModel) {
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { edit.hostFingerprint.collect { } }
    }

    @Test
    fun `re-trust clears the host and port on the card through the repository exactly once`() = runTest {
        stubLoadedEditForm()
        val edit = editVm()
        showCard(edit)
        assertEquals(22, edit.hostFingerprint.value?.port)

        edit.retrustHostKey(cardFingerprint())

        assertEquals(HostKeyRetrustResult.Cleared, edit.retrustResult.value)
        assertFalse(edit.isRetrusting.value)
        coVerify(exactly = 1) { syncSourceRepository.forgetHostFingerprint(cardFingerprint()) }
        coVerify(exactly = 1) { syncSourceRepository.forgetHostFingerprint(any()) }
    }

    @Test
    fun `re-trust targets the host and port on the card, not the saved source`() = runTest {
        stubLoadedEditForm()
        every { syncSourceRepository.observeHostFingerprint("host", 2222) } returns
            flowOf(cardFingerprint(port = 2222))
        val edit = editVm()
        showCard(edit)
        edit.setPort("2222")
        assertEquals(2222, edit.hostFingerprint.value?.port)

        edit.retrustHostKey(cardFingerprint(port = 2222))

        assertEquals(HostKeyRetrustResult.Cleared, edit.retrustResult.value)
        coVerify(exactly = 1) { syncSourceRepository.forgetHostFingerprint(cardFingerprint(port = 2222)) }
        coVerify(exactly = 0) { syncSourceRepository.forgetHostFingerprint(cardFingerprint()) }
    }

    @Test
    fun `re-trust without a trusted fingerprint on the card touches nothing`() = runTest {
        coEvery { syncSourceRepository.getById(7L) } returns info
        every { syncSourceRepository.observeHostFingerprint("host", 22) } returns flowOf(null)
        val edit = editVm()
        showCard(edit)

        edit.setHost("different")
        edit.retrustHostKey(cardFingerprint())

        assertNull(edit.retrustResult.value)
        coVerify(exactly = 0) { syncSourceRepository.forgetHostFingerprint(any()) }
    }

    @Test
    fun `re-trust failure enters the error state with its code and is not swallowed`() = runTest {
        stubLoadedEditForm()
        coEvery { syncSourceRepository.forgetHostFingerprint(cardFingerprint()) } throws
            SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.CONNECT)
        val edit = editVm()
        showCard(edit)

        edit.retrustHostKey(cardFingerprint())

        assertEquals(HostKeyRetrustResult.Failed(SyncErrorCode.STORAGE_ERROR), edit.retrustResult.value)
        assertFalse(edit.isRetrusting.value)

        // 非结构化异常同样落进错误状态（码按 resolveFailureCode 归一），不抛给调用方。
        coEvery { syncSourceRepository.forgetHostFingerprint(cardFingerprint()) } throws
            IllegalStateException("private detail")
        edit.retrustHostKey(cardFingerprint())

        assertEquals(HostKeyRetrustResult.Failed(SyncErrorCode.UNKNOWN), edit.retrustResult.value)
        assertFalse(edit.isRetrusting.value)
    }

    @Test
    fun `re-trust cancellation propagates and never writes a result`() = runTest {
        stubLoadedEditForm()
        coEvery { syncSourceRepository.forgetHostFingerprint(cardFingerprint()) } throws
            CancellationException("cancelled")
        val edit = editVm()
        showCard(edit)

        edit.retrustHostKey(cardFingerprint())
        advanceUntilIdle()

        assertNull(edit.retrustResult.value)
        assertFalse(edit.isRetrusting.value)
    }

    @Test
    fun `re-trust reports AlreadyRemoved when record was already removed`() = runTest {
        stubLoadedEditForm()
        coEvery { syncSourceRepository.forgetHostFingerprint(cardFingerprint()) } returns
            HostFingerprintForgetResult.ALREADY_REMOVED
        val edit = editVm()
        showCard(edit)

        edit.retrustHostKey(cardFingerprint())

        assertEquals(HostKeyRetrustResult.AlreadyRemoved, edit.retrustResult.value)
        assertFalse(edit.isRetrusting.value)
        coVerify(exactly = 1) { syncSourceRepository.forgetHostFingerprint(cardFingerprint()) }
    }

    @Test
    fun `re-trust reports Changed when a replacement fingerprint exists`() = runTest {
        stubLoadedEditForm()
        coEvery { syncSourceRepository.forgetHostFingerprint(cardFingerprint()) } returns
            HostFingerprintForgetResult.REPLACED
        val edit = editVm()
        showCard(edit)

        edit.retrustHostKey(cardFingerprint())

        assertEquals(HostKeyRetrustResult.Changed, edit.retrustResult.value)
        assertFalse(edit.isRetrusting.value)
        coVerify(exactly = 1) { syncSourceRepository.forgetHostFingerprint(cardFingerprint()) }
    }

    @Test
    fun `re-trust on endpoint A does not publish result after switching to endpoint B while in flight`() = runTest {
        val switches: List<(SyncSourceEditViewModel) -> Unit> = listOf(
            { it.setHost("host-b") },
            { it.setPort("2222") },
            { it.setProtocol(SyncProtocol.SMB) },
        )
        for (switchToB in switches) {
            stubLoadedEditForm()
            val pending = CompletableDeferred<HostFingerprintForgetResult>()
            coEvery { syncSourceRepository.forgetHostFingerprint(cardFingerprint()) } coAnswers { pending.await() }
            val edit = editVm()
            showCard(edit)

            edit.retrustHostKey(cardFingerprint())
            assertTrue(edit.isRetrusting.value)
            switchToB(edit)
            pending.complete(HostFingerprintForgetResult.REPLACED)
            advanceUntilIdle()

            assertNull(edit.retrustResult.value)
            assertFalse(edit.isRetrusting.value)
        }

        // In-flight failure for endpoint A also must not leak onto endpoint B.
        stubLoadedEditForm()
        val failing = CompletableDeferred<HostFingerprintForgetResult>()
        coEvery { syncSourceRepository.forgetHostFingerprint(cardFingerprint()) } coAnswers { failing.await() }
        val edit = editVm()
        showCard(edit)
        edit.retrustHostKey(cardFingerprint())
        edit.setHost("host-b")
        failing.completeExceptionally(SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.CONNECT))
        advanceUntilIdle()

        assertNull(edit.retrustResult.value)
        assertFalse(edit.isRetrusting.value)
    }

    @Test
    fun `switching endpoint clears prior re-trust result while non-endpoint edits preserve it`() = runTest {
        val switches: List<(SyncSourceEditViewModel) -> Unit> = listOf(
            { it.setProtocol(SyncProtocol.SMB) },
            { it.setHost("host-b") },
            { it.setPort("2222") },
        )
        for (switchEndpoint in switches) {
            stubLoadedEditForm()
            coEvery { syncSourceRepository.forgetHostFingerprint(cardFingerprint()) } returns
                HostFingerprintForgetResult.REPLACED
            val edit = editVm()
            showCard(edit)

            edit.retrustHostKey(cardFingerprint())
            assertEquals(HostKeyRetrustResult.Changed, edit.retrustResult.value)

            // Non-endpoint edits keep the result for the same endpoint.
            edit.setName("renamed")
            edit.setUsername("other-user")
            edit.setPassword("other-pw")
            assertEquals(HostKeyRetrustResult.Changed, edit.retrustResult.value)

            switchEndpoint(edit)
            assertNull(edit.retrustResult.value)
        }
    }

    private fun TestScope.editWithMismatchTestResult(): SyncSourceEditViewModel {
        stubLoadedEditForm()
        coEvery { client.testConnection(any(), any()) } throws
            SyncException(SyncErrorCode.HOST_KEY_MISMATCH, SyncOperation.CONNECT)
        val edit = editVm()
        showCard(edit)
        edit.testConnection()
        assertEquals(SourceTestResult.TestFailed(SyncErrorCode.HOST_KEY_MISMATCH), edit.testResult.value)
        return edit
    }

    @Test
    fun `re-trust cleared clears stale mismatch test result`() = runTest {
        val edit = editWithMismatchTestResult()
        edit.retrustHostKey(cardFingerprint())
        assertEquals(HostKeyRetrustResult.Cleared, edit.retrustResult.value)
        assertNull(edit.testResult.value)
        assertFalse(edit.isRetrusting.value)
    }

    @Test
    fun `re-trust already removed clears stale mismatch test result`() = runTest {
        val edit = editWithMismatchTestResult()
        coEvery { syncSourceRepository.forgetHostFingerprint(cardFingerprint()) } returns
            HostFingerprintForgetResult.ALREADY_REMOVED
        edit.retrustHostKey(cardFingerprint())
        assertEquals(HostKeyRetrustResult.AlreadyRemoved, edit.retrustResult.value)
        assertNull(edit.testResult.value)
        assertFalse(edit.isRetrusting.value)
    }

    @Test
    fun `re-trust failure keeps mismatch test result`() = runTest {
        val edit = editWithMismatchTestResult()
        coEvery { syncSourceRepository.forgetHostFingerprint(cardFingerprint()) } throws
            SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.CONNECT)
        edit.retrustHostKey(cardFingerprint())
        assertEquals(HostKeyRetrustResult.Failed(SyncErrorCode.STORAGE_ERROR), edit.retrustResult.value)
        assertEquals(SourceTestResult.TestFailed(SyncErrorCode.HOST_KEY_MISMATCH), edit.testResult.value)
        assertFalse(edit.isRetrusting.value)
    }

    @Test
    fun `re-trust replaced keeps mismatch test result`() = runTest {
        val edit = editWithMismatchTestResult()
        coEvery { syncSourceRepository.forgetHostFingerprint(cardFingerprint()) } returns
            HostFingerprintForgetResult.REPLACED
        edit.retrustHostKey(cardFingerprint())
        assertEquals(HostKeyRetrustResult.Changed, edit.retrustResult.value)
        assertEquals(SourceTestResult.TestFailed(SyncErrorCode.HOST_KEY_MISMATCH), edit.testResult.value)
        assertFalse(edit.isRetrusting.value)
    }

    private suspend fun TestScope.assertInFlightRetrust(
        expected: HostKeyRetrustResult, invalidatesTest: Boolean,
        forget: () -> HostFingerprintForgetResult = { HostFingerprintForgetResult.CLEARED },
    ) {
        stubLoadedEditForm()
        coEvery { syncSourceRepository.forgetHostFingerprint(cardFingerprint()) } coAnswers { forget() }
        val pending = CompletableDeferred<Boolean>()
        var testJob: Job? = null
        coEvery { client.testConnection(any(), any()) } coAnswers {
            testJob = currentCoroutineContext()[Job]; if (invalidatesTest) pending.lateResult() else pending.await()
        }
        val edit = editVm().also { showCard(it) }
        try {
            edit.testConnection()
            val job = checkNotNull(testJob)
            assertTrue(edit.isTesting.value && job.isActive)
            edit.retrustHostKey(cardFingerprint())
            assertEquals(expected to false, edit.retrustResult.value to edit.isRetrusting.value)
            val afterRetrust = edit.isTesting.value to job.isCancelled
            pending.completeExceptionally(SyncException(SyncErrorCode.HOST_KEY_MISMATCH, SyncOperation.CONNECT))
            advanceUntilIdle()
            if (invalidatesTest) assertNull(edit.testResult.value)
            else assertEquals(SourceTestResult.TestFailed(SyncErrorCode.HOST_KEY_MISMATCH), edit.testResult.value)
            assertEquals(!invalidatesTest to invalidatesTest, afterRetrust)
            assertFalse(edit.isTesting.value)
            coVerify(exactly = 1) { syncSourceRepository.forgetHostFingerprint(cardFingerprint()) }
        } finally {
            pending.complete(false); advanceUntilIdle()
        }
    }

    @Test fun `in-flight mismatch after re-trust cleared cannot restore test result`() = runTest {
        assertInFlightRetrust(HostKeyRetrustResult.Cleared, invalidatesTest = true)
    }

    @Test fun `in-flight mismatch after re-trust already removed cannot restore test result`() = runTest {
        assertInFlightRetrust(HostKeyRetrustResult.AlreadyRemoved, true) { HostFingerprintForgetResult.ALREADY_REMOVED }
    }

    @Test fun `re-trust replaced leaves in-flight test running and publishes late mismatch`() = runTest {
        assertInFlightRetrust(HostKeyRetrustResult.Changed, false) { HostFingerprintForgetResult.REPLACED }
    }

    @Test fun `re-trust failure leaves in-flight test running and publishes late mismatch`() = runTest {
        assertInFlightRetrust(HostKeyRetrustResult.Failed(SyncErrorCode.STORAGE_ERROR), false) {
            throw SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.CONNECT)
        }
    }

    @Test fun `new connection test after re-trust cleared publishes result normally`() = runTest {
        val edit = editWithMismatchTestResult()
        edit.retrustHostKey(cardFingerprint())
        assertEquals(HostKeyRetrustResult.Cleared to null, edit.retrustResult.value to edit.testResult.value)
        coEvery { client.testConnection(any(), any()) } returns true
        edit.testConnection()
        assertEquals(SourceTestResult.Connected to false, edit.testResult.value to edit.isTesting.value)
        coVerify(exactly = 2) { client.testConnection(any(), any()) }
    }

    @Test fun `stale re-trust after endpoint switch neither cancels nor clears current test`() = runTest {
        val cleared = HostFingerprintForgetResult.CLEARED
        val cases = listOf<Triple<HostFingerprintForgetResult, Boolean, (SyncSourceEditViewModel) -> Unit>>(
            Triple(cleared, true) { it.setHost("host-b") },
            Triple(cleared, true) { it.setPort("2222") },
            Triple(cleared, true) { it.setProtocol(SyncProtocol.SMB) },
            Triple(cleared, true) { it.setHost("host-b"); it.setHost("host") },
            Triple(HostFingerprintForgetResult.ALREADY_REMOVED, true) { it.setHost("host-b") },
            Triple(cleared, false) { it.setHost("host-b") },
        )
        for ((outcome, inFlight, switchEndpoint) in cases) {
            stubLoadedEditForm()
            val retrust = CompletableDeferred<HostFingerprintForgetResult>()
            val test = CompletableDeferred<Boolean>()
            var testJob: Job? = null
            coEvery { syncSourceRepository.forgetHostFingerprint(cardFingerprint()) } coAnswers { retrust.await() }
            coEvery { client.testConnection(any(), any()) } coAnswers {
                testJob = currentCoroutineContext()[Job]; if (inFlight) test.await() else true
            }
            val edit = editVm().also { showCard(it) }
            try {
                edit.retrustHostKey(cardFingerprint())
                switchEndpoint(edit)
                edit.testConnection()
                retrust.complete(outcome)
                advanceUntilIdle()
                assertEquals(null to false, edit.retrustResult.value to edit.isRetrusting.value)
                if (inFlight) {
                    assertTrue(edit.isTesting.value && checkNotNull(testJob).isActive)
                    test.complete(true); advanceUntilIdle()
                }
                assertEquals(SourceTestResult.Connected to false, edit.testResult.value to edit.isTesting.value)
            } finally {
                retrust.complete(outcome); test.complete(false); advanceUntilIdle()
            }
        }
    }
}
