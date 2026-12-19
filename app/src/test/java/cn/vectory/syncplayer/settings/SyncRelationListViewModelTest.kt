package cn.vectory.syncplayer.settings

import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncRelation
import cn.vectory.syncplayer.data.model.SyncRelationWithSource
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Contract of [SyncRelationListViewModel]:
 *  - initial state is [SubscriptionState.Loading] with an empty list; the repository flow is subscribed only
 *    once a collector of [SyncRelationListViewModel.relationsWithSource] exists;
 *  - [SubscriptionState.Ready] maps `getAllWithSourceFlow()` verbatim (relation ↔ source pairing is preserved);
 *  - a failed subscription surfaces as [SubscriptionState.Failed] with an empty list, never as data;
 *  - [SyncRelationListViewModel.retry] re-subscribes from scratch (fresh `Loading`) and recovers;
 *  - an empty list is [SubscriptionState.Ready] with empty data, not a failure.
 *
 * Asserts state shape / call counts / element identity only — never on user-facing string text.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncRelationListViewModelTest {

    private val syncRelationRepository = mockk<SyncRelationRepository>()

    private val movies = SyncRelationWithSource(
        relation = SyncRelation(
            id = 11, name = "movies", syncSourceId = 7,
            remotePath = "/mnt/movies", localBasePath = "Movies", createdAt = 1L,
        ),
        sourceName = "nas",
        sourceProtocol = SyncProtocol.SMB,
    )
    private val shows = SyncRelationWithSource(
        relation = SyncRelation(
            id = 12, name = "shows", syncSourceId = 7,
            remotePath = "/mnt/shows", localBasePath = "Shows", createdAt = 2L,
        ),
        sourceName = null,
        sourceProtocol = SyncProtocol.SFTP,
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
        serveFlow { emit(listOf(movies, shows)) }

        val vm = SyncRelationListViewModel(syncRelationRepository)

        assertEquals(SubscriptionState.Loading, vm.loadState.value)
        assertEquals(emptyList<SyncRelationWithSource>(), vm.relationsWithSource.value)
        // 先推进调度器再读数——VM 若在 init 里急切订阅，这里会变成 1。
        runCurrent()
        assertEquals(0, flowRequests.get())
    }

    @Test
    fun `collecting maps Ready data into the list verbatim including source pairing`() = runTest(scheduler) {
        serveFlow { emit(listOf(movies, shows)) }
        val vm = SyncRelationListViewModel(syncRelationRepository)
        val observed = mutableListOf<SubscriptionState<List<SyncRelationWithSource>>>()

        collectAndSettle(vm, observed)

        assertEquals(1, flowRequests.get())
        assertEquals(listOf(movies, shows), vm.relationsWithSource.value)
        assertEquals(SubscriptionState.Ready(listOf(movies, shows)), vm.loadState.value)
        assertEquals(SubscriptionState.Loading, observed.first())
        assertEquals(SubscriptionState.Ready(listOf(movies, shows)), observed.last())
        // 映射不重建条目：保持 relation 与 source 的配对（含 sourceName == null 的情况）。
        assertTrue(vm.relationsWithSource.value[0] === movies)
        assertTrue(vm.relationsWithSource.value[1] === shows)
        assertEquals(SyncProtocol.SMB, vm.relationsWithSource.value[0].sourceProtocol)
        assertNull(vm.relationsWithSource.value[1].sourceName)
    }

    @Test
    fun `load failure becomes Failed and the list stays empty`() = runTest(scheduler) {
        serveFlow { throw IOException("boom") }
        val vm = SyncRelationListViewModel(syncRelationRepository)
        val observed = mutableListOf<SubscriptionState<List<SyncRelationWithSource>>>()

        collectAndSettle(vm, observed)

        assertEquals(1, flowRequests.get())
        assertEquals(SubscriptionState.Failed, vm.loadState.value)
        assertEquals(emptyList<SyncRelationWithSource>(), vm.relationsWithSource.value)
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
            emit(listOf(movies))
        }
        val vm = SyncRelationListViewModel(syncRelationRepository)
        val observed = mutableListOf<SubscriptionState<List<SyncRelationWithSource>>>()
        collectAndSettle(vm, observed)
        assertEquals(SubscriptionState.Failed, vm.loadState.value)

        vm.retry()
        runCurrent()

        assertEquals(SubscriptionState.Loading, vm.loadState.value)
        assertEquals(emptyList<SyncRelationWithSource>(), vm.relationsWithSource.value)
        assertEquals(2, flowRequests.get())

        secondAttempt.complete(Unit)
        drain()

        assertEquals(SubscriptionState.Ready(listOf(movies)), vm.loadState.value)
        assertEquals(listOf(movies), vm.relationsWithSource.value)
        assertEquals(
            listOf<SubscriptionState<List<SyncRelationWithSource>>>(
                SubscriptionState.Loading, SubscriptionState.Ready(listOf(movies))
            ),
            observed.takeLast(2)
        )
        assertEquals(1, observed.count { it == SubscriptionState.Failed })
    }

    @Test
    fun `retry after a successful load re-queries the repository and replaces the list`() = runTest(scheduler) {
        val subscriptions = AtomicInteger(0)
        serveFlow {
            emit(if (subscriptions.incrementAndGet() == 1) listOf(movies) else listOf(movies, shows))
        }
        val vm = SyncRelationListViewModel(syncRelationRepository)
        val observed = mutableListOf<SubscriptionState<List<SyncRelationWithSource>>>()
        collectAndSettle(vm, observed)
        assertEquals(listOf(movies), vm.relationsWithSource.value)

        vm.retry()
        drain()

        assertEquals(2, flowRequests.get())
        assertEquals(SubscriptionState.Ready(listOf(movies, shows)), vm.loadState.value)
        assertEquals(listOf(movies, shows), vm.relationsWithSource.value)
        // 第二次尝试不产生失败态；StateFlow 会合并同一轮里紧挨着的 Loading→Ready，
        // 可观察到的最后一个值就是新数据（旧列表被整体替换而非追加）。
        assertTrue(observed.none { it == SubscriptionState.Failed })
        assertEquals(SubscriptionState.Ready(listOf(movies, shows)), observed.last())
    }

    @Test
    fun `empty relation list is Ready with empty data and not a failure`() = runTest(scheduler) {
        serveFlow { emit(emptyList<SyncRelationWithSource>()) }
        val vm = SyncRelationListViewModel(syncRelationRepository)

        collectAndSettle(vm)

        assertEquals(1, flowRequests.get())
        assertEquals(SubscriptionState.Ready(emptyList<SyncRelationWithSource>()), vm.loadState.value)
        assertEquals(emptyList<SyncRelationWithSource>(), vm.relationsWithSource.value)
        assertFalse(vm.loadState.value is SubscriptionState.Failed)
    }

    @Test
    fun `later emissions from the repository flow are forwarded to the list`() = runTest(scheduler) {
        val revisions = MutableSharedFlow<List<SyncRelationWithSource>>()
        serveFlow { revisions.collect { emit(it) } }
        val vm = SyncRelationListViewModel(syncRelationRepository)
        val observed = mutableListOf<SubscriptionState<List<SyncRelationWithSource>>>()
        collectAndSettle(vm, observed)
        assertTrue(observed.all { it == SubscriptionState.Loading })

        revisions.emit(listOf(shows))
        drain()
        assertEquals(listOf(shows), vm.relationsWithSource.value)

        revisions.emit(emptyList<SyncRelationWithSource>())
        drain()
        assertEquals(emptyList<SyncRelationWithSource>(), vm.relationsWithSource.value)
        assertEquals(SubscriptionState.Ready(emptyList<SyncRelationWithSource>()), vm.loadState.value)
        // 同一订阅持续转发：仓库流只被请求一次，不会每次发射都重新订阅。
        assertEquals(1, flowRequests.get())
    }

    /** 每次仓库流被请求时计数 +1，并返回一个按 [build] 构造的新冷流。 */
    private fun serveFlow(build: suspend FlowCollector<List<SyncRelationWithSource>>.() -> Unit) {
        every { syncRelationRepository.getAllWithSourceFlow() } answers {
            flowRequests.incrementAndGet()
            flow(build)
        }
    }

    /** Collects [SyncRelationListViewModel.relationsWithSource]（激活两个 Lazily 共享流）并排空调度器。 */
    private fun TestScope.collectAndSettle(
        vm: SyncRelationListViewModel,
        observed: MutableList<SubscriptionState<List<SyncRelationWithSource>>> = mutableListOf(),
    ) {
        backgroundScope.launch { vm.relationsWithSource.collect { } }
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
