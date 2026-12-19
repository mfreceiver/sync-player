package cn.vectory.syncplayer.domain.sync

import cn.vectory.syncplayer.sync.SyncConfigurationWrites
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 配置写门契约（经接口访问真实实现 [SyncConfigurationWrites]）：
 * 成功 / 失败 / 取消的写入都必须推进 revision 恰好一次，读方据此判断配置是否变过。
 */
class SyncConfigurationGateTest {

    private val gate: SyncConfigurationGate = SyncConfigurationWrites

    @Test
    fun `completed write advances the revision exactly once`() = runTest {
        val before = gate.revision

        gate.write { }

        assertEquals(before + 1, gate.revision)
    }

    @Test
    fun `failed write still advances the revision and rethrows`() = runTest {
        val before = gate.revision

        val thrown = runCatching { gate.write { throw IllegalStateException("boom") } }.exceptionOrNull()

        assertTrue(thrown is IllegalStateException)
        assertEquals(before + 1, gate.revision)
    }

    @Test
    fun `cancelled write still advances the revision`() = runTest {
        val before = gate.revision
        val entered = CompletableDeferred<Unit>()
        val writer = async { gate.write { entered.complete(Unit); awaitCancellation() } }
        entered.await()

        writer.cancel()
        val thrown = runCatching { writer.await() }.exceptionOrNull()

        assertTrue(thrown is CancellationException)
        assertEquals(before + 1, gate.revision)
    }
}
