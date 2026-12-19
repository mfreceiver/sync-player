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
import cn.vectory.syncplayer.debug.DebugLogger
import cn.vectory.syncplayer.storage.StoragePaths
import cn.vectory.syncplayer.sync.RemoteFileClient
import cn.vectory.syncplayer.sync.RemoteFileClientFactory
import cn.vectory.syncplayer.sync.VOLUME_ID_INTERNAL
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Cleanup boundary of the two background jobs of [SyncRelationEditViewModel] (ADR-031):
 * the closing disconnect never hides the failure that is already in flight.
 *  - a listing that throws an [Error] keeps being the job's completion cause, with the
 *    cancellation or [Error] of the disconnect attached under it (old contract: only the
 *    disconnect cancellation remained, i.e. the job silently looked cancelled, or the
 *    disconnect error replaced the listing error);
 *  - without a failure in flight an ordinary disconnect failure is exactly one safe WARN and
 *    the listing / [RelationTestResult.DirAccessible] result is kept;
 *  - the browse disconnect cancellation still invalidates the current validation, the busy
 *    and selectable flags are reset after the cleanup, and an outdated request never owns
 *    the newer request's state.
 *
 * Assertions cover exception identity, the suppressed list, state values and call counts;
 * never user-visible copy.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncRelationEditViewModelCleanupBoundaryTest {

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
        id = 1L, name = "smb", protocol = SyncProtocol.SMB,
        host = "h", port = 445, username = "u", password = "p"
    )

    private lateinit var vm: SyncRelationEditViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        DebugLogger.clear()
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
            savedStateHandle = SavedStateHandle()
        )
    }

    @After
    fun tearDown() {
        unmockkAll()
        Dispatchers.resetMain()
        DebugLogger.clear()
    }

    /**
     * The jobs are launched in viewModelScope, a root scope: an [Error] that ends a job there
     * is an uncaught exception. `Dispatchers.Main` is a test dispatcher here, so [runTest]
     * attributes that exception to the test it runs and fails with it. This returns that
     * exception, and null when the job ended without one. Left outside any [runTest], the same
     * exception would be parked and fail the next `runTest` in this JVM.
     */
    private fun uncaughtOf(block: suspend TestScope.() -> Unit): Throwable? =
        runCatching { runTest { block() } }.exceptionOrNull()

    private fun disconnectWarnings(label: String): List<DebugLogger.LogEntry> =
        DebugLogger.snapshot().filter {
            it.level == DebugLogger.Level.WARN && it.message.startsWith(label)
        }

    private fun browseMedia() {
        vm.selectSource(1L)
        vm.setRemotePath("/media")
    }

    private suspend fun <T> CompletableDeferred<T>.lateResult(): T = suspendCoroutine { continuation ->
        invokeOnCompletion { failure ->
            if (failure == null) continuation.resume(getCompleted())
            else continuation.resumeWithException(failure)
        }
    }

    // --- 浏览目录 ---

    @Test
    fun `browse job ends with the listing error and keeps the disconnect cancellation under it`() {
        val listing = LinkageError("listing")
        val disconnect = CancellationException("cancel-disconnect")
        coEvery { client.listDirectories("/media") } throws listing
        coEvery { client.disconnect() } throws disconnect
        browseMedia()

        val uncaught = uncaughtOf { vm.browseRemote() }

        assertSame(listing, uncaught)
        assertEquals(listOf<Throwable>(disconnect), checkNotNull(uncaught).suppressed.toList())
        assertFalse(vm.isBrowsing.value)
        assertFalse(vm.canSelectRemotePath.value)
        assertTrue(vm.remoteDirectories.value.isEmpty())
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `browse job ends with the listing error and keeps a disconnect error under it`() {
        val listing = LinkageError("listing")
        val disconnect = OutOfMemoryError("disconnect")
        coEvery { client.listDirectories("/media") } throws listing
        coEvery { client.disconnect() } throws disconnect
        browseMedia()

        val uncaught = uncaughtOf { vm.browseRemote() }

        assertSame(listing, uncaught)
        assertEquals(listOf<Throwable>(disconnect), checkNotNull(uncaught).suppressed.toList())
        assertFalse(vm.isBrowsing.value)
        assertFalse(vm.canSelectRemotePath.value)
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `browse keeps the listing and warns once when the disconnect fails ordinarily`() {
        coEvery { client.listDirectories("/media") } returns listOf(RemoteFile("/media/a", "a", true))
        coEvery { client.disconnect() } throws IllegalStateException("private detail")
        browseMedia()

        val uncaught = uncaughtOf { vm.browseRemote() }

        assertNull(uncaught)
        val warnings = disconnectWarnings(BROWSE_DISCONNECT_LABEL)
        assertEquals(1, warnings.size)
        assertFalse(warnings.single().message.contains("private detail"))
        assertEquals(1, vm.remoteDirectories.value.size)
        assertFalse(vm.isBrowsing.value)
        assertTrue(vm.canSelectRemotePath.value)
        assertTrue(vm.selectRemotePath())
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `browse disconnect cancellation invalidates the current validation`() {
        val disconnect = CancellationException("cancel-disconnect")
        coEvery { client.listDirectories("/media") } returns listOf(RemoteFile("/media/a", "a", true))
        coEvery { client.disconnect() } throws disconnect
        browseMedia()

        val uncaught = uncaughtOf { vm.browseRemote() }

        // A null uncaught exception alone cannot tell "the job was cancelled" from "the job
        // completed": the disconnect cancellation has to END the job — swallowed by the outer
        // catch, it would turn this into a browse that merely ended without a selection.
        val job = browseJobOf(vm)
        var completionCause: Throwable? = null
        job.invokeOnCompletion { completionCause = it }
        assertTrue("the browse job must end cancelled, was completed=${job.isCompleted}", job.isCancelled)
        assertTrue("completion cause=$completionCause", completionCause is CancellationException)
        assertSame(disconnect, originalOf(checkNotNull(completionCause)))
        assertNull(uncaught)
        assertEquals(1, vm.remoteDirectories.value.size)
        assertFalse(vm.isBrowsing.value)
        assertFalse(vm.canSelectRemotePath.value)
        assertFalse(vm.selectRemotePath())
        assertTrue(disconnectWarnings(BROWSE_DISCONNECT_LABEL).isEmpty())
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `cleanup of an outdated browse request leaves the newer request state alone`() = runTest {
        val old = CompletableDeferred<List<RemoteFile>>()
        val fresh = CompletableDeferred<List<RemoteFile>>()
        var disconnects = 0
        coEvery { client.listDirectories("/old") } coAnswers { old.lateResult() }
        coEvery { client.listDirectories("/new") } coAnswers { fresh.await() }
        coEvery { client.disconnect() } coAnswers {
            if (disconnects++ == 0) throw CancellationException("cancel-disconnect")
        }
        try {
            vm.selectSource(1L)
            vm.setRemotePath("/old")
            vm.browseRemote()
            assertTrue(vm.isBrowsing.value)
            vm.setRemotePath("/new")
            assertEquals(false, vm.isBrowsing.value)
            vm.browseRemote()
            old.completeExceptionally(SyncSourceCredentialUncertainException(1L))
            advanceUntilIdle()
            assertTrue(vm.isBrowsing.value)
            assertFalse(vm.canSelectRemotePath.value)
            assertFalse(vm.credentialsRequired.value)
            fresh.complete(listOf(RemoteFile("/new/b", "b", true)))
            advanceUntilIdle()

            assertFalse(vm.isBrowsing.value)
            assertEquals(listOf("/new/b"), vm.remoteDirectories.value.map { it.path })
            assertTrue(vm.canSelectRemotePath.value)
            assertTrue(vm.selectRemotePath())
            assertNull(vm.browseError.value)
            assertTrue(disconnectWarnings(BROWSE_DISCONNECT_LABEL).isEmpty())
            coVerify(exactly = 2) { client.disconnect() }
        } finally {
            old.complete(emptyList())
            fresh.complete(emptyList())
            advanceUntilIdle()
        }
    }

    // --- 测试路径 ---

    @Test
    fun `test job ends with the listing error and keeps the disconnect cancellation under it`() {
        val listing = LinkageError("listing")
        val disconnect = CancellationException("cancel-disconnect")
        coEvery { client.listDirectories("/media") } throws listing
        coEvery { client.disconnect() } throws disconnect
        browseMedia()

        val uncaught = uncaughtOf { vm.testRemotePath() }

        assertSame(listing, uncaught)
        assertEquals(listOf<Throwable>(disconnect), checkNotNull(uncaught).suppressed.toList())
        assertFalse(vm.isTesting.value)
        assertNull(vm.testResult.value)
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `test path keeps DirAccessible and warns once when the disconnect fails ordinarily`() {
        coEvery { client.listDirectories("/media") } returns emptyList()
        coEvery { client.disconnect() } throws IllegalStateException("private detail")
        browseMedia()

        val uncaught = uncaughtOf { vm.testRemotePath() }

        assertNull(uncaught)
        val warnings = disconnectWarnings(TEST_PATH_DISCONNECT_LABEL)
        assertEquals(1, warnings.size)
        assertFalse(warnings.single().message.contains("private detail"))
        assertTrue(disconnectWarnings(BROWSE_DISCONNECT_LABEL).isEmpty())
        assertEquals(RelationTestResult.DirAccessible, vm.testResult.value)
        assertFalse(vm.isTesting.value)
        coVerify(exactly = 1) { client.disconnect() }
    }

    @Test
    fun `cleanup of an outdated test request leaves the newer request state alone`() = runTest {
        val old = CompletableDeferred<List<RemoteFile>>()
        val fresh = CompletableDeferred<List<RemoteFile>>()
        var disconnects = 0
        coEvery { client.listDirectories("/old") } coAnswers { old.lateResult() }
        coEvery { client.listDirectories("/new") } coAnswers { fresh.await() }
        coEvery { client.disconnect() } coAnswers {
            if (disconnects++ == 0) throw CancellationException("cancel-disconnect")
        }
        try {
            vm.selectSource(1L)
            vm.setRemotePath("/old")
            vm.testRemotePath()
            assertTrue(vm.isTesting.value)
            vm.setRemotePath("/new")
            assertEquals(false, vm.isTesting.value)
            vm.testRemotePath()
            old.completeExceptionally(SyncSourceCredentialUncertainException(1L))
            advanceUntilIdle()
            assertTrue(vm.isTesting.value)
            assertNull(vm.testResult.value)
            fresh.complete(emptyList())
            advanceUntilIdle()

            assertEquals(RelationTestResult.DirAccessible, vm.testResult.value)
            assertFalse(vm.isTesting.value)
            assertFalse(vm.credentialsRequired.value)
            assertTrue(disconnectWarnings(TEST_PATH_DISCONNECT_LABEL).isEmpty())
            coVerify(exactly = 2) { client.disconnect() }
        } finally {
            old.complete(emptyList())
            fresh.complete(emptyList())
            advanceUntilIdle()
        }
    }

    /**
     * The browse job itself: the ViewModel keeps it in a private field, read here only to
     * observe how the job ended (the product code is not opened up for the test's sake).
     */
    private fun browseJobOf(vm: SyncRelationEditViewModel): Job =
        SyncRelationEditViewModel::class.java.getDeclaredField("browseJob")
            .apply { isAccessible = true }
            .get(vm) as Job

    /**
     * Stack-trace recovery may copy an exception (same type, cause = the original): read the
     * original back along the cause chain.
     */
    private fun originalOf(error: Throwable): Throwable =
        generateSequence(error) { current -> current.cause?.takeIf { it !== current } }.last()

    private companion object {
        const val BROWSE_DISCONNECT_LABEL = "RELATION_BROWSE disconnect"
        const val TEST_PATH_DISCONNECT_LABEL = "RELATION_TEST_PATH disconnect"
    }
}
