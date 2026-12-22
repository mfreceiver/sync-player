package cn.vectory.syncplayer.browser

import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FileBatchViewModelTest {
    @Test fun newSelectionAfterLeavingPageCanSubmit() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val ops = mockk<FileOperationsUseCase>()
        coEvery { ops.setBatchStar(any(), 3) } returns BatchFileResult(setOf(1L), emptySet())
        val vm = FileBatchViewModel(ops, mockk())
        vm.execute(setOf(1L), FileBatchAction.Rate(3))
        advanceUntilIdle()
        vm.execute(setOf(2L), FileBatchAction.Rate(3))
        advanceUntilIdle()
        coVerify(exactly = 1) { ops.setBatchStar(setOf(2L), 3) }
    }

    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun duplicateRequestsAreIgnoredAndPartialFailureIsRetained() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val ops = mockk<FileOperationsUseCase>()
        val relations = mockk<SyncRelationRepository>()
        coEvery { ops.setBatchStar(setOf(1L, 2L), 3) } returns BatchFileResult(setOf(1L), setOf(2L))
        val vm = FileBatchViewModel(ops, relations)
        vm.execute(setOf(1L, 2L), FileBatchAction.Rate(3))
        vm.execute(setOf(1L, 2L), FileBatchAction.Rate(3))
        assertTrue(vm.state.value.busy)
        advanceUntilIdle()
        coVerify(exactly = 1) { ops.setBatchStar(setOf(1L, 2L), 3) }
        assertEquals(FileBatchOutcome(setOf(1L), setOf(2L)), vm.state.value.outcome)
        assertFalse(vm.state.value.busy)
    }

    @Test fun relationReadFailureReportsEveryTargetAndDoesNotChangeTrash() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val ops = mockk<FileOperationsUseCase>()
        val relations = mockk<SyncRelationRepository>()
        coEvery { relations.getAllWithSource() } throws IllegalStateException()
        val vm = FileBatchViewModel(ops, relations)
        vm.execute(setOf(1L, 2L), FileBatchAction.Trash)
        advanceUntilIdle()
        assertEquals(FileBatchOutcome(emptySet(), setOf(1L, 2L)), vm.state.value.outcome)
        coVerify(exactly = 0) { ops.setBatchTrashed(any(), any(), any()) }
    }
}
