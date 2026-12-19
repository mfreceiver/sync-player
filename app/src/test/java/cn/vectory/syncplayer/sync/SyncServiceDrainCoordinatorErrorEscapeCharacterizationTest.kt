package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Q1 对照：服务观测（`docs/specs/sync.md`「收尾断开规则」的服务观测一侧）。
 *
 * 对象：`SyncServiceDrainCoordinator.drainLoop` 在 `catch (e: Exception)` 之后还有一层
 * `catch (e: Throwable)`（SyncServiceDrainCoordinator.kt:199）。从 `consumeRun(key)` 逃出的 `Error`
 * 在这一层被包成 `SyncException(UNKNOWN, SCAN, cause = Error)` 交给 `onPassFailed`，随后按
 * 「无任务」路径武装停服，循环继续。协调器自己不参与收尾：协程的未捕获异常处理器收不到它、
 * 循环不终结、已出队的 key 不会被它弃置（回执与清行由引擎的出口边界完成）、之后的停止请求
 * 落在已出队的 key 上，被拒绝且不弃置任何东西。
 *
 * 装配沿用 [SyncServiceDrainCoordinatorTest] 的约定（协调器跑在后台域的 StandardTestDispatcher 上），
 * 并照生产接线 SyncService.kt:78 让 `consumeRun` 经 `withContext(io)` 切出再回来。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncServiceDrainCoordinatorErrorEscapeCharacterizationTest {

    private companion object {
        // 与生产 SyncService 常量同步：NO_TASK=500 / SYNC=1500
        const val NO_TASK_DELAY_MS = 500L
        const val SYNC_DELAY_MS = 1500L
    }

    /** 测试专用 Error：只用来模拟越过 `catch (e: Exception)` 的 Throwable。 */
    private class EngineBoom : Error("q1-escape")

    private class Harness(
        scope: CoroutineScope,
        io: CoroutineDispatcher,
        consumeRun: suspend (RunKey) -> Pair<PendingSyncTask?, Boolean>,
    ) {
        val consumedRuns = mutableListOf<RunKey>()
        val abandonedRuns = mutableListOf<RunKey>()
        val passFailures = mutableListOf<Pair<Long, Exception>>()
        val armed = mutableListOf<Pair<Long, Long>>()
        val uncaught = mutableListOf<Throwable>()
        var eligibleStops = 0

        val coordinator = SyncServiceDrainCoordinator(
            scope = scope + CoroutineExceptionHandler { _, e -> uncaught.add(e) },
            consumeAndExecute = { null to false },
            consumeRun = { key ->
                withContext(io) {
                    consumedRuns.add(key)
                    consumeRun(key)
                }
            },
            cancelQueuedRun = { abandonedRuns.add(it) },
            cancelStop = {},
            armStop = { delayMs, token -> armed.add(delayMs to token) },
            onEligibleStop = { eligibleStops++ },
            onForcedStop = { error("FORCED 停服不在本场景内") },
            // 生产：!hadTask -> NO_TASK；hadTask 且引擎已不在运行 -> SYNC。
            stopDelayForPass = { hadTask -> if (hadTask) SYNC_DELAY_MS else NO_TASK_DELAY_MS },
            onPassFailed = { relationId, e -> passFailures.add(relationId to e) },
        )
    }

    private fun kotlinx.coroutines.test.TestScope.harness(
        consumeRun: suspend (RunKey) -> Pair<PendingSyncTask?, Boolean>,
    ) = Harness(
        scope = backgroundScope + StandardTestDispatcher(testScheduler),
        io = StandardTestDispatcher(testScheduler, name = "io"),
        consumeRun = consumeRun,
    )

    @Test
    fun `an Error escaping a keyed pass is absorbed reported as UNKNOWN and ends in the no-task stop`() = runTest {
        val boom = EngineBoom()
        val h = harness { throw boom }
        val key = RunKey(1)

        h.coordinator.onSyncRequested(key)
        runCurrent()

        assertEquals(listOf(key), h.consumedRuns)
        assertTrue("协调器不弃置已出队的 key：收尾由引擎的出口边界完成", h.abandonedRuns.isEmpty())
        val (relationId, reported) = h.passFailures.single()
        assertEquals(1L, relationId)
        val failure = reported as SyncException
        assertEquals(SyncErrorCode.UNKNOWN, failure.code)
        assertEquals(SyncOperation.SCAN, failure.operation)
        assertSame(boom, failure.cause)
        assertEquals(listOf(NO_TASK_DELAY_MS), h.armed.map { it.first })
        assertEquals(0, h.eligibleStops)
        assertTrue("没有到达协程的未捕获异常处理器", h.uncaught.isEmpty())
        assertTrue("循环没有终结", h.coordinator.isDraining)

        // 500ms 无任务停服到期：走 ELIGIBLE 停服出口（生产：stopSelfResult）。
        h.coordinator.stopTimerFired(h.armed.single().second)
        assertEquals(1, h.eligibleStops)
    }

    @Test
    fun `a stop requested after the escape is refused and abandons nothing`() = runTest {
        val boom = EngineBoom()
        val h = harness { throw boom }
        val key = RunKey(1)
        h.coordinator.onSyncRequested(key)
        runCurrent()

        assertFalse(h.coordinator.onCancelRequested(key))

        assertTrue(h.abandonedRuns.isEmpty())
        assertEquals(1, h.passFailures.size)
        assertEquals(0, h.eligibleStops)
    }

    @Test
    fun `the loop keeps draining and a new key for the same relation is consumed after the escape`() = runTest {
        var first = true
        val h = harness { key ->
            if (first) {
                first = false
                throw EngineBoom()
            }
            taskFor(key.relationId) to true
        }
        val escaped = RunKey(1)
        val again = RunKey(1)

        h.coordinator.onSyncRequested(escaped)
        runCurrent()
        h.coordinator.onSyncRequested(again)
        runCurrent()

        assertEquals(listOf(escaped, again), h.consumedRuns)
        assertEquals(1, h.passFailures.size)
        assertEquals(listOf(NO_TASK_DELAY_MS, SYNC_DELAY_MS), h.armed.map { it.first })
        // 第一枚停服令牌已被新请求作废。
        h.coordinator.stopTimerFired(h.armed.first().second)
        assertEquals(0, h.eligibleStops)
    }

    private fun taskFor(rel: Long) = PendingSyncTask(
        relationId = rel,
        relationName = "rel-$rel",
        localBasePath = "videos",
        toDownload = emptyList(),
        toDelete = emptyList(),
    )
}
