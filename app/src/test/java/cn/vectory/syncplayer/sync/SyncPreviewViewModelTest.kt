package cn.vectory.syncplayer.sync

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import cn.vectory.syncplayer.debug.DebugLogger
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import kotlinx.coroutines.cancel
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncActionType
import cn.vectory.syncplayer.data.model.SyncOutcome
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.data.model.SyncProgress
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * D1/D3 — 同步预览终态语义与运行归属（ora-2 状态机）。
 *
 * 互斥单状态 [SyncPreviewState]；成功/部分失败/失败/取消不再共享「已完成」标志；
 * 计划单次消费，Submitting 任何失败一律进 Finished 绝不回 Ready；恢复一律重新扫描；
 * 进度高频数据只走独立 progress 流；运行归属诚实化（其它 relation 占用引擎时拒绝
 * 提交；stop 仅在 progress 显示本 relation 运行时发送）；非终态的运行停止归 FAILED
 * 中断兜底；init 按 relationId 重连运行中任务。
 *
 * 兼容注：StaleTerminalTest（域外）锁定的旧投影 isSyncing/syncComplete/toDelete
 * 保留为派生只读属性，语义由状态机推导，不再是独立可写标志。
 *
 * D3 修复记录：
 *  - SyncService companion 无 @JvmStatic，须 mock [SyncService.Companion] 并对称 unmock；
 *  - createVm 的 initialTab 按用例显式设定（下载用例 dryRun / 删除用例 dryRunDelete）；
 *  - F02 withArg 内断言（原实现只计算丢弃 Boolean）；
 *  - 重复 cancel 真调两次断言 stop 恰一次；
 *  - CompletableDeferred + StandardTestDispatcher 覆盖真实交错（晚回扫描/挂起提交）。
 *
 * D4 修复记录：
 *  - 启动窗口停止意图：cancel 时 progress 仍 IDLE → 记录意图不发 stop，
 *    progress 首次发布本 relation 运行时观察器补发恰一次；
 *  - 确认门统一：startSync/startDelete 与 requestExecute 完全一致（含删除项
 *    一律过确认门，纯下载直通），不再存在测试专用豁免；
 *  - 空扫描第二挂起点：updateLastSync 返回后重校验，非合作晚回不得覆盖新状态；
 *  - 协作取消晚回测试如实改名（cooperative cancel），新增非合作晚回用例。
 *
 * 断言枚举/次数/状态形状 —— 绝不断言用户文案。
 *
 * deliberate: this suite reads the production @Deprecated syncComplete shape (see its KDoc in SyncPreviewViewModel).
 */
@Suppress("DEPRECATION")
@OptIn(ExperimentalCoroutinesApi::class)
class SyncPreviewViewModelTest {

    private val syncEngine = mockk<SyncEngine>(relaxed = true)
    private val syncRelationRepository = mockk<SyncRelationRepository>(relaxed = true)
    private val context = mockk<Context>(relaxed = true)
    private lateinit var progress: MutableStateFlow<SyncProgress>
    private val receipts = MutableStateFlow<Map<Long, SyncRunReceipt>>(emptyMap())
    private var startedKey: RunKey? = null

    private fun finishRun(
        outcome: SyncRunOutcome,
        counts: RunCounts = RunCounts(),
        key: RunKey = checkNotNull(startedKey),
    ) {
        receipts.value = mapOf(key.relationId to SyncRunReceipt(key, counts, outcome))
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        // SyncService companion 无 @JvmStatic：须按单例对象 mock（mockkStatic 拦截不到，
        // 会真实执行方法体并对 relaxed Context 调 startForegroundService 抛 AbstractMethodError）。
        every { syncEngine.storageOperationMutex } returns Mutex()
        mockkObject(SyncService.Companion)
        every { SyncService.start(any(), any()) } answers { startedKey = secondArg<RunKey>() }
        every { syncEngine.runReceipts } returns receipts
        every { syncEngine.activeRunKey(any()) } returns null
        every { syncEngine.activeRunIsDeleteOnly(any()) } returns false
        every { SyncService.stop(any(), any()) } returns Unit
        coEvery { syncRelationRepository.getById(1L) } returns cn.vectory.syncplayer.data.model.SyncRelation(
            id = 1L, name = "r", syncSourceId = 10L, remotePath = "/remote", localBasePath = "videos"
        )
    }

    @After
    fun tearDown() {
        // 与 setUp 对称 unmock，避免对象 mock 泄漏到其它测试类。
        unmockkObject(SyncService.Companion)
        Dispatchers.resetMain()
    }

    private fun createVm(
        initialTab: String = "download",
        initial: SyncProgress = SyncProgress(isRunning = false),
        savedState: SavedStateHandle = SavedStateHandle(mapOf("relationId" to 1L, "initialTab" to initialTab)),
    ): SyncPreviewViewModel {
        progress = MutableStateFlow(initial)
        every { syncEngine.progress } returns progress
        return SyncPreviewViewModel(
            syncEngine = syncEngine,
            syncRelationRepository = syncRelationRepository,
            context = context,
            savedStateHandle = savedState,
        )
    }

    @Test
    fun `summary derives counts sizes and deletion scope from the ready plan`() {
        coEvery { syncEngine.dryRunReview(1L) } returns DryRunResult(
            toDownload = listOf(downloadAction(), downloadAction("second")),
            toDelete = listOf(deleteAction().copy(type = SyncActionType.DELETE_LOCAL)),
            toDeleteBoth = listOf(deleteAction()),
        )
        val vm = createVm()

        vm.loadPreview()
        val download = vm.state.value as SyncPreviewState.Ready
        assertEquals(PlanSummary(SyncMode.DOWNLOAD, 2, 200L, 1, 10L), download.summary)
        assertNull(vm.requestExecute())
        assertTrue(download.planId != vm.pendingExecuteConfirm.value)
        assertEquals((vm.state.value as SyncPreviewState.Ready).planId, vm.pendingExecuteConfirm.value)

        vm.setSyncMode(SyncMode.DELETE)
        vm.loadPreview()
        val delete = vm.state.value as SyncPreviewState.Ready
        assertEquals(PlanSummary(SyncMode.DELETE, 0, 0L, 1, 10L), delete.summary)
        assertNull(vm.pendingExecuteConfirm.value)
        assertNull(vm.requestExecute())
        assertEquals(SyncMode.DELETE, vm.confirmExecute())
    }

    @Test
    fun `batch selection updates counts and sizes and all selected with deletions rescans`() = runTest {
        val downloads = listOf(downloadAction(), downloadAction("large").copy(fileSize = 300L))
        val localCopy = deleteAction().copy(type = SyncActionType.DELETE_LOCAL)
        coEvery { syncEngine.dryRunReview(1L) } returns DryRunResult(downloads, listOf(localCopy))
        val vm = createVm()
        vm.loadPreview()
        val original = vm.state.value as SyncPreviewState.Ready

        vm.setActionSelected(original.planId, downloads.last().selectionKey, false)
        vm.setActionSelected(original.planId, localCopy.selectionKey, false)
        assertEquals(PlanSummary(SyncMode.DOWNLOAD, 1, 100L, 0, 0L, retainedCount = 2), (vm.state.value as SyncPreviewState.Ready).summary)
        assertEquals(setOf(downloads.last().selectionKey, localCopy.selectionKey), vm.excludedActions.value)
        assertEquals(downloads, vm.toDownload.value)
        assertEquals(listOf(localCopy), vm.toDelete.value)

        vm.setAllActionsSelected(original.planId, false)
        assertTrue((vm.state.value as SyncPreviewState.Ready).summary.isEmpty)
        assertNull(vm.requestExecute())
        coVerify(exactly = 0) { syncEngine.setPendingTask(any()) }

        vm.setAllActionsSelected(original.planId, true)
        assertEquals(original, vm.state.value)
        assertEquals(PlanSummary(SyncMode.DOWNLOAD, 2, 400L, 1, 10L), original.summary)
        vm.requestExecute()
        assertTrue(original.planId != vm.pendingExecuteConfirm.value)
        assertEquals(SyncMode.DOWNLOAD, vm.confirmExecute())
        coVerify(exactly = 2) { syncEngine.dryRunReview(1L) }
        coVerify(exactly = 1) {
            syncEngine.setPendingTask(match { it.toDownload == downloads && it.toDelete == listOf(localCopy) })
        }
    }

    @Test
    fun `partial download carries only unchanged selected versions`() = runTest {
        val retained = downloadAction()
        val excluded = downloadAction("excluded")
        val gone = downloadAction("gone")
        val changed = downloadAction("changed")
        val localCopy = deleteAction().copy(type = SyncActionType.DELETE_LOCAL)
        val fresh = retained.copy()
        coEvery { syncEngine.dryRunReview(1L) } returnsMany listOf(
            DryRunResult(listOf(retained, excluded, gone, changed), listOf(localCopy)),
            DryRunResult(listOf(fresh, excluded, changed.copy(fileSize = 525), downloadAction("new")), listOf(localCopy)),
        )

        val vm = createVm()
        vm.loadPreview()
        val oldId = (vm.state.value as SyncPreviewState.Ready).planId
        vm.setActionSelected(oldId, excluded.selectionKey, false)
        vm.setActionSelected(oldId, localCopy.selectionKey, false)

        assertNull(vm.requestExecute())
        val ready = vm.state.value as SyncPreviewState.Ready
        assertTrue(ready.planId != oldId)
        assertEquals(ready.planId, vm.pendingExecuteConfirm.value)
        assertEquals(1, ready.summary.downloadCount)
        assertEquals(4, ready.summary.retainedCount)
        assertEquals(PlanDiff(1, 1, 1, 1), ready.summary.diff)
        assertEquals(setOf(changed.selectionKey), vm.changedActions.value)
        assertNull(vm.confirmExecute(oldId))
        coVerify(exactly = 0) { syncEngine.setPendingTask(any()) }

        assertEquals(SyncMode.DOWNLOAD, vm.confirmExecute(ready.planId))
        coVerify(exactly = 2) { syncEngine.dryRunReview(1L) }
        coVerify(exactly = 1) {
            syncEngine.setPendingTask(match { it.toDownload == listOf(fresh) && it.toDelete.isEmpty() })
        }
    }

    @Test
    fun `partial permanent deletion revalidates and executes just the checked deletion`() = runTest {
        val checked = deleteAction()
        val unchecked = deleteAction("unchecked")
        val fresh = checked.copy()
        coEvery { syncEngine.dryRunReview(1L) } returnsMany listOf(
            DryRunResult(emptyList(), emptyList(), toDeleteBoth = listOf(checked, unchecked)),
            DryRunResult(emptyList(), emptyList(), toDeleteBoth = listOf(fresh, unchecked, deleteAction("new"))),
        )
        val vm = createVm(initialTab = "delete")
        vm.loadPreview()
        val old = vm.state.value as SyncPreviewState.Ready
        vm.setActionSelected(old.planId, unchecked.selectionKey, false)
        assertEquals(1, (vm.state.value as SyncPreviewState.Ready).summary.deleteCount)
        vm.requestExecute()

        val ready = vm.state.value as SyncPreviewState.Ready
        assertTrue(ready.planId != old.planId)
        assertEquals(1, ready.summary.deleteCount)
        assertEquals(2, ready.summary.retainedCount)
        assertEquals(ready.planId, vm.pendingExecuteConfirm.value)
        coVerify(exactly = 0) { syncEngine.setPendingTask(any()) }

        assertEquals(SyncMode.DELETE, vm.confirmExecute(ready.planId))
        coVerify(exactly = 2) { syncEngine.dryRunReview(1L) }
        coVerify(exactly = 1) {
            syncEngine.setPendingTask(match {
                it.toDownload.isEmpty() && it.toDelete.isEmpty() && it.toDeleteBoth.single() === fresh
            })
        }
        io.mockk.verify(exactly = 1) { SyncService.start(any(), any()) }
    }

    @Test
    fun `revalidation with only unselected actions shows empty and submits nothing`() = runTest {
        val unchecked = downloadAction("unchecked")
        coEvery { syncEngine.dryRunReview(1L) } returnsMany listOf(
            DryRunResult(listOf(downloadAction(), unchecked), emptyList()),
            DryRunResult(listOf(unchecked, downloadAction("new")), emptyList()),
        )
        val vm = createVm()
        vm.loadPreview()
        vm.setActionSelected((vm.state.value as SyncPreviewState.Ready).planId, unchecked.selectionKey, false)
        vm.requestExecute()

        assertEquals(SyncPreviewState.NoExecutableActions, vm.state.value)
        assertNull(vm.pendingExecuteConfirm.value)
        assertNull(vm.confirmExecute())
        coVerify(exactly = 2) { syncEngine.dryRunReview(1L) }
        coVerify(exactly = 0) { syncEngine.setPendingTask(any()) }
        coVerify(exactly = 0) { syncRelationRepository.updateLastSync(any(), any()) }
    }

    @Test
    fun `revalidation failure clears selection and next scan starts fully checked`() = runTest {
        val unchecked = downloadAction("unchecked")
        val success = DryRunResult(listOf(downloadAction(), unchecked), emptyList())
        coEvery { syncEngine.dryRunReview(1L) } returnsMany listOf(
            success,
            DryRunResult(emptyList(), emptyList(), SyncException(SyncErrorCode.PATH_NOT_FOUND, SyncOperation.SCAN)),
            success,
        )
        val vm = createVm()
        vm.loadPreview()
        vm.setActionSelected((vm.state.value as SyncPreviewState.Ready).planId, unchecked.selectionKey, false)
        vm.requestExecute()

        assertEquals(
            SyncPreviewState.ScanFailed(SyncPreviewState.Issue(SyncPreviewIssue.PATH, SyncErrorCode.PATH_NOT_FOUND)),
            vm.state.value,
        )
        assertTrue(vm.excludedActions.value.isEmpty())
        assertNull(vm.pendingExecuteConfirm.value)
        assertNull(vm.confirmExecute())
        coVerify(exactly = 0) { syncEngine.setPendingTask(any()) }

        vm.loadPreview()
        assertEquals(2, (vm.state.value as SyncPreviewState.Ready).summary.downloadCount)
        assertTrue(vm.excludedActions.value.isEmpty())
    }

    @Test
    fun `saved selection restores after recreation and manual rescan resets it`() = runTest {
        val checked = deleteAction()
        val unchecked = deleteAction("unchecked")
        val added = deleteAction("new")
        val saved = SavedStateHandle(mapOf("relationId" to 1L))
        coEvery { syncEngine.dryRunReview(1L) } returnsMany listOf(
            DryRunResult(emptyList(), emptyList(), toDeleteBoth = listOf(checked, unchecked)),
            DryRunResult(emptyList(), emptyList(), toDeleteBoth = listOf(checked, unchecked, added)),
        )
        val vm = createVm(savedState = saved)
        vm.setSyncMode(SyncMode.DELETE)
        vm.loadPreview()
        vm.setActionSelected((vm.state.value as SyncPreviewState.Ready).planId, unchecked.selectionKey, false)

        val restored = createVm(savedState = SavedStateHandle(saved.keys().associateWith { saved.get<Any>(it) }))
        val ready = restored.state.value as SyncPreviewState.Ready
        assertEquals(SyncMode.DELETE, restored.syncMode.value)
        assertEquals(PlanSummary(SyncMode.DELETE, 0, 0L, 1, 10L, retainedCount = 2), ready.summary)
        assertEquals(setOf(unchecked.selectionKey, added.selectionKey), restored.excludedActions.value)
        assertNull(restored.pendingExecuteConfirm.value)

        restored.loadPreview()
        assertEquals(3, (restored.state.value as SyncPreviewState.Ready).summary.deleteCount)
        assertTrue(restored.excludedActions.value.isEmpty())
        coVerify(exactly = 3) { syncEngine.dryRunReview(1L) }
        coVerify(exactly = 0) { syncEngine.setPendingTask(any()) }
    }

    @Test
    fun `cancel during revalidation clears saved selection`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val checked = downloadAction("checked")
        val unchecked = downloadAction("unchecked")
        val dryRunGate = CompletableDeferred<Unit>()
        var calls = 0
        coEvery { syncEngine.dryRunReview(1L) } coAnswers {
            calls++
            if (calls == 1) DryRunResult(listOf(checked, unchecked), emptyList())
            else {
                dryRunGate.await()
                DryRunResult(listOf(checked, unchecked), emptyList())
            }
        }
        val saved = SavedStateHandle(mapOf("relationId" to 1L, "initialTab" to "download"))
        val vm = createVm(savedState = saved)
        vm.loadPreview()
        advanceUntilIdle()
        val firstId = (vm.state.value as SyncPreviewState.Ready).planId
        vm.setActionSelected(firstId, unchecked.selectionKey, false)

        vm.requestExecute()
        runCurrent()
        assertTrue(vm.state.value is SyncPreviewState.Scanning)

        vm.cancelSync()
        assertEquals(SyncPreviewState.Idle, vm.state.value)
        assertNull(saved.get<Boolean>("previewReady"))
        assertNull(saved.get<ArrayList<String>>("previewSelection"))
        dryRunGate.complete(Unit)
        advanceUntilIdle()

        val recreated = createVm(savedState = SavedStateHandle(saved.keys().associateWith { saved.get<Any>(it) }))
        advanceUntilIdle()
        assertEquals(SyncPreviewState.Idle, recreated.state.value)
        coVerify(exactly = 2) { syncEngine.dryRunReview(1L) }
    }

    @Test
    fun `revalidated plan still requires confirmation after select all`() = runTest {
        val one = downloadAction("one")
        val two = downloadAction("two")
        coEvery { syncEngine.dryRunReview(1L) } returnsMany listOf(
            DryRunResult(listOf(one, two), emptyList()),
            DryRunResult(listOf(one, two), emptyList()),
        )
        val vm = createVm()
        vm.loadPreview()
        val firstId = (vm.state.value as SyncPreviewState.Ready).planId
        vm.setActionSelected(firstId, two.selectionKey, false)

        assertNull(vm.requestExecute())
        val ready = vm.state.value as SyncPreviewState.Ready
        assertEquals(ready.planId, vm.pendingExecuteConfirm.value)

        vm.setAllActionsSelected(ready.planId, true)
        assertTrue(vm.excludedActions.value.isEmpty())
        assertNull(vm.pendingExecuteConfirm.value)

        assertNull(vm.requestExecute())
        assertTrue(ready.planId != vm.pendingExecuteConfirm.value)
        assertNull(vm.confirmExecute(ready.planId))
        coVerify(exactly = 0) { syncEngine.setPendingTask(any()) }

        assertEquals(SyncMode.DOWNLOAD, vm.confirmExecute())
        assertNull(vm.confirmExecute())
        coVerify(exactly = 1) { syncEngine.setPendingTask(any()) }
    }

    @Test
    fun `large partial selection respects saved state budget`() = runTest {
        val prefix = "d".repeat(200)
        val actions = (1..201).map { i -> downloadAction("$prefix/$i.enc") }
        coEvery { syncEngine.dryRunReview(1L) } returns DryRunResult(actions, emptyList())
        val saved = SavedStateHandle(mapOf("relationId" to 1L, "initialTab" to "download"))
        val vm = createVm(savedState = saved)

        vm.loadPreview()
        val planId = (vm.state.value as SyncPreviewState.Ready).planId
        vm.setActionSelected(planId, actions.last().selectionKey, false)

        val ready = vm.state.value as SyncPreviewState.Ready
        assertEquals(200, ready.summary.downloadCount)
        assertNull(saved.get<Boolean>("previewReady"))
        assertNull(saved.get<ArrayList<String>>("previewSelection"))

        val recreated = createVm(savedState = SavedStateHandle(saved.keys().associateWith { saved.get<Any>(it) }))
        assertEquals(SyncPreviewState.Idle, recreated.state.value)
        coVerify(exactly = 1) { syncEngine.dryRunReview(1L) }
    }

    @Test
    fun `finished download exposes its persisted storage error code`() {
        coEvery { syncEngine.dryRunReview(1L) } returns DryRunResult(
            toDownload = listOf(downloadAction()), toDelete = emptyList()
        )
        val vm = createVm()
        vm.loadPreview()
        assertEquals(SyncMode.DOWNLOAD, vm.requestExecute())
        val relation = cn.vectory.syncplayer.data.model.SyncRelation(
            id = 1L, name = "r", syncSourceId = 10L, remotePath = "/remote", localBasePath = "videos",
            lastSyncTime = System.currentTimeMillis(),
            lastSyncOutcome = SyncOutcome(
                SyncOutcome.Status.FAILED, errorCode = SyncErrorCode.INSUFFICIENT_SPACE.name
            ),
        )
        coEvery { syncRelationRepository.getById(1L) } returns relation

        finishRun(SyncRunOutcome.FAILED, RunCounts(code = SyncErrorCode.INSUFFICIENT_SPACE))

        val finished = vm.state.value as SyncPreviewState.Finished
        assertEquals(SyncRunOutcome.FAILED, finished.result.outcome)
        assertEquals(SyncErrorCode.INSUFFICIENT_SPACE, finished.result.errorCode)
    }

    private fun deleteAction(path: String = "a/video.enc") =
        SyncAction(type = SyncActionType.DELETE_BOTH, relativePath = path, fileSize = 10L)

    private fun downloadAction(path: String = "a/new.enc") =
        SyncAction(type = SyncActionType.DOWNLOAD, relativePath = path, fileSize = 100L)

    /** 删除模式（initialTab="delete"）下加载一个含删除项的预览（Ready）。 */
    private fun loadedDeleteVm(): SyncPreviewViewModel {
        coEvery { syncEngine.dryRunReview(1L) } returns
            DryRunResult(emptyList(), emptyList(), toDeleteBoth = listOf(deleteAction()))
        val vm = createVm(initialTab = "delete")
        vm.loadPreview()
        return vm
    }

    /** 加载一个纯下载计划（无删除项，直通执行）的 Ready。 */
    private fun loadedDownloadVm(): SyncPreviewViewModel {
        coEvery { syncEngine.dryRunReview(1L) } returns DryRunResult(
            toDownload = listOf(downloadAction()), toDelete = emptyList()
        )
        val vm = createVm()
        vm.loadPreview()
        return vm
    }

    // =====================================================================
    // F-2-2 regression lock（保留）：取消执行中的删除不得变成用户可见错误。
    // =====================================================================

    @Test
    fun `cancelSync during delete run does not set error state`() = runTest {
        coEvery { syncEngine.dryRunReview(1L) } returns
            DryRunResult(emptyList(), emptyList(), toDeleteBoth = listOf(deleteAction()))

        val vm = createVm(initialTab = "delete")
        vm.loadPreview()
        assertTrue("preview should hold one delete action", vm.toDelete.value.isNotEmpty())

        vm.requestExecute() // 含删除项：先设确认门
        vm.confirmExecute()
        val key = checkNotNull(startedKey)
        assertTrue("isDeleting should be true while running", vm.isDeleting.value)
        vm.cancelSync()
        assertTrue("cancel enters Cancelling", vm.state.value is SyncPreviewState.Cancelling)
        io.mockk.verify(exactly = 1) { SyncService.stop(any(), key) }

        finishRun(SyncRunOutcome.CANCELLED, key = key)
        advanceUntilIdle()

        assertFalse("isDeleting should be reset", vm.isDeleting.value)
        assertNull("cancellation must not surface as error state", vm.error.value)
        assertTrue(
            "cancelled delete run ends in CANCELLED outcome, not success",
            (vm.state.value as SyncPreviewState.Finished).result.outcome == SyncRunOutcome.CANCELLED
        )
    }

    // =====================================================================
    // F02 — 预览语义（保留）：无动作才写 SUCCESS；有动作不覆盖；失败绝不写成功。
    // D3：withArg 内必须显式断言（只计算丢弃 Boolean 等于没有校验）。
    // =====================================================================

    @Test
    fun `preview scan with no actions records SUCCESS outcome`() = runTest {
        coEvery { syncEngine.dryRunReview(1L) } returns DryRunResult(emptyList(), emptyList())
        val vm = createVm(initialTab = "delete")

        vm.loadPreview()
        advanceUntilIdle()

        assertTrue("empty successful scan is NoChanges", vm.state.value is SyncPreviewState.NoChanges)
        coVerify(exactly = 1) {
            syncRelationRepository.updateLastSync(1L, withArg {
                assertEquals(SyncOutcome.Status.SUCCESS, it.status)
            })
        }
    }

    @Test
    fun `preview with pending delete actions does not overwrite last outcome`() = runTest {
        coEvery { syncEngine.dryRunReview(1L) } returns
            DryRunResult(emptyList(), emptyList(), toDeleteBoth = listOf(deleteAction()))
        val vm = createVm(initialTab = "delete")

        vm.loadPreview()
        advanceUntilIdle()

        assertTrue(vm.state.value is SyncPreviewState.Ready)
        coVerify(exactly = 0) { syncRelationRepository.updateLastSync(any(), any()) }
    }

    @Test
    fun `download mode empty projection with pending DELETE_BOTH does not write SUCCESS`() = runTest {
        coEvery { syncEngine.dryRunReview(1L) } returns
            DryRunResult(emptyList(), emptyList(), toDeleteBoth = listOf(deleteAction()))
        val vm = createVm(initialTab = "download")

        vm.loadPreview()
        advanceUntilIdle()

        assertTrue(vm.state.value is SyncPreviewState.NoChanges)
        coVerify(exactly = 0) { syncRelationRepository.updateLastSync(any(), any()) }
    }

    @Test
    fun `delete mode empty projection with pending mirror actions does not write SUCCESS`() = runTest {
        coEvery { syncEngine.dryRunReview(1L) } returns
            DryRunResult(listOf(downloadAction()), emptyList(), toDeleteBoth = emptyList())
        val vm = createVm(initialTab = "delete")

        vm.loadPreview()
        advanceUntilIdle()

        assertTrue(vm.state.value is SyncPreviewState.NoChanges)
        coVerify(exactly = 0) { syncRelationRepository.updateLastSync(any(), any()) }
    }

    @Test
    fun `download mode preview with all three groups empty records SUCCESS outcome`() = runTest {
        coEvery { syncEngine.dryRunReview(1L) } returns
            DryRunResult(emptyList(), emptyList(), toDeleteBoth = emptyList())
        val vm = createVm(initialTab = "download")

        vm.loadPreview()
        advanceUntilIdle()

        assertTrue(vm.state.value is SyncPreviewState.NoChanges)
        coVerify(exactly = 1) {
            syncRelationRepository.updateLastSync(1L, withArg {
                assertEquals(SyncOutcome.Status.SUCCESS, it.status)
            })
        }
    }

    @Test
    fun `preview scan failure never records success outcome`() = runTest {
        coEvery { syncEngine.dryRunReview(1L) } returns
            DryRunResult(emptyList(), emptyList(), SyncException(SyncErrorCode.UNKNOWN, SyncOperation.SCAN))
        val vm = createVm(initialTab = "delete")

        vm.loadPreview()
        advanceUntilIdle()

        assertTrue("failed scan is ScanFailed, never NoChanges", vm.state.value is SyncPreviewState.ScanFailed)
        coVerify(exactly = 0) { syncRelationRepository.updateLastSync(any(), any()) }
    }

    // =====================================================================
    // Stage 11e / ADR-028：无动作预览的 SUCCESS 快照是簿记——写抛普通 Exception、日志后端正常返回、
    // 且代次仍是当前扫描时，不改变「无变更」结果。
    // =====================================================================

    @Test
    fun `no-change preview stays NoChanges when the success snapshot cannot be written`() = runTest {
        DebugLogger.clear()
        coEvery { syncEngine.dryRunReview(1L) } returns DryRunResult(emptyList(), emptyList())
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } throws IOException("db write rejected")

        val vm = createVm(initialTab = "delete")
        vm.loadPreview()
        advanceUntilIdle()

        assertTrue(
            "empty successful scan is NoChanges even if the snapshot write fails",
            vm.state.value is SyncPreviewState.NoChanges
        )
        assertNull("a bookkeeping failure is not surfaced as an error", vm.error.value)
        coVerify(exactly = 1) {
            syncRelationRepository.updateLastSync(1L, withArg {
                assertEquals(SyncOutcome.Status.SUCCESS, it.status)
            })
        }
        // 簿记失败日志恰一条 WARN：含异常类名，不含底层 message（敏感红线）
        val logs = DebugLogger.snapshot().filter { it.message.startsWith("lastSync bookkeeping") }
        assertEquals(logs.toString(), 1, logs.size)
        assertEquals(DebugLogger.Level.WARN, logs.single().level)
        assertTrue(logs.single().message.contains("IOException"))
        assertFalse(logs.single().message.contains("db write rejected"))
    }

    @Test
    fun `cancellation exception from the success snapshot follows the cancellation path`() = runTest {
        DebugLogger.clear()
        coEvery { syncEngine.dryRunReview(1L) } returns DryRunResult(emptyList(), emptyList())
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } throws CancellationException("snapshot-ce")

        val vm = createVm(initialTab = "delete")
        vm.loadPreview()
        advanceUntilIdle()

        // CE 走既有取消路径：不产生 NoChanges / ScanFailed，页面回到 Idle，不记为簿记失败
        assertTrue(vm.state.value is SyncPreviewState.Idle)
        coVerify(exactly = 1) { syncRelationRepository.updateLastSync(1L, any()) }
        assertEquals(0, DebugLogger.snapshot().count { it.message.startsWith("lastSync bookkeeping") })
    }

    // =====================================================================
    // D1-1 终态映射：四个终态各自正确的 outcome；失败永不产生成功语义。
    // =====================================================================

    @Test
    fun `terminal phases map to distinct outcomes`() = runTest {
        val cases = mapOf(
            SyncPhase.COMPLETED to SyncRunOutcome.SUCCESS,
            SyncPhase.PARTIAL_FAILED to SyncRunOutcome.PARTIAL_FAILED,
            SyncPhase.FAILED to SyncRunOutcome.FAILED,
            SyncPhase.CANCELLED to SyncRunOutcome.CANCELLED,
        )
        cases.forEach { (phase, expected) ->
            val vm = loadedDownloadVm()
            assertTrue("precondition Ready for $phase", vm.state.value is SyncPreviewState.Ready)
            vm.requestExecute()
            assertTrue("precondition Running for $phase", vm.state.value is SyncPreviewState.Running)
            finishRun(expected, RunCounts(done = 2, failed = if (phase == SyncPhase.PARTIAL_FAILED) 4 else 0))
            val finished = vm.state.value as SyncPreviewState.Finished
            assertEquals("outcome for $phase", expected, finished.result.outcome)
            if (phase == SyncPhase.PARTIAL_FAILED) assertEquals(4, finished.result.failedFiles)
            if (phase == SyncPhase.COMPLETED) assertEquals(2, finished.result.completedFiles)
        }
    }

    @Test
    fun `failed terminal never yields success semantics`() = runTest {
        val vm = loadedDownloadVm()
        vm.requestExecute()
        finishRun(SyncRunOutcome.FAILED)

        val finished = vm.state.value as SyncPreviewState.Finished
        assertEquals(SyncRunOutcome.FAILED, finished.result.outcome)
        assertFalse(
            "legacy syncComplete projection is shape-only; outcome is the query source",
            finished.result.outcome == SyncRunOutcome.SUCCESS
        )
    }

    // =====================================================================
    // D1-2 计划单次消费：Submitting 后 Ready 不可回退；dismiss 不复活旧计划。
    // =====================================================================

    @Test
    fun `plan is consumed exactly once and cannot be re-executed while running`() = runTest {
        val vm = loadedDeleteVm()
        vm.requestExecute()

        vm.confirmExecute()
        assertTrue(vm.state.value is SyncPreviewState.Running)
        vm.startDelete() // 重复触发
        vm.startDelete()
        advanceUntilIdle()
        coVerify(exactly = 1) { syncEngine.setPendingTask(any()) }
        io.mockk.verify(exactly = 1) { SyncService.start(any(), any()) }
    }

    @Test
    fun `startSync after a failed terminal does not reuse the old plan`() = runTest {
        val vm = createVm()
        coEvery { syncEngine.dryRunReview(1L) } returns DryRunResult(
            toDownload = listOf(downloadAction()),
            toDelete = listOf(deleteAction("a/old.enc").copy(type = SyncActionType.DELETE_LOCAL)),
        )
        vm.loadPreview()
        vm.requestExecute()
        vm.confirmExecute()
        finishRun(SyncRunOutcome.PARTIAL_FAILED, RunCounts(failed = 1))
        assertTrue(vm.state.value is SyncPreviewState.Finished)

        vm.clearError() // dismiss 绝不重新启用旧计划
        vm.startSync()
        coVerify(exactly = 1) { syncEngine.setPendingTask(any()) }
    }

    // =====================================================================
    // D1-3 恢复一律重新扫描：新计划新 planId。
    // =====================================================================

    @Test
    fun `recovery triggers a fresh scan with a new plan id`() = runTest {
        val vm = createVm()
        coEvery { syncEngine.dryRunReview(1L) } returns DryRunResult(
            toDownload = listOf(downloadAction()),
            toDelete = listOf(deleteAction("a/x.enc").copy(type = SyncActionType.DELETE_LOCAL)),
        )
        vm.loadPreview()
        val firstPlan = (vm.state.value as SyncPreviewState.Ready).planId
        vm.requestExecute()
        vm.confirmExecute()
        finishRun(SyncRunOutcome.FAILED)

        coEvery { syncEngine.dryRunReview(1L) } returns DryRunResult(
            toDownload = listOf(downloadAction("a/y.enc")),
            toDelete = listOf(deleteAction("a/z.enc").copy(type = SyncActionType.DELETE_LOCAL)),
        )
        vm.loadPreview()
        val secondPlan = (vm.state.value as SyncPreviewState.Ready).planId
        assertTrue("fresh scan must mint a new plan id", secondPlan != firstPlan)

        // 新计划可执行（第二次消费），且是全新列表
        vm.requestExecute()
        vm.confirmExecute()
        coVerify(exactly = 2) { syncEngine.setPendingTask(any()) }
        coVerify {
            syncEngine.setPendingTask(match {
                it.toDownload.any { a -> a.relativePath == "a/y.enc" } &&
                    it.toDelete.any { a -> a.relativePath == "a/z.enc" }
            })
        }
    }

    // =====================================================================
    // D1-4 进度流独立：高频进度不进主状态。
    // =====================================================================

    @Test
    fun `progress emissions never mutate the page state`() = runTest {
        val vm = loadedDeleteVm()
        val before = vm.state.value
        repeat(5) { i ->
            progress.value = SyncProgress(
                isRunning = true, phase = SyncPhase.DOWNLOADING, relationId = 9L,
                transferredBytes = i * 100L, totalBytes = 1000L
            )
        }
        assertEquals(before, vm.state.value)
        // StateFlow 合流后只剩最新值：高频进度落在独立流上，主状态不受影响
        assertEquals(400L, progress.value.transferredBytes)
    }

    // =====================================================================
    // D1-5 停止只作用于当前运行；D3 运行归属诚实化：仅 progress 显示本
    // relation 运行中才发全局 stop；重复 cancel 只发一次。
    // =====================================================================

    @Test
    fun `stop only acts on the active run`() = runTest {
        val vm = loadedDeleteVm()
        // Ready：停止是 no-op
        vm.cancelSync()
        io.mockk.verify(exactly = 0) { SyncService.stop(any(), any()) }

        // Finished：同样 no-op
        vm.requestExecute()
        vm.confirmExecute()
        finishRun(SyncRunOutcome.SUCCESS)
        advanceUntilIdle()
        assertTrue(vm.state.value is SyncPreviewState.Finished)
        vm.cancelSync()
        io.mockk.verify(exactly = 0) { SyncService.stop(any(), any()) }
    }

    @Test
    fun `cancel during download run calls stop exactly once and enters Cancelling`() = runTest {
        val vm = loadedDownloadVm()
        vm.requestExecute()
        assertTrue(vm.state.value is SyncPreviewState.Running)
        // D3 诚实化：progress 显示本 relation 运行中，stop 才会发送。
        progress.value = SyncProgress(isRunning = true, phase = SyncPhase.DOWNLOADING, relationId = 1L)
        vm.cancelSync()
        vm.cancelSync() // 重复 cancel：Cancelling 分支 no-op，绝不二次 stop
        io.mockk.verify(exactly = 1) { SyncService.stop(any(), any()) }
        assertTrue(vm.state.value is SyncPreviewState.Cancelling)
    }

    @Test
    fun `cancel during startup sends the exact queued key once`() = runTest {
        val vm = loadedDownloadVm()
        vm.requestExecute()
        val key = checkNotNull(startedKey)
        assertTrue(vm.state.value is SyncPreviewState.Running)

        vm.cancelSync()
        vm.cancelSync()
        io.mockk.verify(exactly = 1) { SyncService.stop(any(), key) }
        assertTrue(vm.state.value is SyncPreviewState.Cancelling)

        finishRun(SyncRunOutcome.CANCELLED)
        val finished = vm.state.value as SyncPreviewState.Finished
        assertEquals(SyncRunOutcome.CANCELLED, finished.result.outcome)
    }

    @Test
    fun `terminal from another relation does not finish our run`() = runTest {
        val vm = loadedDownloadVm()
        vm.requestExecute()
        finishRun(SyncRunOutcome.SUCCESS, key = RunKey(999L))
        assertTrue("foreign terminal must be ignored", vm.state.value is SyncPreviewState.Running)
        finishRun(SyncRunOutcome.SUCCESS)
        assertTrue(vm.state.value is SyncPreviewState.Finished)
    }

    @Test
    fun `preview and execute are refused with a banner while another relation runs`() = runTest {
        // 引擎正被其它 relation（99L）占用：init 不重连（relationId 不匹配）。
        // AND-083 合并策略：dryRun 会 park 在运行中同步持有的
        // storageOperationMutex 上——预览在入口即拒绝，而不是先扫描再在执行时拒绝。
        val vm = createVm(initial = SyncProgress(isRunning = true, phase = SyncPhase.DOWNLOADING, relationId = 99L))
        coEvery { syncEngine.dryRunReview(1L) } returns DryRunResult(
            toDownload = listOf(downloadAction()), toDelete = emptyList()
        )
        vm.loadPreview()
        assertTrue(
            "preview must be refused while the engine is owned by another relation",
            vm.state.value is SyncPreviewState.Idle
        )
        assertTrue("refusal must be reported via the typed error banner", vm.error.value != null)
        coVerify(exactly = 0) { syncEngine.dryRunReview(any()) }

        vm.requestExecute()
        assertTrue(vm.state.value is SyncPreviewState.Idle)
        assertNull("no confirm gate may be armed on refusal", vm.pendingExecuteConfirm.value)
        coVerify(exactly = 0) { syncEngine.setPendingTask(any()) }
        io.mockk.verify(exactly = 0) { SyncService.start(any(), any()) }
    }

    // =====================================================================
    // D1-6 删除确认门控：两模式均适用；无删除项直接执行。D3：门值为 planId。
    // =====================================================================

    @Test
    fun `delete plan execution is gated behind confirmation in delete mode`() = runTest {
        val vm = loadedDeleteVm()
        vm.requestExecute()
        coVerify(exactly = 0) { syncEngine.setPendingTask(any()) }
        assertTrue("confirm gate binds the ready plan id", vm.pendingExecuteConfirm.value != null)

        vm.confirmExecute()
        coVerify(exactly = 1) {
            syncEngine.setPendingTask(match { it.toDeleteBoth.size == 1 && it.toDownload.isEmpty() })
        }
        io.mockk.verify(exactly = 1) { SyncService.start(any(), any()) }
        assertNull("confirm gate is cleared after consumption", vm.pendingExecuteConfirm.value)
    }

    @Test
    fun `dismissing delete confirmation does not execute`() = runTest {
        val vm = loadedDeleteVm()
        vm.requestExecute()
        assertTrue(vm.pendingExecuteConfirm.value != null)
        vm.dismissExecuteConfirm()
        coVerify(exactly = 0) { syncEngine.setPendingTask(any()) }
        assertNull(vm.pendingExecuteConfirm.value)
        assertTrue("plan stays Ready after dismiss", vm.state.value is SyncPreviewState.Ready)
    }

    @Test
    fun `download plan containing deletes is also gated`() = runTest {
        val vm = createVm()
        coEvery { syncEngine.dryRunReview(1L) } returns DryRunResult(
            toDownload = listOf(downloadAction()),
            toDelete = listOf(deleteAction().copy(type = SyncActionType.DELETE_LOCAL)),
        )
        vm.loadPreview()
        vm.requestExecute()
        coVerify(exactly = 0) { syncEngine.setPendingTask(any()) }
        assertTrue(vm.pendingExecuteConfirm.value != null)

        vm.confirmExecute()
        coVerify(exactly = 1) { syncEngine.setPendingTask(any()) }
    }

    @Test
    fun `download plan without deletes executes immediately`() = runTest {
        val vm = loadedDownloadVm()
        vm.requestExecute()
        coVerify(exactly = 1) { syncEngine.setPendingTask(any()) }
        assertNull("no gate for pure download plans", vm.pendingExecuteConfirm.value)
    }

    // ---------------------------------------------------------------------
    // D4 确认门统一：startSync/startDelete 与 requestExecute 完全一致，
    // 不存在任何测试专用豁免（主审裁定）。
    // ---------------------------------------------------------------------

    @Test
    fun `startSync on a plan containing deletes is gated like requestExecute`() = runTest {
        val vm = createVm()
        coEvery { syncEngine.dryRunReview(1L) } returns DryRunResult(
            toDownload = listOf(downloadAction()),
            toDelete = listOf(deleteAction().copy(type = SyncActionType.DELETE_LOCAL)),
        )
        vm.loadPreview()
        val planId = (vm.state.value as SyncPreviewState.Ready).planId

        vm.startSync()
        assertTrue(planId != vm.pendingExecuteConfirm.value)
        assertEquals((vm.state.value as SyncPreviewState.Ready).planId, vm.pendingExecuteConfirm.value)
        assertTrue("plan stays Ready until confirmed", vm.state.value is SyncPreviewState.Ready)
        coVerify(exactly = 0) { syncEngine.setPendingTask(any()) }
        io.mockk.verify(exactly = 0) { SyncService.start(any(), any()) }
    }

    @Test
    fun `startDelete is gated behind confirmation like requestExecute`() = runTest {
        val vm = loadedDeleteVm()
        val planId = (vm.state.value as SyncPreviewState.Ready).planId

        vm.startDelete()
        assertTrue(planId != vm.pendingExecuteConfirm.value)
        assertEquals((vm.state.value as SyncPreviewState.Ready).planId, vm.pendingExecuteConfirm.value)
        coVerify(exactly = 0) { syncEngine.setPendingTask(any()) }

        vm.confirmExecute()
        coVerify(exactly = 1) { syncEngine.setPendingTask(match { it.toDeleteBoth.size == 1 }) }
        io.mockk.verify(exactly = 1) { SyncService.start(any(), any()) }
        assertNull(vm.pendingExecuteConfirm.value)
    }

    @Test
    fun `startSync on pure download plan executes immediately without gate`() = runTest {
        // StaleTerminalTest 语义回归：纯下载计划 startSync 直通执行。
        val vm = loadedDownloadVm()
        vm.startSync()
        assertNull("pure download plan must not arm the gate", vm.pendingExecuteConfirm.value)
        assertTrue(vm.state.value is SyncPreviewState.Running)
        coVerify(exactly = 1) { syncEngine.setPendingTask(any()) }
    }

    // =====================================================================
    // D1-7 扫描失败：typed issue；ScanFailed 不产生可执行计划。
    // =====================================================================

    @Test
    fun `download scan failure is typed and gates execution`() = runTest {
        val vm = createVm()
        coEvery { syncEngine.dryRunReview(1L) } returns DryRunResult(
            toDownload = emptyList(), toDelete = emptyList(),
            error = SyncException(SyncErrorCode.PATH_NOT_FOUND, SyncOperation.SCAN)
        )
        vm.loadPreview()

        val failed = vm.state.value as SyncPreviewState.ScanFailed
        assertEquals(SyncPreviewIssue.PATH, failed.issue.kind)

        vm.startSync() // ScanFailed 下不可执行
        coVerify(exactly = 0) { syncEngine.setPendingTask(any()) }
    }

    @Test
    fun `delete mode scan failure maps to ScanFailed as well`() = runTest {
        coEvery { syncEngine.dryRunReview(1L) } returns
            DryRunResult(emptyList(), emptyList(), SyncException(SyncErrorCode.UNKNOWN, SyncOperation.SCAN))
        val vm = createVm(initialTab = "delete")
        vm.loadPreview()

        assertTrue(vm.state.value is SyncPreviewState.ScanFailed)
        vm.startDelete()
        coVerify(exactly = 0) { syncEngine.setPendingTask(any()) }
    }

    // =====================================================================
    // D3-1 计划消费：Submitting 任何失败（relation null / setPendingTask 抛 /
    // pending 写后 start 抛）→ Finished(FAILED)，绝不回退 Ready。
    // =====================================================================

    @Test
    fun `submit with missing relation ends in Finished FAILED and never returns to Ready`() = runTest {
        val vm = loadedDownloadVm()
        coEvery { syncRelationRepository.getById(1L) } returns null

        vm.requestExecute()
        advanceUntilIdle()

        val finished = vm.state.value as SyncPreviewState.Finished
        assertEquals(SyncRunOutcome.FAILED, finished.result.outcome)
        assertFalse("consumed plan must never fall back to Ready", vm.state.value is SyncPreviewState.Ready)
        coVerify(exactly = 0) { syncEngine.abandonPendingRun(any()) } // pending 未写，无需回收
        assertTrue("failure must surface via the typed banner", vm.error.value != null)
    }

    @Test
    fun `setPendingTask failure ends in Finished FAILED without pending reclaim`() = runTest {
        val vm = loadedDownloadVm()
        coEvery { syncEngine.setPendingTask(any()) } throws RuntimeException("boom")

        vm.requestExecute()
        advanceUntilIdle()

        val finished = vm.state.value as SyncPreviewState.Finished
        assertEquals(SyncRunOutcome.FAILED, finished.result.outcome)
        assertFalse(vm.state.value is SyncPreviewState.Ready)
        coVerify(exactly = 0) { syncEngine.abandonPendingRun(any()) } // pending 未落库
    }

    @Test
    fun `service start failure reclaims pending and ends in Finished FAILED`() = runTest {
        val vm = loadedDownloadVm()
        every { SyncService.start(any(), any()) } throws RuntimeException("boom")

        vm.requestExecute()
        advanceUntilIdle()

        val finished = vm.state.value as SyncPreviewState.Finished
        assertEquals(SyncRunOutcome.FAILED, finished.result.outcome)
        assertFalse(
            "partial submission (pending written) must not masquerade as replayable Ready",
            vm.state.value is SyncPreviewState.Ready
        )
        coVerify(exactly = 1) { syncEngine.abandonPendingRun(match { it.relationId == 1L }) } // 尽力回收已写 pending
    }

    // =====================================================================
    // D3-2 模式与扫描统一失效：点当前 Tab no-op；忙态禁切换/重预览（VM 层）；
    // 晚回扫描按 generation+requestId+模式快照丢弃。
    // =====================================================================

    @Test
    fun `tapping the current tab is a no-op`() = runTest {
        val vm = loadedDeleteVm()
        val planId = (vm.state.value as SyncPreviewState.Ready).planId

        vm.setSyncMode(SyncMode.DELETE) // 点当前 Tab
        assertTrue("state must stay Ready", vm.state.value is SyncPreviewState.Ready)
        assertEquals("plan must stay untouched", planId, (vm.state.value as SyncPreviewState.Ready).planId)
        assertTrue(vm.toDelete.value.isNotEmpty())
    }

    @Test
    fun `mode switch and re-preview are rejected while running`() = runTest {
        val vm = loadedDownloadVm()
        vm.requestExecute()
        assertTrue(vm.state.value is SyncPreviewState.Running)

        vm.setSyncMode(SyncMode.DELETE)
        assertEquals("mode switch is rejected while running", SyncMode.DOWNLOAD, vm.syncMode.value)
        assertTrue(vm.state.value is SyncPreviewState.Running)

        vm.loadPreview()
        assertTrue("re-preview is rejected while running", vm.state.value is SyncPreviewState.Running)
    }

    @Test
    fun `late scan return after cooperative cancellation does not pollute the new mode`() = runTest {
        // 协作取消语义：setSyncMode 先递增 generation 再 cancel 扫描 job，
        // dryRun 挂起点抛 CancellationException 走取消收尾（非合作晚回见后续用例）。
        // 真实交错：StandardTestDispatcher 让扫描真正挂起在引擎调用里。
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val gate = CompletableDeferred<Unit>()
        coEvery { syncEngine.dryRunReview(1L) } coAnswers {
            gate.await()
            DryRunResult(toDownload = listOf(downloadAction()), toDelete = emptyList())
        }
        val vm = createVm()
        vm.loadPreview()
        runCurrent() // 扫描进入 dryRun，挂起在 gate
        assertTrue(vm.state.value is SyncPreviewState.Scanning)

        vm.setSyncMode(SyncMode.DELETE) // generation 先于 cancel 递增，作废在途扫描
        assertEquals(SyncMode.DELETE, vm.syncMode.value)

        gate.complete(Unit) // 旧扫描此刻才"返回"
        advanceUntilIdle() // 取消收尾：晚回结果必须被丢弃
        assertTrue(
            "invalidated late scan must not write state in the new mode",
            vm.state.value is SyncPreviewState.Idle
        )
        coVerify(exactly = 0) { syncRelationRepository.updateLastSync(any(), any()) }

        // 新模式下重新扫描产生全新计划
        coEvery { syncEngine.dryRunReview(1L) } returns
            DryRunResult(emptyList(), emptyList(), toDeleteBoth = listOf(deleteAction()))
        vm.loadPreview()
        advanceUntilIdle()
        assertTrue(vm.state.value is SyncPreviewState.Ready)
        assertTrue(vm.toDelete.value.isNotEmpty())
    }

    // ---------------------------------------------------------------------
    // D4 非合作晚回：扫描空结果分支的 updateLastSync 是第二挂起点，返回后
    // 必须重校验代次/模式 —— 旧写入/旧异常以 NonCancellable 非合作方式晚回，
    // 不得覆盖新模式下已就绪的新计划。
    // ---------------------------------------------------------------------

    @Test
    fun `non cooperative late empty scan does not overwrite the new plan`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val dryRunGate = CompletableDeferred<Unit>()
        val updateGate = CompletableDeferred<Unit>()
        coEvery { syncEngine.dryRunReview(1L) } coAnswers {
            // 非合作挂起：不响应 job 取消（NonCancellable），返回后继续走
            // updateLastSync —— 精确复现第二挂起点前的时序。
            withContext(NonCancellable) { dryRunGate.await() }
            DryRunResult(toDownload = emptyList(), toDelete = emptyList())
        }
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers {
            withContext(NonCancellable) { updateGate.await() }
        }

        val vm = createVm()
        vm.loadPreview()
        runCurrent() // 挂起在 dryRun
        dryRunGate.complete(Unit) // 空结果返回，通过第一重校验，挂起在 updateLastSync
        runCurrent()
        assertTrue(vm.state.value is SyncPreviewState.Scanning)

        vm.setSyncMode(SyncMode.DELETE) // generation 先于 cancel 递增，作废在途扫描
        coEvery { syncEngine.dryRunReview(1L) } returns
            DryRunResult(emptyList(), emptyList(), toDeleteBoth = listOf(deleteAction("a/del.enc")))
        vm.loadPreview() // 新模式新扫描
        advanceUntilIdle()
        val newPlan = (vm.state.value as SyncPreviewState.Ready).planId

        updateGate.complete(Unit) // 旧写入此刻才晚回
        advanceUntilIdle()
        assertTrue(
            "late NoChanges write must not clobber the new plan",
            vm.state.value is SyncPreviewState.Ready
        )
        assertEquals(
            "new plan id must be untouched",
            newPlan, (vm.state.value as SyncPreviewState.Ready).planId
        )
        // 写库确实发生过一次（晚回被状态校验拦截，而非未发生）。
        coVerify(exactly = 1) { syncRelationRepository.updateLastSync(any(), any()) }
    }

    @Test
    fun `non cooperative late scan exception does not pollute the new scan state`() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val dryRunGate = CompletableDeferred<Unit>()
        val updateGate = CompletableDeferred<Unit>()
        coEvery { syncEngine.dryRunReview(1L) } coAnswers {
            withContext(NonCancellable) { dryRunGate.await() }
            DryRunResult(toDownload = emptyList(), toDelete = emptyList())
        }
        coEvery { syncRelationRepository.updateLastSync(any(), any()) } coAnswers {
            withContext(NonCancellable) { updateGate.await() }
            throw RuntimeException("late storage failure")
        }

        val vm = createVm()
        vm.loadPreview()
        runCurrent()
        dryRunGate.complete(Unit)
        runCurrent()
        assertTrue(vm.state.value is SyncPreviewState.Scanning)

        vm.setSyncMode(SyncMode.DELETE)
        coEvery { syncEngine.dryRunReview(1L) } returns
            DryRunResult(emptyList(), emptyList(), toDeleteBoth = listOf(deleteAction("a/del.enc")))
        vm.loadPreview()
        advanceUntilIdle()
        val newPlan = (vm.state.value as SyncPreviewState.Ready).planId

        updateGate.complete(Unit) // 旧异常非合作晚回
        advanceUntilIdle()
        assertTrue(
            "late exception must not replace the new plan with ScanFailed",
            vm.state.value is SyncPreviewState.Ready
        )
        assertEquals(
            "new plan id must be untouched",
            newPlan, (vm.state.value as SyncPreviewState.Ready).planId
        )
    }

    @Test
    fun `submit suspension rejects mode switch and recovery never revives the old plan`() = runTest {
        // 真实交错：提交挂起在 relation 查询上，处于 Submitting 中段。
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val gate = CompletableDeferred<Unit>()
        coEvery { syncRelationRepository.getById(1L) } coAnswers {
            gate.await()
            cn.vectory.syncplayer.data.model.SyncRelation(
                id = 1L, name = "r", syncSourceId = 10L, remotePath = "/remote", localBasePath = "videos"
            )
        }
        val vm = loadedDownloadVm()
        advanceUntilIdle()
        assertTrue(vm.state.value is SyncPreviewState.Ready)

        vm.requestExecute() // 同步段消费：launch 前状态已迁 Submitting
        assertTrue(vm.state.value is SyncPreviewState.Submitting)
        vm.setSyncMode(SyncMode.DELETE) // Submitting 期间禁切模式（VM 层拒绝）
        assertEquals(SyncMode.DOWNLOAD, vm.syncMode.value)
        vm.loadPreview() // Submitting 期间禁重新预览
        assertTrue(vm.state.value is SyncPreviewState.Submitting)

        gate.complete(Unit)
        advanceUntilIdle()
        assertTrue("suspended submit resumes into Running", vm.state.value is SyncPreviewState.Running)

        finishRun(SyncRunOutcome.SUCCESS)
        advanceUntilIdle()
        assertTrue(vm.state.value is SyncPreviewState.Finished)

        vm.loadPreview() // 恢复 = 重扫出新 planId
        advanceUntilIdle()
        assertTrue(vm.state.value is SyncPreviewState.Ready)
        coVerify(exactly = 1) { syncEngine.setPendingTask(any()) } // 旧计划绝不复活
    }

    // =====================================================================
    // D3-3 中断兜底与 init 重连；D3-4 投影：isFinished=任何终态，
    // syncComplete 仅 SUCCESS（@Deprecated 形状投影）。
    // =====================================================================

    @Test
    fun `non terminal stop of our run is recorded as FAILED interruption`() = runTest {
        val vm = loadedDownloadVm()
        vm.requestExecute()
        assertTrue(vm.state.value is SyncPreviewState.Running)

        progress.value = SyncProgress(isRunning = true, phase = SyncPhase.DOWNLOADING, relationId = 1L)
        finishRun(SyncRunOutcome.FAILED)

        val finished = vm.state.value as SyncPreviewState.Finished
        assertEquals(
            "non-terminal run stop must be FAILED (process death class), never CANCELLED/SUCCESS",
            SyncRunOutcome.FAILED, finished.result.outcome
        )
        assertTrue("any Finished sets isFinished", vm.isFinished.value)
        assertFalse("FAILED must not set the success-only syncComplete", vm.syncComplete.value)
    }

    @Test
    fun `init reconnects to a running engine for the same relation`() = runTest {
        val vm = createVm(initial = SyncProgress(isRunning = true, phase = SyncPhase.DOWNLOADING, relationId = 1L))
        assertTrue("page rebuild reconnects the running sync", vm.state.value is SyncPreviewState.Running)
        assertTrue(vm.isSyncing.value)

        progress.value = SyncProgress(isRunning = false, phase = SyncPhase.COMPLETED, relationId = 1L)
        val finished = vm.state.value as SyncPreviewState.Finished
        assertEquals(SyncRunOutcome.SUCCESS, finished.result.outcome)
        assertTrue(vm.isFinished.value)
        assertTrue("COMPLETED marks the legacy syncComplete projection", vm.syncComplete.value)
    }

    // =====================================================================
    // P2-6（opus 复审测试 C）：dryRun/executeDelete 抛 Error → 结构化 UNKNOWN
    // 终态收敛（不崩进程、不停留在 Scanning/DELETING）。断言枚举，不断言文案。
    // =====================================================================

    @Test
    fun `dryRun throwing error converges to ScanFailed with UNKNOWN issue`() = runTest {
        coEvery { syncEngine.dryRunReview(1L) } throws OutOfMemoryError("scan-oom")
        val vm = createVm()

        vm.loadPreview()
        advanceUntilIdle()

        val state = vm.state.value
        assertTrue("error from dryRun must land in ScanFailed, not stick in Scanning", state is SyncPreviewState.ScanFailed)
        assertEquals(SyncPreviewIssue.UNKNOWN, (state as SyncPreviewState.ScanFailed).issue.kind)
    }

    @Test
    fun `delete submission throwing error converges to Finished FAILED with non-null error`() = runTest {
        val vm = loadedDeleteVm()
        assertTrue("precondition Ready", vm.state.value is SyncPreviewState.Ready)
        coEvery { syncEngine.setPendingTask(any()) } throws OutOfMemoryError("delete-oom")

        vm.requestExecute() // 含删除项：先设确认门
        vm.confirmExecute()
        advanceUntilIdle()

        val state = vm.state.value
        assertTrue("error from delete submit must land in Finished", state is SyncPreviewState.Finished)
        assertEquals(SyncRunOutcome.FAILED, (state as SyncPreviewState.Finished).result.outcome)
        assertEquals(SyncErrorCode.UNKNOWN, state.result.errorCode)
        assertEquals(SyncPreviewError.Failure(SyncErrorCode.UNKNOWN), vm.error.value)
        assertFalse("isDeleting must be reset after Error", vm.isDeleting.value)
    }

    @Test
    fun `confirmed delete survives leaving and a new preview observes its result`() = runTest {
        coEvery { syncEngine.dryRunReview(1L) } returns
            DryRunResult(emptyList(), emptyList(), toDeleteBoth = listOf(deleteAction()))
        val original = createVm(initialTab = "delete")
        original.loadPreview()
        original.requestExecute()
        original.confirmExecute()
        val key = checkNotNull(startedKey)
        every { syncEngine.activeRunKey(1L) } returns key
        every { syncEngine.activeRunIsDeleteOnly(1L) } returns true
        original.viewModelScope.cancel()

        val reopened = createVm()
        assertEquals(SyncMode.DELETE, reopened.syncMode.value)
        assertTrue(reopened.state.value is SyncPreviewState.Running)
        finishRun(SyncRunOutcome.SUCCESS, RunCounts(done = 1), key = key)
        assertEquals(SyncRunOutcome.SUCCESS, (reopened.state.value as SyncPreviewState.Finished).result.outcome)
        coVerify(exactly = 1) { syncEngine.setPendingTask(match { it.toDeleteBoth.size == 1 }) }
    }

    @Test
    fun `finished delete does not hijack a later download entry`() = runTest {
        coEvery { syncEngine.dryRunReview(1L) } returns
            DryRunResult(emptyList(), emptyList(), toDeleteBoth = listOf(deleteAction()))
        val original = createVm(initialTab = "delete")
        original.loadPreview()
        original.requestExecute()
        original.confirmExecute()
        finishRun(SyncRunOutcome.SUCCESS, RunCounts(done = 1))
        original.viewModelScope.cancel()

        val reopened = createVm(initialTab = "download")
        assertEquals(SyncMode.DOWNLOAD, reopened.syncMode.value)
        assertEquals(SyncPreviewState.Idle, reopened.state.value)
    }

    @Test
    fun `finished delete yields to a running download on reentry`() = runTest {
        coEvery { syncEngine.dryRunReview(1L) } returns
            DryRunResult(emptyList(), emptyList(), toDeleteBoth = listOf(deleteAction()))
        val original = createVm(initialTab = "delete")
        original.loadPreview()
        original.requestExecute()
        original.confirmExecute()
        finishRun(SyncRunOutcome.SUCCESS, RunCounts(done = 1))
        original.viewModelScope.cancel()

        val downloadKey = RunKey(1L)
        every { syncEngine.activeRunKey(1L) } returns downloadKey
        every { syncEngine.activeRunIsDeleteOnly(1L) } returns false
        val reopened = createVm(
            initial = SyncProgress(isRunning = true, relationId = 1L, phase = SyncPhase.DOWNLOADING),
        )
        assertEquals(SyncMode.DOWNLOAD, reopened.syncMode.value)
        val running = reopened.state.value as SyncPreviewState.Running
        assertEquals(SyncMode.DOWNLOAD, running.mode)
    }

    @Test
    fun `partial delete failure surfaces engine counts instead of generic failure`() = runTest {
        coEvery { syncEngine.dryRunReview(1L) } returns
            DryRunResult(emptyList(), emptyList(), toDeleteBoth = listOf(deleteAction()))
        val receipt = RunCounts(done = 3, failed = 2)
        val vm = createVm(initialTab = "delete")
        vm.loadPreview()
        vm.requestExecute()
        vm.confirmExecute()
        finishRun(SyncRunOutcome.PARTIAL_FAILED, receipt)

        val state = vm.state.value as SyncPreviewState.Finished
        assertEquals(SyncRunOutcome.PARTIAL_FAILED, state.result.outcome)
        assertEquals(3, state.result.completedFiles)
        assertEquals(2, state.result.failedFiles)
        assertEquals(receipt, state.result.counts)
    }

    @Test
    fun `delete review receipt survives a newer progress snapshot`() = runTest {
        coEvery { syncEngine.dryRunReview(1L) } returns
            DryRunResult(emptyList(), emptyList(), toDeleteBoth = listOf(deleteAction()))
        val receipt = RunCounts(uncertain = 1, notStarted = 1, code = SyncErrorCode.REMOTE_DELETE_FAILED)
        val vm = createVm(initialTab = "delete")
        vm.loadPreview()
        vm.requestExecute()
        vm.confirmExecute()
        progress.value = SyncProgress(phase = SyncPhase.COMPLETED, relationId = 2L)
        finishRun(SyncRunOutcome.PARTIAL_FAILED, receipt)

        val result = (vm.state.value as SyncPreviewState.Finished).result
        assertEquals(SyncRunOutcome.PARTIAL_FAILED, result.outcome)
        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED, result.errorCode)
        assertEquals(receipt, result.counts)
    }

    @Test
    fun `delete receipt with reviewRequired lands in ReviewRequired`() = runTest {
        coEvery { syncEngine.dryRunReview(1L) } returns
            DryRunResult(emptyList(), emptyList(), toDeleteBoth = listOf(deleteAction()))
        val vm = createVm(initialTab = "delete")
        vm.loadPreview()
        vm.requestExecute()
        vm.confirmExecute()
        val key = checkNotNull(startedKey)
        receipts.value = mapOf(
            1L to SyncRunReceipt(
                key = key,
                counts = RunCounts(notStarted = 1, code = SyncErrorCode.SCAN_INCOMPLETE),
                outcome = SyncRunOutcome.FAILED,
                reviewRequired = true,
            )
        )

        assertEquals(SyncPreviewState.ReviewRequired, vm.state.value)
        assertFalse(vm.isDeleting.value)
        assertNull(vm.error.value)
    }

    @Test
    fun `delete cancelled receipt preserves review code and counts without error banner`() = runTest {
        coEvery { syncEngine.dryRunReview(1L) } returns
            DryRunResult(emptyList(), emptyList(), toDeleteBoth = listOf(deleteAction()))
        val counts = RunCounts(
            done = 0,
            failed = 0,
            uncertain = 1,
            notStarted = 1,
            code = SyncErrorCode.REMOTE_DELETE_FAILED,
        )
        val vm = createVm(initialTab = "delete")
        vm.loadPreview()
        vm.requestExecute()
        vm.confirmExecute()
        finishRun(SyncRunOutcome.CANCELLED, counts)

        val result = (vm.state.value as SyncPreviewState.Finished).result
        assertEquals(SyncRunOutcome.CANCELLED, result.outcome)
        assertEquals(SyncErrorCode.REMOTE_DELETE_FAILED, result.errorCode)
        assertEquals(counts, result.counts)
        assertNull(vm.error.value)
    }

    @Test
    fun `delete run ignores stale terminal progress and older nonce receipts`() = runTest {
        val staleTerminal = SyncProgress(
            isRunning = false,
            totalFiles = 2,
            completedFiles = 1,
            failedFiles = 0,
            uncertainFiles = 1,
            phase = SyncPhase.PARTIAL_FAILED,
            relationId = 1L,
            deleteRunId = "old-run",
            remoteDeleteReviewCode = SyncErrorCode.REMOTE_DELETE_FAILED,
        )
        coEvery { syncEngine.dryRunReview(1L) } returns
            DryRunResult(emptyList(), emptyList(), toDeleteBoth = listOf(deleteAction()))
        val vm = createVm(initialTab = "delete", initial = staleTerminal)
        vm.loadPreview()
        vm.requestExecute()
        vm.confirmExecute()
        assertTrue(vm.state.value is SyncPreviewState.Running)

        // 旧 nonce 回执与无关终态帧均不得提前结束当前运行。
        finishRun(
            SyncRunOutcome.FAILED,
            RunCounts(notStarted = 1, code = SyncErrorCode.REMOTE_DELETE_FAILED),
            key = RunKey(1L),
        )
        assertTrue(vm.state.value is SyncPreviewState.Running)

        finishRun(SyncRunOutcome.SUCCESS, RunCounts(done = 1))
        val result = (vm.state.value as SyncPreviewState.Finished).result
        assertEquals(SyncRunOutcome.SUCCESS, result.outcome)
        assertEquals(RunCounts(done = 1), result.counts)
    }

}
