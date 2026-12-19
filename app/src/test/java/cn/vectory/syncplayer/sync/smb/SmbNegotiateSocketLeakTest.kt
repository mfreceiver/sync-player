package cn.vectory.syncplayer.sync.smb

import android.content.Context
import android.util.Log
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * S14 回归用例：真实 loopback TCP 连接经真实 jcifs-ng 2.1.10 验证协商阶段失败（C2）与
 * 协商挂起取消（B）后的底层客户端 TCP socket 释放。
 *
 * 历史背景：未修复前，jcifs-ng 2.1.10 的 `SmbTransportImpl` 持有 `private Socket socket`，
 * 协商失败（`state=4`）或取消/超时退出后，`Transport.disconnect(hard, inUse)` 跳过 `doDisconnect()`
 * 且 `SmbTransportPoolImpl.close()` 会先移出标记 `toRemove` 的失败传输，导致 C2 残留 `CLOSE_WAIT`、
 * B 残留 `ESTABLISHED` 直到 GC。
 *
 * 现行行为（ADR-037）：默认工厂通过 `SmbConnectContext` 记录协商失败回调淘汰的 transport，
 * 并在 `close()` 尝试完库关闭后按归属、断连状态与发布门补关底层打开的 socket；两条用例均应为绿。
 *
 * 不含 `Assume`：`/proc/self/fd` 与所需 TCP 表不可读时显式失败，绝不跳过或计作释放通过。
 * 只断言异常类型、枚举与内核 socket 计数，不断言用户文案。
 */
class SmbNegotiateSocketLeakTest {

    private val context = mockk<Context>(relaxed = true)

    @Before
    fun setUp() {
        stubOnlineNetwork(context)
        mockkStatic(Log::class)
        every { Log.w(any<String>(), any<String>()) } returns 0
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
    }

    private fun loopbackSource(port: Int) = SyncSource(
        name = "loopback-smb",
        protocol = SyncProtocol.SMB,
        host = "127.0.0.1",
        port = port,
        username = "u",
        password = "p"
    )

    @Test
    fun `c2 negotiate immediate close releases client tcp socket without waiting for GC`() = runBlocking {
        LoopbackTcpServer.immediateClose().use { server ->
            val baseline = ProcNetSocketProbe.requireClientSocketsToLoopbackPort(server.port).sockets.size
            val client = SmbFileClient(context)

            val failure = runCatching {
                client.connect(loopbackSource(server.port), "/")
            }.exceptionOrNull()

            server.requireNegotiateRead()
            assertTrue("expected SyncException, got ${failure?.javaClass}", failure is SyncException)
            val syncFailure = failure as SyncException
            assertEquals(SyncOperation.CONNECT, syncFailure.operation)
            // Error code classification for handshake-stage peer close is pinned by S13 tests;
            // this loopback regression decouples from the legacy UNKNOWN code and asserts socket release.

            val remaining = ProcNetSocketProbe.requireSocketsAtMost(
                remotePort = server.port,
                maxCount = baseline,
                timeoutMs = 500L
            )
            assertTrue(
                "expected client socket count <= $baseline after negotiate failure, " +
                    "but leaked ${remaining.sockets.size} socket(s): ${remaining.sockets}",
                remaining.sockets.size <= baseline
            )
        }
    }

    @Test
    fun `b stalled negotiate cancellation releases client tcp socket without waiting for GC`() {
        LoopbackTcpServer.silentAfterNegotiate().use { server ->
            val baseline = ProcNetSocketProbe.requireClientSocketsToLoopbackPort(server.port).sockets.size
            val client = SmbFileClient(context)
            val parentJob = Job()
            val scope = CoroutineScope(parentJob + Dispatchers.Default)
            val terminal = CompletableDeferred<Throwable?>()

            try {
                scope.launch {
                    try {
                        client.connect(loopbackSource(server.port), "/")
                        terminal.complete(null)
                    } catch (t: Throwable) {
                        terminal.complete(t)
                    }
                }

                server.requireNegotiateRead()
                val liveWhileStalled = ProcNetSocketProbe.requireClientSocketsToLoopbackPort(server.port)
                assertEquals(
                    "expected 1 live client socket to silent loopback server before cancel: $liveWhileStalled",
                    baseline + 1,
                    liveWhileStalled.sockets.size,
                )

                // Server stays silent (open, sending no bytes) while cancellation and socket sampling complete.
                parentJob.cancel()

                // jcifs Transport.connect waits responseTimeout (5s) + cleanupThread join (5s) ≈ 10s.
                val failure = try {
                    runBlocking { withTimeout(20_000L) { terminal.await() } }
                } catch (e: TimeoutCancellationException) {
                    throw AssertionError("connect did not terminate within 20s after cancellation", e)
                }

                assertTrue(
                    "expected CancellationException after cancel, got ${failure?.javaClass}",
                    failure is CancellationException
                )

                val remaining = ProcNetSocketProbe.requireSocketsAtMost(
                    remotePort = server.port,
                    maxCount = baseline,
                    timeoutMs = 500L
                )
                assertTrue(
                    "expected client socket count <= $baseline after stalled negotiate cancellation, " +
                        "but leaked ${remaining.sockets.size} socket(s): ${remaining.sockets}",
                    remaining.sockets.size <= baseline
                )
            } finally {
                parentJob.cancel()
            }
        }
    }
}
