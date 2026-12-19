package cn.vectory.syncplayer.settings

import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.data.repository.SyncSourceRepository
import cn.vectory.syncplayer.ui.state.SubscriptionState
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Contract of [SyncSourceListViewModel]:
 *  - initial state is [SubscriptionState.Loading] with an empty list, and the repository flow is not
 *    subscribed until a collector of [SyncSourceListViewModel.sources] exists (`SharingStarted.Lazily`);
 *  - [SubscriptionState.Ready] maps the emitted list verbatim (element identity + order);
 *  - a failed subscription surfaces as [SubscriptionState.Failed] with an empty list, never as data;
 *  - [SyncSourceListViewModel.retry] re-subscribes from scratch (fresh `Loading`) and recovers;
 *  - an empty list is [SubscriptionState.Ready] with empty data, not a failure.
 *
 * Asserts state shape / call counts / element identity only — never on user-facing string text.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncSourceListViewModelTest {

    private val syncSourceRepository = mockk<SyncSourceRepository>()

    private val nas = SyncSource(
        id = 1, name = "nas", protocol = SyncProtocol.SMB,
        host = "nas.local", port = 445, username = "u", password = "pw", createdAt = 1L
    )
    private val vps = SyncSource(
        id = 2, name = "vps", protocol = SyncProtocol.SFTP,
        host = "vps.example", port = 22, username = "u", password = "pw", createdAt = 2L
    )

    /** 与 runTest 共用同一调度器：viewModelScope（Main.immediate）与 TestScope 的虚拟时间同步推进。 */
    private val scheduler = TestCoroutineScheduler()

    /** 仓库流被请求的次数（订阅次数的精确口径，代替对返回值被忽略的 getter 做 verify）。 */
    private val flowRequests = AtomicInteger(0)

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher(scheduler))
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `initial state is Loading with an empty list and no subscription before collection`() = runTest(scheduler) {
        serveFlow { emit(listOf(nas, vps)) }

        val vm = SyncSourceListViewModel(syncSourceRepository)

        assertEquals(SubscriptionState.Loading, vm.loadState.value)
        assertEquals(emptyList<SyncSource>(), vm.sources.value)
        // Lazily：尚无收集者。先推进调度器再读数——VM 若在 init 里急切订阅，这里会变成 1。
        runCurrent()
        assertEquals(0, flowRequests.get())
    }

    @Test
    fun `collecting maps Ready data into the sources list verbatim`() = runTest(scheduler) {
        serveFlow { emit(listOf(nas, vps)) }
        val vm = SyncSourceListViewModel(syncSourceRepository)
        val observed = mutableListOf<SubscriptionState<List<SyncSource>>>()

        collectAndSettle(vm, observed)

        assertEquals(1, flowRequests.get())
        assertEquals(listOf(nas, vps), vm.sources.value)
        assertEquals(SubscriptionState.Ready(listOf(nas, vps)), vm.loadState.value)
        assertEquals(SubscriptionState.Loading, observed.first())
        assertEquals(SubscriptionState.Ready(listOf(nas, vps)), observed.last())
        // 映射不重建条目：元素身份与顺序原样保留。
        assertTrue(vm.sources.value[0] === nas)
        assertTrue(vm.sources.value[1] === vps)
    }

    @Test
    fun `load failure becomes Failed and the list stays empty`() = runTest(scheduler) {
        serveFlow { throw IOException("boom") }
        val vm = SyncSourceListViewModel(syncSourceRepository)
        val observed = mutableListOf<SubscriptionState<List<SyncSource>>>()

        collectAndSettle(vm, observed)

        assertEquals(1, flowRequests.get())
        assertEquals(SubscriptionState.Failed, vm.loadState.value)
        assertEquals(emptyList<SyncSource>(), vm.sources.value)
        assertEquals(SubscriptionState.Loading, observed.first())
        assertEquals(SubscriptionState.Failed, observed.last())
    }

    @Test
    fun `retry resubscribes and recovers from a failed first attempt`() = runTest(scheduler) {
        val secondAttempt = CompletableDeferred<Unit>()
        val subscriptions = AtomicInteger(0)
        serveFlow {
            if (subscriptions.incrementAndGet() == 1) throw IOException("boom")
            secondAttempt.await()
            emit(listOf(nas))
        }
        val vm = SyncSourceListViewModel(syncSourceRepository)
        val observed = mutableListOf<SubscriptionState<List<SyncSource>>>()
        collectAndSettle(vm, observed)
        assertEquals(SubscriptionState.Failed, vm.loadState.value)

        vm.retry()
        runCurrent()

        // 重新订阅：回到 Loading，列表仍为空，第二次真正订阅仓库流。
        assertEquals(SubscriptionState.Loading, vm.loadState.value)
        assertEquals(emptyList<SyncSource>(), vm.sources.value)
        assertEquals(2, flowRequests.get())

        secondAttempt.complete(Unit)
        drain()

        assertEquals(SubscriptionState.Ready(listOf(nas)), vm.loadState.value)
        assertEquals(listOf(nas), vm.sources.value)
        // 重试后的序列是 Loading → Ready；失败态只属于第一次尝试。
        assertEquals(
            listOf<SubscriptionState<List<SyncSource>>>(
                SubscriptionState.Loading, SubscriptionState.Ready(listOf(nas))
            ),
            observed.takeLast(2)
        )
        assertEquals(1, observed.count { it == SubscriptionState.Failed })
    }

    @Test
    fun `retry after a successful load re-queries the repository and replaces the list`() = runTest(scheduler) {
        val subscriptions = AtomicInteger(0)
        serveFlow {
            emit(if (subscriptions.incrementAndGet() == 1) listOf(nas) else listOf(nas, vps))
        }
        val vm = SyncSourceListViewModel(syncSourceRepository)
        val observed = mutableListOf<SubscriptionState<List<SyncSource>>>()
        collectAndSettle(vm, observed)
        assertEquals(listOf(nas), vm.sources.value)

        vm.retry()
        drain()

        assertEquals(2, flowRequests.get())
        assertEquals(SubscriptionState.Ready(listOf(nas, vps)), vm.loadState.value)
        assertEquals(listOf(nas, vps), vm.sources.value)
        // 第二次尝试不产生失败态；StateFlow 会合并同一轮里紧挨着的 Loading→Ready，
        // 可观察到的最后一个值就是新数据（旧列表被整体替换而非追加）。
        assertTrue(observed.none { it == SubscriptionState.Failed })
        assertEquals(SubscriptionState.Ready(listOf(nas, vps)), observed.last())
    }

    @Test
    fun `empty source list is Ready with empty data and not a failure`() = runTest(scheduler) {
        serveFlow { emit(emptyList<SyncSource>()) }
        val vm = SyncSourceListViewModel(syncSourceRepository)

        collectAndSettle(vm)

        assertEquals(1, flowRequests.get())
        assertEquals(SubscriptionState.Ready(emptyList<SyncSource>()), vm.loadState.value)
        assertEquals(emptyList<SyncSource>(), vm.sources.value)
        assertFalse(vm.loadState.value is SubscriptionState.Failed)
    }

    @Test
    fun `later emissions from the repository flow are forwarded to the list`() = runTest(scheduler) {
        val revisions = MutableSharedFlow<List<SyncSource>>()
        serveFlow { revisions.collect { emit(it) } }
        val vm = SyncSourceListViewModel(syncSourceRepository)
        val observed = mutableListOf<SubscriptionState<List<SyncSource>>>()
        collectAndSettle(vm, observed)
        assertTrue(observed.all { it == SubscriptionState.Loading })

        revisions.emit(listOf(nas))
        drain()
        assertEquals(listOf(nas), vm.sources.value)

        revisions.emit(listOf(nas, vps))
        drain()
        assertEquals(listOf(nas, vps), vm.sources.value)
        assertEquals(SubscriptionState.Ready(listOf(nas, vps)), vm.loadState.value)
        // 同一订阅持续转发：仓库流只被请求一次，不会每次发射都重新订阅。
        assertEquals(1, flowRequests.get())
    }

    /** 每次仓库流被请求时计数 +1，并返回一个按 [build] 构造的新冷流。 */
    private fun serveFlow(build: suspend FlowCollector<List<SyncSource>>.() -> Unit) {
        every { syncSourceRepository.getAllFlow() } answers {
            flowRequests.incrementAndGet()
            flow(build)
        }
    }

    /** Collects [SyncSourceListViewModel.sources]（激活两个 Lazily 共享流）并排空调度器。 */
    private fun TestScope.collectAndSettle(
        vm: SyncSourceListViewModel,
        observed: MutableList<SubscriptionState<List<SyncSource>>> = mutableListOf(),
    ) {
        backgroundScope.launch { vm.sources.collect { } }
        backgroundScope.launch { vm.loadState.collect { observed.add(it) } }
        drain()
    }

    /** 先执行已入队任务再推进虚拟时间：覆盖 Lazy 共享流启动与 delay 退避两类事件。 */
    private fun TestScope.drain() {
        runCurrent()
        advanceUntilIdle()
        runCurrent()
    }
}
