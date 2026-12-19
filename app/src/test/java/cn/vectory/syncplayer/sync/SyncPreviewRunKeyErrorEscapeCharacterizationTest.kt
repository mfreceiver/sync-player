package cn.vectory.syncplayer.sync

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncActionType
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.data.model.SyncProgress
import cn.vectory.syncplayer.data.model.SyncRelation
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Q1 对照：页面按 key 等回执（`SyncPreviewViewModel.observeRunReceipt`，SyncPreviewViewModel.kt:777）。
 *
 * 引擎在 RunKey 执行体逃出 `Error` 之后补发的是这个 key 的复核回执（`docs/specs/sync.md`
 * 「收尾断开规则」），页面靠它离开「同步中」并进入 ReviewRequired；其余信号都不算数。本类用替身
 * 引擎固定这几条页面规则：
 *  - 同关系的终态进度、同关系旧 nonce 的回执都不把页面带出「同步中」；
 *  - 真正在等回执时，重新扫描与再次同步都没有入口；
 *  - 取消只把状态换成 Cancelling 并发出一次停止请求，重复点击不增加次数；本 key 的复核回执
 *    到了之后是 ReviewRequired（不是 Finished，也不算同步中）。
 *
 * `activeRunKey` 是私有字段，经 `cancelSync` 传给 `SyncService.stop` 的实参来观察。
 * 装配沿用 [SyncPreviewViewModelStaleTerminalTest]。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncPreviewRunKeyErrorEscapeCharacterizationTest {

    private companion object {
        const val ONE_DAY_MS = 24 * 60 * 60 * 1000L
    }

    private val syncEngine = mockk<SyncEngine>(relaxed = true)
    private val syncRelationRepository = mockk<SyncRelationRepository>(relaxed = true)
    private val context = mockk<Context>(relaxed = true)
    private lateinit var progress: MutableStateFlow<SyncProgress>
    private val receipts = MutableStateFlow<Map<Long, SyncRunReceipt>>(emptyMap())
    private val startedKeys = mutableListOf<RunKey>()
    private val stopRequests = mutableListOf<RunKey>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        // 同 SyncPreviewViewModelStaleTerminalTest：伴生对象打桩，真实体会打到 relaxed Context。
        mockkObject(SyncService.Companion)
        every { SyncService.start(any(), any()) } answers { startedKeys.add(secondArg()) }
        every { SyncService.stop(any(), any()) } answers { stopRequests.add(secondArg()) }
        every { syncEngine.runReceipts } returns receipts
        every { syncEngine.activeRunKey(any()) } returns null
        coEvery { syncRelationRepository.getById(1L) } returns SyncRelation(
            id = 1L, name = "r", syncSourceId = 10L, remotePath = "/remote", localBasePath = "videos"
        )
        coEvery { syncEngine.dryRunReview(1L) } returns DryRunResult(
            toDownload = listOf(
                SyncAction(type = SyncActionType.DOWNLOAD, relativePath = "videos/a.enc", fileSize = 10L),
            ),
            toDelete = emptyList(),
        )
    }

    @After
    fun tearDown() {
        unmockkObject(SyncService.Companion)
        Dispatchers.resetMain()
    }

    private fun createVm(): SyncPreviewViewModel {
        progress = MutableStateFlow(SyncProgress())
        every { syncEngine.progress } returns progress
        return SyncPreviewViewModel(
            syncEngine = syncEngine,
            syncRelationRepository = syncRelationRepository,
            context = context,
            savedStateHandle = SavedStateHandle(
                mapOf("relationId" to 1L, "initialTab" to "download"),
            ),
        )
    }

    /** 页面发起一次同步；引擎侧此后不发这个 key 的回执，直到测试自己放入。 */
    private fun startAndAwaitReceipt(): Pair<SyncPreviewViewModel, RunKey> {
        val vm = createVm()
        vm.loadPreview()
        assertTrue(vm.toDownload.value.isNotEmpty())
        vm.startSync()
        assertTrue(vm.state.value is SyncPreviewState.Running)
        return vm to checkNotNull(startedKeys.single())
    }

    /** 引擎出口边界补发的复核回执：沿用本轮计数、要求人工复核。 */
    private fun deliverReviewReceipt(key: RunKey) {
        receipts.value = mapOf(
            1L to SyncRunReceipt(key, RunCounts(failed = 1), SyncRunOutcome.FAILED, reviewRequired = true)
        )
    }

    @Test
    fun `a terminal progress or an older receipt for the relation does not bring the page out of Running`() =
        runTest {
            val (vm, key) = startAndAwaitReceipt()

            progress.value = SyncProgress(isRunning = false, phase = SyncPhase.FAILED, relationId = 1L)
            runCurrent()
            assertTrue(vm.state.value.toString(), vm.state.value is SyncPreviewState.Running)
            assertTrue(vm.isSyncing.value)

            progress.value = SyncProgress(isRunning = false, phase = SyncPhase.COMPLETED, relationId = 1L)
            runCurrent()
            assertTrue(vm.state.value.toString(), vm.state.value is SyncPreviewState.Running)
            assertTrue(vm.isSyncing.value)
            assertFalse(vm.isFinished.value)

            // 同关系、别的 nonce 的回执：上一轮的，不是这个 key 的。
            receipts.value = mapOf(
                1L to SyncRunReceipt(
                    key.copy(nonce = java.util.UUID.fromString("00000000-0000-0000-0000-000000000001")),
                    RunCounts(failed = 1),
                    SyncRunOutcome.FAILED,
                    reviewRequired = true,
                )
            )
            runCurrent()
            assertTrue(vm.state.value.toString(), vm.state.value is SyncPreviewState.Running)
            assertTrue(vm.isSyncing.value)
            assertFalse(vm.isFinished.value)
            assertNull(vm.error.value)
            // 私有字段 activeRunKey 仍是该 key：取消入口把它原样交给 SyncService.stop。
            vm.cancelSync()
            assertEquals(listOf(key), stopRequests)
        }

    @Test
    fun `neither a rescan nor a second start is possible while the page waits for its receipt`() = runTest {
        val (vm, _) = startAndAwaitReceipt()
        val before = vm.state.value

        vm.loadPreview()
        vm.startSync()

        assertEquals(before, vm.state.value)
        coVerify(exactly = 1) { syncEngine.dryRunReview(1L) }
        assertEquals(1, startedKeys.size)
    }

    @Test
    fun `cancel swaps the page to Cancelling once and the review receipt brings it to ReviewRequired`() =
        runTest {
            val (vm, key) = startAndAwaitReceipt()

            vm.cancelSync()
            assertTrue(vm.state.value.toString(), vm.state.value is SyncPreviewState.Cancelling)
            assertTrue(vm.isSyncing.value)
            assertEquals(listOf(key), stopRequests)

            advanceTimeBy(ONE_DAY_MS)
            runCurrent()
            // 回执还没到：取消只是换了个等待姿势。
            assertTrue(vm.state.value.toString(), vm.state.value is SyncPreviewState.Cancelling)
            assertTrue(vm.isSyncing.value)
            assertFalse(vm.isFinished.value)
            assertNull(vm.error.value)
            // Cancelling 上的重复点击无效：停止请求只发出一次。
            vm.cancelSync()
            assertEquals(listOf(key), stopRequests)

            deliverReviewReceipt(key)
            runCurrent()

            assertTrue(vm.state.value.toString(), vm.state.value is SyncPreviewState.ReviewRequired)
            assertFalse(vm.isSyncing.value)
            assertFalse("复核不是运行终态", vm.isFinished.value)
            assertNull(vm.error.value)
        }
}
