package cn.vectory.syncplayer.settings

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import cn.vectory.syncplayer.data.model.RemoteFile
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.data.repository.SyncSourceCredentialUncertainException
import cn.vectory.syncplayer.data.repository.SyncSourceRepository
import cn.vectory.syncplayer.data.repository.UserPreferencesRepository
import cn.vectory.syncplayer.storage.StoragePaths
import cn.vectory.syncplayer.sync.RemoteFileClient
import cn.vectory.syncplayer.sync.RemoteFileClientFactory
import cn.vectory.syncplayer.sync.VOLUME_ID_INTERNAL
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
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

/**
 * S18 contract tests for [SyncRelationEditViewModel.cancelRemoteBrowse]:
 * closing the remote browser dialog cancels any in-flight browse, resets browse state
 * synchronously in the calling frame, invalidates late browse results/failures/cleanup
 * via explicit browse ownership, and leaves connection-test state and unrelated form
 * state untouched.
 *
 * Covers brief items 1–4, 6–8, plus an explicit late-`listDirectories` guard with
 * unchanged `remoteGeneration`. Item 5 (Compose cancel click) lives in
 * [SyncRelationEditBrowseFailureComposeTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncRelationEditViewModelBrowseCancelTest {

    private val syncRelationRepository = mockk<SyncRelationRepository>(relaxed = true)
    private val syncSourceRepository = mockk<SyncSourceRepository>(relaxed = true)
    private val remoteFileClientFactory = mockk<RemoteFileClientFactory>(relaxed = true)
    private val defaultVolume = MutableStateFlow(VOLUME_ID_INTERNAL)
    private val userPreferences = mockk<UserPreferencesRepository> {
        every { defaultWriteVolume } returns defaultVolume
    }
    private val storagePaths = mockk<StoragePaths>(relaxed = true)
    private val context = mockk<Context>(relaxed = true)
    private val client = mockk<RemoteFileClient>(relaxed = true)
    private val source = SyncSource(
        id = 1L,
        name = "smb",
        protocol = SyncProtocol.SMB,
        host = "h",
        port = 445,
        username = "u",
        password = "p",
    )

    private lateinit var vm: SyncRelationEditViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        coEvery { syncSourceRepository.getAll() } returns listOf(source)
        coEvery { syncSourceRepository.getById(1L) } returns source
        every { remoteFileClientFactory.create(any()) } returns client
        every { context.getString(any()) } answers { "res-${firstArg<Int>()}" }
        every { context.getString(any(), any()) } answers { "res-${firstArg<Int>()}" }
        vm = SyncRelationEditViewModel(
            syncRelationRepository = syncRelationRepository,
            syncSourceRepository = syncSourceRepository,
            remoteFileClientFactory = remoteFileClientFactory,
            storagePaths = storagePaths,
            userPreferences = userPreferences,
            context = context,
            ioDispatcher = UnconfinedTestDispatcher(),
            savedStateHandle = SavedStateHandle(),
        )
    }

    @After
    fun tearDown() {
        unmockkAll()
        Dispatchers.resetMain()
    }

    private fun prepareBrowseTarget() {
        vm.selectSource(1L)
        vm.setRemotePath("/media")
    }

    private suspend fun <T> CompletableDeferred<T>.lateResult(): T = suspendCoroutine { continuation ->
        invokeOnCompletion { failure ->
            if (failure == null) continuation.resume(getCompleted())
            else continuation.resumeWithException(failure)
        }
    }

    private fun browseJobOf(viewModel: SyncRelationEditViewModel): Job? =
        SyncRelationEditViewModel::class.java.getDeclaredField("browseJob")
            .apply { isAccessible = true }
            .get(viewModel) as Job?

    private fun testJobOf(viewModel: SyncRelationEditViewModel): Job? =
        SyncRelationEditViewModel::class.java.getDeclaredField("testJob")
            .apply { isAccessible = true }
            .get(viewModel) as Job?

    private fun validatedDirectoryOf(viewModel: SyncRelationEditViewModel): Any? =
        SyncRelationEditViewModel::class.java.getDeclaredField("validatedDirectory")
            .apply { isAccessible = true }
            .get(viewModel)

    private fun remoteGenerationOf(viewModel: SyncRelationEditViewModel): Long =
        SyncRelationEditViewModel::class.java.getDeclaredField("remoteGeneration")
            .apply { isAccessible = true }
            .getLong(viewModel)

    private fun assertBrowseStateCleared() {
        assertFalse(vm.isBrowsing.value)
        assertFalse(vm.canSelectRemotePath.value)
        assertTrue(vm.remoteDirectories.value.isEmpty())
        assertNull(vm.browseError.value)
        assertNull(validatedDirectoryOf(vm))
    }

    // 1. 取消在途浏览立即复位状态并丢弃迟到列表（connect 非取消挂起）
    @Test
    fun `cancelRemoteBrowse resets browse state immediately and drops late connect result`() = runTest {
        val connectGate = CompletableDeferred<Unit>()
        coEvery { client.connect(any(), any()) } coAnswers { connectGate.lateResult() }
        coEvery { client.listDirectories("/media") } returns listOf(RemoteFile("/media/late", "late", true))
        prepareBrowseTarget()
        try {
            vm.browseRemote()
            assertTrue(vm.isBrowsing.value)
            val job = requireNotNull(browseJobOf(vm))

            vm.cancelRemoteBrowse()

            assertTrue(job.isCancelled)
            assertBrowseStateCleared()

            connectGate.complete(Unit)
            advanceUntilIdle()

            assertBrowseStateCleared()
            assertFalse(vm.selectRemotePath())
            var completionCause: Throwable? = null
            job.invokeOnCompletion { completionCause = it }
            assertTrue(job.isCompleted)
            assertTrue(job.isCancelled)
            assertTrue(completionCause is CancellationException)
            coVerify(exactly = 1) { client.disconnect() }
        } finally {
            connectGate.complete(Unit)
            advanceUntilIdle()
        }
    }

    // 1b. 显式浏览归属守卫：未重开弹窗（remoteGeneration 不变）时丢弃迟到的 listDirectories 列表
    @Test
    fun `cancelRemoteBrowse drops late listDirectories result without reopening dialog`() = runTest {
        val listGate = CompletableDeferred<List<RemoteFile>>()
        coEvery { client.listDirectories("/media") } coAnswers { listGate.lateResult() }
        prepareBrowseTarget()
        try {
            vm.browseRemote()
            val genBefore = remoteGenerationOf(vm)
            val job = requireNotNull(browseJobOf(vm))

            vm.cancelRemoteBrowse()

            assertEquals(genBefore, remoteGenerationOf(vm))
            assertTrue(job.isCancelled)
            assertBrowseStateCleared()

            listGate.complete(listOf(RemoteFile("/media/late", "late", true)))
            advanceUntilIdle()

            assertBrowseStateCleared()
            assertFalse(vm.selectRemotePath())
            assertTrue(job.isCompleted)
            assertTrue(job.isCancelled)
            coVerify(exactly = 1) { client.disconnect() }
        } finally {
            listGate.complete(emptyList())
            advanceUntilIdle()
        }
    }

    // 2. 取消浏览不触碰连接测试（既有 testResult、在途测试、及收尾阶段均保持）
    @Test
    fun `cancelRemoteBrowse leaves connection test and testResult untouched`() = runTest {
        val connectGate = CompletableDeferred<Unit>()
        val disconnectGate = CompletableDeferred<Unit>()
        prepareBrowseTarget()
        try {
            coEvery { client.listDirectories("/media") } returns emptyList()
            vm.testRemotePath()
            assertEquals(RelationTestResult.DirAccessible, vm.testResult.value)
            val genAfterFirst = remoteGenerationOf(vm)

            vm.cancelRemoteBrowse()

            assertEquals(RelationTestResult.DirAccessible, vm.testResult.value)
            assertEquals(genAfterFirst, remoteGenerationOf(vm))

            coEvery { client.connect(any(), any()) } coAnswers { connectGate.await() }
            vm.testRemotePath()
            val inFlightJob = requireNotNull(testJobOf(vm))
            val genDuringConnect = remoteGenerationOf(vm)
            assertTrue(vm.isTesting.value)

            vm.cancelRemoteBrowse()

            assertTrue(vm.isTesting.value)
            assertFalse(inFlightJob.isCancelled)
            assertEquals(genDuringConnect, remoteGenerationOf(vm))

            connectGate.complete(Unit)
            advanceUntilIdle()
            assertEquals(RelationTestResult.DirAccessible, vm.testResult.value)
            assertFalse(vm.isTesting.value)

            coEvery { client.connect(any(), any()) } returns Unit
            coEvery { client.disconnect() } coAnswers { disconnectGate.await() }
            vm.testRemotePath()
            val closingJob = requireNotNull(testJobOf(vm))
            assertTrue(vm.isTesting.value)
            assertEquals(RelationTestResult.DirAccessible, vm.testResult.value)

            vm.cancelRemoteBrowse()

            assertTrue(vm.isTesting.value)
            assertFalse(closingJob.isCancelled)
            assertEquals(RelationTestResult.DirAccessible, vm.testResult.value)

            disconnectGate.complete(Unit)
            advanceUntilIdle()
            assertEquals(RelationTestResult.DirAccessible, vm.testResult.value)
            assertFalse(vm.isTesting.value)
        } finally {
            connectGate.complete(Unit)
            disconnectGate.complete(Unit)
            advanceUntilIdle()
        }
    }

    // 3. 取消后立刻重新浏览：旧结果丢弃，新列表发布且可选择
    @Test
    fun `cancelRemoteBrowse allows immediate re-browse and isolates stale browse result`() = runTest {
        val firstClient = mockk<RemoteFileClient>(relaxed = true)
        val secondClient = mockk<RemoteFileClient>(relaxed = true)
        var created = 0
        every { remoteFileClientFactory.create(any()) } answers {
            if (created++ == 0) firstClient else secondClient
        }
        val oldGate = CompletableDeferred<List<RemoteFile>>()
        val newGate = CompletableDeferred<List<RemoteFile>>()
        coEvery { firstClient.listDirectories("/media") } coAnswers { oldGate.lateResult() }
        coEvery { secondClient.listDirectories("/media") } coAnswers { newGate.await() }
        prepareBrowseTarget()
        try {
            vm.browseRemote()
            assertTrue(vm.isBrowsing.value)

            vm.cancelRemoteBrowse()
            assertFalse(vm.isBrowsing.value)

            vm.browseRemote()
            assertTrue(vm.isBrowsing.value)
            assertEquals(2, created)

            oldGate.complete(listOf(RemoteFile("/media/stale", "stale", true)))
            advanceUntilIdle()

            assertTrue(vm.isBrowsing.value)
            assertTrue(vm.remoteDirectories.value.isEmpty())
            assertFalse(vm.canSelectRemotePath.value)
            assertNull(vm.browseError.value)
            coVerify(exactly = 1) { firstClient.disconnect() }

            newGate.complete(listOf(RemoteFile("/media/fresh", "fresh", true)))
            advanceUntilIdle()

            assertFalse(vm.isBrowsing.value)
            assertEquals(listOf("/media/fresh"), vm.remoteDirectories.value.map { it.path })
            assertTrue(vm.canSelectRemotePath.value)
            assertTrue(vm.selectRemotePath())
            assertNull(vm.browseError.value)
            coVerify(exactly = 1) { secondClient.disconnect() }
        } finally {
            oldGate.complete(emptyList())
            newGate.complete(emptyList())
            advanceUntilIdle()
        }
    }

    // 4. 没有在途浏览时调用入口是安全的，且保留 testResult / credentialsRequired / error
    @Test
    fun `cancelRemoteBrowse with no in-flight browse is safe and preserves unrelated state`() = runTest {
        prepareBrowseTarget()
        coEvery { client.listDirectories("/media") } returns emptyList()
        vm.testRemotePath()
        assertEquals(RelationTestResult.DirAccessible, vm.testResult.value)
        assertNull(browseJobOf(vm))

        vm.cancelRemoteBrowse()

        assertEquals(RelationTestResult.DirAccessible, vm.testResult.value)
        assertBrowseStateCleared()
        assertFalse(vm.isTesting.value)

        coEvery { syncSourceRepository.getById(1L) } throws SyncSourceCredentialUncertainException(1L)
        vm.testRemotePath()
        assertTrue(vm.credentialsRequired.value)
        assertEquals(RelationTestResult.CredentialsRequired, vm.testResult.value)

        vm.cancelRemoteBrowse()

        assertTrue(vm.credentialsRequired.value)
        assertEquals(RelationTestResult.CredentialsRequired, vm.testResult.value)

        vm.save()
        val validationError = vm.error.value
        assertNotNull(validationError)

        vm.cancelRemoteBrowse()

        assertEquals(validationError, vm.error.value)
    }

    // 6. 旧作业迟到的通用失败不覆盖状态且收尾断开恰好一次
    @Test
    fun `late generic failure after cancelRemoteBrowse does not overwrite browse state`() = runTest {
        val connectGate = CompletableDeferred<Unit>()
        coEvery { client.connect(any(), any()) } coAnswers { connectGate.lateResult() }
        prepareBrowseTarget()
        try {
            vm.browseRemote()
            val genBefore = remoteGenerationOf(vm)

            vm.cancelRemoteBrowse()
            assertEquals(genBefore, remoteGenerationOf(vm))

            connectGate.completeExceptionally(IOException("late failure"))
            advanceUntilIdle()

            assertBrowseStateCleared()
            assertFalse(vm.credentialsRequired.value)
            coVerify(exactly = 1) { client.disconnect() }
        } finally {
            connectGate.complete(Unit)
            advanceUntilIdle()
        }
    }

    // 7. 旧作业迟到的凭据不确定失败不改写 credentialsRequired
    @Test
    fun `late credential uncertain failure after cancelRemoteBrowse does not set credentialsRequired`() = runTest {
        val connectGate = CompletableDeferred<Unit>()
        coEvery { client.connect(any(), any()) } coAnswers { connectGate.lateResult() }
        prepareBrowseTarget()
        try {
            vm.browseRemote()
            val genBefore = remoteGenerationOf(vm)

            vm.cancelRemoteBrowse()
            assertEquals(genBefore, remoteGenerationOf(vm))

            connectGate.completeExceptionally(SyncSourceCredentialUncertainException(1L))
            advanceUntilIdle()

            assertFalse(vm.credentialsRequired.value)
            assertBrowseStateCleared()
            coVerify(exactly = 1) { client.disconnect() }
        } finally {
            connectGate.complete(Unit)
            advanceUntilIdle()
        }
    }

    // 8. 迟到失败时的收尾回程：disconnect 挂起期间与放行之后五项状态均不变
    @Test
    fun `late failure cleanup return trip leaves state untouched during and after disconnect`() = runTest {
        val connectGate = CompletableDeferred<Unit>()
        val disconnectStarted = CompletableDeferred<Unit>()
        val disconnectGate = CompletableDeferred<Unit>()
        coEvery { client.connect(any(), any()) } coAnswers { connectGate.lateResult() }
        coEvery { client.disconnect() } coAnswers {
            disconnectStarted.complete(Unit)
            disconnectGate.lateResult()
        }
        prepareBrowseTarget()
        try {
            vm.browseRemote()
            val genBefore = remoteGenerationOf(vm)
            val job = requireNotNull(browseJobOf(vm))

            vm.cancelRemoteBrowse()
            assertEquals(genBefore, remoteGenerationOf(vm))

            connectGate.completeExceptionally(IOException("late failure"))
            advanceUntilIdle()

            assertTrue(disconnectStarted.isCompleted)
            assertBrowseStateCleared()
            assertFalse(vm.credentialsRequired.value)

            disconnectGate.complete(Unit)
            advanceUntilIdle()

            assertTrue(job.isCompleted)
            assertTrue(job.isCancelled)
            assertBrowseStateCleared()
            assertFalse(vm.credentialsRequired.value)
            coVerify(exactly = 1) { client.disconnect() }
        } finally {
            connectGate.complete(Unit)
            disconnectGate.complete(Unit)
            advanceUntilIdle()
        }
    }
}
