package cn.vectory.syncplayer.browser

import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.playback.actions.UndoResult
import cn.vectory.syncplayer.sync.DeleteOutcome
import cn.vectory.syncplayer.sync.RemovalIntent
import cn.vectory.syncplayer.sync.SyncConfigurationWrites
import cn.vectory.syncplayer.sync.SyncStoragePort
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocalCopyRemovalTest {
    private val repository = mockk<VideoRepository>()
    private val relations = mockk<SyncRelationRepository>()
    private val port = mockk<SyncStoragePort>()
    private val dispatcher = StandardTestDispatcher()
    private val mutex = Mutex()
    private val id = 12L
    private val row = file(id, "album/first.mp4")
    private val rows = mutableMapOf(id to row)
    private var roots = emptyList<String>()
    private val fileOperations = FileOperationsUseCase(
        repository, mockk(), relations, SyncConfigurationWrites,
        mockk { every { storageOperationMutex } returns mutex },
        port, mockk(relaxed = true), dispatcher,
    )
    private val undo = UndoDeleteUseCase(fileOperations, mockk(), repository, mockk(relaxed = true), dispatcher)

    @Before
    fun stubReads() {
        coEvery { relations.getAllBasePaths() } coAnswers {
            check(mutex.isLocked && SyncConfigurationWrites.mutex.isLocked)
            roots
        }
        coEvery { repository.getById(any()) } coAnswers {
            check(mutex.isLocked)
            rows[firstArg<Long>()]
        }
        coEvery { repository.getByPathPrefix("album") } coAnswers {
            check(mutex.isLocked)
            rows.values.filter { it.relativePath.startsWith("album/") }
        }
        coEvery { port.removeLocalFiles(any(), RemovalIntent.LocalCopy) } coAnswers {
            check(mutex.isLocked && SyncConfigurationWrites.mutex.isLocked)
            DeleteOutcome.Removed
        }
        coEvery { repository.deleteMediaRecord(any()) } coAnswers {
            check(mutex.isLocked)
            rows.remove(firstArg<Long>())
        }
    }

    @Test
    fun undoBeforeCommitKeepsId() = runTest(dispatcher) {
        undo.performHardDelete(id, this, onError = { error("unexpected failure") })
        runCurrent()
        assertEquals(id, undo.getPendingHardDeleteId())

        assertEquals(UndoResult.Success, undo.undo(expectedId = id))
        assertEquals(UndoResult.NothingToUndo, undo.commitDeferredDelete(expectedId = id))

        verifyNoRemoval()
    }

    @Test
    fun commitRemovesLocalOnly() = runTest(dispatcher) {
        undo.performHardDelete(id, this, onError = { error("unexpected failure") })
        runCurrent()
        assertEquals(UndoResult.Success, undo.commitDeferredDelete(expectedId = id))

        coVerify(exactly = 1) { port.removeLocalFiles(id, RemovalIntent.LocalCopy); repository.deleteMediaRecord(id) }
        coVerify(exactly = 0) { port.removeLocalFiles(any(), RemovalIntent.BothEnds) }
    }

    @Test
    fun immediateRemovalKeepsProtectedDetachedAndUnknownRows() = runTest(dispatcher) {
        roots = listOf("/album/")
        assertRetained(fileOperations.deleteMediaById(id))

        roots = emptyList()
        rows[id] = row.copy(syncRelationId = 8L)
        assertRetained(fileOperations.deleteMediaById(id))

        rows[id] = row.copy(remoteModifiedTime = 0L)
        assertRetained(fileOperations.deleteMediaById(id))

        rows[id] = row
        coEvery { relations.getAllBasePaths() } throws IllegalStateException()
        assertRetained(fileOperations.deleteMediaById(id))
        verifyNoRemoval()
    }

    @Test
    fun undoRegistrationRefusesUnavailableOwnership() = runTest(dispatcher) {
        var blocked = 0
        coEvery { relations.getAllBasePaths() } throws IllegalStateException()
        undo.performHardDelete(id, this, onError = { blocked++ })
        runCurrent()

        assertEquals(1, blocked)
        assertNull(undo.getPendingHardDeleteId())
        verifyNoRemoval()
    }

    @Test
    fun deferredCommitKeepsFileAfterRelationRebind() = runTest(dispatcher) {
        undo.performHardDelete(id, this, onError = { error("unexpected failure") })
        runCurrent()

        rows[id] = row.copy(syncRelationId = 8L)
        val result = undo.commitDeferredDelete(id)
        assertTrue((result as UndoResult.Failed).error is RemovalScopeChanged)
        assertNull(undo.getPendingHardDeleteId())
        verifyNoRemoval()
    }

    @Test
    fun deferredCommitKeepsReplacementAtSameIdAndPath() = runTest(dispatcher) {
        undo.performHardDelete(id, this, onError = { error("unexpected failure") })
        runCurrent()

        rows[id] = row.copy(dateSynced = row.dateSynced + 1)
        val result = undo.commitDeferredDelete(id)
        assertTrue((result as UndoResult.Failed).error is RemovalScopeChanged)
        verifyNoRemoval()
    }

    @Test
    fun directoryRejectsEmptyRootAndEveryBaseOverlap() = runTest(dispatcher) {
        roots = listOf("/album/base/")
        for (path in listOf("", " ", "/", "///", ".", "../album", "album", "album/base", "album/base/child")) {
            assertTrue(runCatching { fileOperations.prepareFolderRemoval(path) }.exceptionOrNull() is RemovalScopeChanged)
        }
        coVerify(exactly = 0) { repository.getAll(); repository.getByPathPrefix(any()) }
        verifyNoRemoval()
    }

    @Test
    fun directoryWithNoRowsIsVerifiedNoOp() = runTest(dispatcher) {
        rows.clear()
        val snapshot = fileOperations.prepareFolderRemoval("album")
        assertEquals(0, snapshot.fileCount)
        assertEquals(FolderDeleteSummary(0), fileOperations.commitFolderRemoval(snapshot))
        verifyNoRemoval()
    }

    @Test
    fun directoryRejectsDetachedAndUnknownMembers() = runTest(dispatcher) {
        rows[id] = row.copy(remoteModifiedTime = 0L)
        assertTrue(runCatching { fileOperations.prepareFolderRemoval("album") }.exceptionOrNull() is RemovalScopeChanged)

        rows[id] = row
        val snapshot = fileOperations.prepareFolderRemoval("album")
        coEvery { repository.getById(id) } throws IllegalStateException()
        assertTrue(runCatching { fileOperations.commitFolderRemoval(snapshot) }.exceptionOrNull() is IllegalStateException)
        verifyNoRemoval()
    }

    @Test
    fun directoryCommitRechecksRootsAndEveryConfirmedRowBeforeDeleting() = runTest(dispatcher) {
        val other = file(13L, "album/sub/other.mp4")
        rows[other.id] = other
        val snapshot = fileOperations.prepareFolderRemoval("album")
        roots = listOf("album/sub")
        assertTrue(runCatching { fileOperations.commitFolderRemoval(snapshot) }.exceptionOrNull() is RemovalScopeChanged)
        roots = emptyList()
        rows[other.id] = other.copy(relativePath = "outside/other.mp4")
        assertTrue(runCatching { fileOperations.commitFolderRemoval(snapshot) }.exceptionOrNull() is RemovalScopeChanged)
        verifyNoRemoval()
    }

    @Test
    fun directoryCommitOnlyTouchesConfirmedIds() = runTest(dispatcher) {
        val snapshot = fileOperations.prepareFolderRemoval("album")
        assertEquals(1, snapshot.fileCount)
        val later = file(13L, "album/sub/later.mp4")
        rows[later.id] = later

        assertEquals(FolderDeleteSummary(success = 1), fileOperations.commitFolderRemoval(snapshot))
        coVerify(exactly = 1) { repository.getByPathPrefix("album") }
        coVerify(exactly = 1) { port.removeLocalFiles(id, RemovalIntent.LocalCopy); repository.deleteMediaRecord(id) }
        coVerify(exactly = 0) { port.removeLocalFiles(later.id, any()); repository.deleteMediaRecord(later.id) }
        assertEquals(later, rows[later.id])
    }

    @Test
    fun folderPreflightAllowsConfigurationWriteAndRechecksOwnership() = runTest(dispatcher) {
        val snapshot = fileOperations.prepareFolderRemoval("album")
        val readingRow = CompletableDeferred<Unit>()
        val resumeRead = CompletableDeferred<Unit>()
        coEvery { repository.getById(id) } coAnswers {
            readingRow.complete(Unit)
            resumeRead.await()
            row
        }

        val result = async { runCatching { fileOperations.commitFolderRemoval(snapshot) } }
        readingRow.await()
        withTimeout(1_000) {
            SyncConfigurationWrites.write { roots = listOf("album") }
        }
        resumeRead.complete(Unit)

        assertTrue(result.await().exceptionOrNull() is RemovalScopeChanged)
        verifyNoRemoval()
    }

    @Test
    fun folderCommitRechecksEachTargetImmediatelyBeforeItsFileOperation() = runTest(dispatcher) {
        val other = file(13L, "album/other.mp4")
        rows[other.id] = other
        val snapshot = fileOperations.prepareFolderRemoval("album")
        coEvery { port.removeLocalFiles(id, RemovalIntent.LocalCopy) } answers {
            rows[other.id] = other.copy(dateSynced = other.dateSynced + 1)
            DeleteOutcome.Removed
        }

        assertTrue(runCatching { fileOperations.commitFolderRemoval(snapshot) }.exceptionOrNull() is RemovalScopeChanged)
        coVerify(exactly = 1) { repository.deleteMediaRecord(id) }
        coVerify(exactly = 0) { port.removeLocalFiles(other.id, any()); repository.deleteMediaRecord(other.id) }
    }

    @Test
    fun cancellationDuringOwnershipReadPropagates() = runTest(dispatcher) {
        val cancel = CancellationException()
        coEvery { relations.getAllBasePaths() } throws cancel
        val fileError = runCatching { fileOperations.deleteMediaById(id) }.exceptionOrNull()
        val folderError = runCatching { fileOperations.prepareFolderRemoval("album") }.exceptionOrNull()
        for (error in listOf(fileError, folderError)) {
            assertTrue(error is CancellationException)
            // kotlinx.coroutines can copy an exception while recovering its async stack trace.
            assertTrue(error === cancel || error?.cause === cancel)
        }
        verifyNoRemoval()
    }

    private fun assertRetained(result: DeleteMediaResult) {
        assertTrue((result as DeleteMediaResult.Failed).error is RemovalScopeChanged)
    }

    private fun verifyNoRemoval() {
        coVerify(exactly = 0) { port.removeLocalFiles(any(), any()); repository.deleteMediaRecord(any()) }
    }

    private fun file(id: Long, path: String) = VideoItemEntity(
        id = id, relativePath = path, fileName = path.substringAfterLast('/'), fileSize = 1,
    )
}
