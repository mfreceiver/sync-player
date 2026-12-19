package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.debug.DebugLogger
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import org.junit.runners.Parameterized.Parameters

/**
 * 共用收尾边界（`CleanupBoundary`）的两张衔接表（设计稿《astra-cleanup》§5，ADR-031）。
 *
 * 一格 = 主体失败 B × 逃出处理器的失败 H × 收尾失败 K，共 5 × 4 × 4 = 80 组，全部由本类生成。
 * B：无 / 取消 C₁ / 带码业务异常 S₁ / 其他普通异常 O₁ / Error E₁；H：无 / C₂ / O₂ / E₂；
 * K：无 / C₃ / O₃ / E₃。先查第一张表得到交给收尾的 P，再把 P 带入第二张表。
 *
 * 期望值是**逐格手写**的两张表（[handoff] / [verdict]），不由规则推导，所以它们是契约而不是实现的镜像。
 * 每格断言：向外抛出的异常身份、suppressed 的层级与顺序、返回值 / 结果、close 调用次数、WARN 条数，
 * 以及处理器与成功簿记各自被进入的次数。不涉及任何用户文案。
 */
@RunWith(Parameterized::class)
class CleanupBoundaryTest(private val body: Body, private val escape: Escape, private val close: Close) {

    @Before
    fun resetLog() = DebugLogger.clear()

    @Test
    fun `the cell of the two tables holds`() = runTest {
        val failures = Failures()
        val calls = Calls()
        val cell = "B=$body H=$escape K=$close"
        val outcome = runCatching { entry(body, escape, close, failures, calls) }
        val expected = verdict(handoff(body, escape, failures), close, failures)

        when (expected) {
            is Verdict.Returned -> {
                assertNull(cell, outcome.exceptionOrNull())
                assertEquals(cell, expected.value, outcome.getOrThrow())
            }
            is Verdict.Escaped -> {
                assertNotNull(cell, outcome.exceptionOrNull())
                val actual = outcome.exceptionOrNull()!!
                assertSame(cell, expected.tree.thrown, actual)
                assertTree(cell, expected.tree, actual)
            }
        }

        assertEquals(cell, 1, calls.close)
        assertEquals(cell, if (body == Body.NONE) 0 else 1, calls.handler)
        assertEquals(cell, if (body == Body.NONE) 1 else 0, calls.publish)

        val warnings = DebugLogger.snapshot().filter { it.level == DebugLogger.Level.WARN }
        assertEquals(cell, expected.warns, warnings.size)
        warnings.forEach { warning ->
            // 安全日志：固定标签 + 类别 + 错误码；不带入任何异常的 message，也不展开 suppressed 树。
            assertSame(TAG, warning.tag)
            assertEquals(cell, true, warning.message.startsWith(LABEL))
            assertEquals(cell, false, warning.message.contains("message"))
        }
    }

    /** 入口替身：主体 → 处理器（可把失败转成结果）→ 收尾，与扫描入口同形。 */
    private suspend fun entry(body: Body, escape: Escape, close: Close, f: Failures, calls: Calls): String =
        CleanupBoundary.withCleanup(LABEL, {
            calls.close++
            close.failure(f)?.let { throw it }
        }) {
            val reason = runCatching { body.failure(f)?.let { throw it } }.exceptionOrNull()
            if (reason == null) {
                calls.publish++
                escape.failure(f)?.let { throw it }
                BODY_VALUE
            } else {
                calls.handler++
                CleanupBoundary.handling(reason) {
                    escape.failure(f)?.let { throw it }
                    converted(reason)
                }
            }
        }

    companion object {

        private const val LABEL = "SCAN disconnect"
        private const val TAG = "SyncEngine"
        private const val BODY_VALUE = "body value"

        @JvmStatic
        @Parameters(name = "{index}: body={0} escape={1} close={2}")
        fun cells(): List<Array<Any>> = Body.entries.flatMap { body ->
            Escape.entries.flatMap { escape ->
                Close.entries.map { close -> arrayOf<Any>(body, escape, close) }
            }
        }

        /** 处理器交回的结果：带原错误码（业务异常），或 Error 的 FAILED 兜底标记。 */
        private fun converted(reason: Throwable): String =
            "converted:${(reason as? SyncException)?.code}:${reason is Error}"

        /** 期望的异常树：根 + 按序的 suppressed（逐层展开）。 */
        private class Node(val thrown: Throwable, val suppressed: List<Node> = emptyList()) {
            constructor(thrown: Throwable, single: Node) : this(thrown, listOf(single))

            operator fun plus(later: Node) = Node(thrown, suppressed + later)
        }

        private fun assertTree(cell: String, expected: Node, actual: Throwable) {
            assertSame(cell, expected.thrown, actual)
            assertEquals(cell, expected.suppressed.size, actual.suppressed.size)
            expected.suppressed.zip(actual.suppressed).forEach { (node, thrown) ->
                assertTree(cell, node, thrown)
            }
        }

        /** 第一张表的一格：交给收尾的东西——入口正常返回的值，或继续传播的异常。 */
        private sealed interface Handoff {
            data class Value(val value: String) : Handoff
            data class InFlight(val tree: Node) : Handoff
        }

        /** 第二张表的一格：入口最终返回的值 / 逃出的异常，以及断开 WARN 条数。 */
        private sealed interface Verdict {
            val warns: Int
            data class Returned(val value: String, override val warns: Int) : Verdict
            data class Escaped(val tree: Node, override val warns: Int) : Verdict
        }

        // ---- 第一张表：B × H → P。逐格手写。 ----

        private fun handoff(body: Body, escape: Escape, f: Failures): Handoff = when (body) {
            Body.NONE -> successRow(escape, f)
            Body.CANCELLATION -> cancellationRow(escape, f)
            Body.BUSINESS -> businessRow(escape, f)
            Body.ORDINARY -> ordinaryRow(escape, f)
            Body.ERROR -> fallbackRow(escape, f)
        }

        /** 无主体失败：没有处理器，H 是成功簿记 / 发布自己逃出的失败，它自己成为 primary。 */
        private fun successRow(escape: Escape, f: Failures): Handoff = when (escape) {
            Escape.NONE -> Handoff.Value(BODY_VALUE)
            Escape.CANCELLATION -> Handoff.InFlight(Node(f.c2))
            Escape.ORDINARY -> Handoff.InFlight(Node(f.o2))
            Escape.ERROR -> Handoff.InFlight(Node(f.e2))
        }

        /** 取消处理：处理器允许返回值，但原取消照常重抛；后来的 Error 接任。 */
        private fun cancellationRow(escape: Escape, f: Failures): Handoff = when (escape) {
            Escape.NONE -> Handoff.InFlight(Node(f.c1))
            Escape.CANCELLATION -> Handoff.InFlight(Node(f.c1, Node(f.c2)))
            Escape.ORDINARY -> Handoff.InFlight(Node(f.c1, Node(f.o2)))
            Escape.ERROR -> Handoff.InFlight(Node(f.e2, Node(f.c1)))
        }

        /** 业务转换：处理器正常返回 ⇒ 带原码的结果；处理器取消 ⇒ 中止转换。 */
        private fun businessRow(escape: Escape, f: Failures): Handoff = when (escape) {
            Escape.NONE -> Handoff.Value(converted(f.s1))
            Escape.CANCELLATION -> Handoff.InFlight(Node(f.c2, Node(f.s1)))
            Escape.ORDINARY -> Handoff.InFlight(Node(f.s1, Node(f.o2)))
            Escape.ERROR -> Handoff.InFlight(Node(f.e2, Node(f.s1)))
        }

        /** 其他普通失败的业务转换：与业务异常同一形状。 */
        private fun ordinaryRow(escape: Escape, f: Failures): Handoff = when (escape) {
            Escape.NONE -> Handoff.Value(converted(f.o1))
            Escape.CANCELLATION -> Handoff.InFlight(Node(f.c2, Node(f.o1)))
            Escape.ORDINARY -> Handoff.InFlight(Node(f.o1, Node(f.o2)))
            Escape.ERROR -> Handoff.InFlight(Node(f.e2, Node(f.o1)))
        }

        /** 执行器指定的致命失败兜底：处理器正常返回 ⇒ FAILED 兜底；原 Error 压过处理器的取消与普通失败。 */
        private fun fallbackRow(escape: Escape, f: Failures): Handoff = when (escape) {
            Escape.NONE -> Handoff.Value(converted(f.e1))
            Escape.CANCELLATION -> Handoff.InFlight(Node(f.e1, Node(f.c2)))
            Escape.ORDINARY -> Handoff.InFlight(Node(f.e1, Node(f.o2)))
            Escape.ERROR -> Handoff.InFlight(Node(f.e1, Node(f.e2)))
        }

        // ---- 第二张表：P × K → 结果。逐格手写。 ----

        private fun verdict(handoff: Handoff, close: Close, f: Failures): Verdict = when (handoff) {
            is Handoff.Value -> returnedRow(handoff.value, close, f)
            is Handoff.InFlight ->
                if (handoff.tree.thrown is Error) errorRow(handoff.tree, close, f)
                else failureRow(handoff.tree, close, f)
        }

        /** 已返回值：收尾的取消 / Error 原样逃出，普通失败只记一次 WARN 并保留返回值。 */
        private fun returnedRow(value: String, close: Close, f: Failures): Verdict = when (close) {
            Close.NONE -> Verdict.Returned(value, warns = 0)
            Close.CANCELLATION -> Verdict.Escaped(Node(f.c3), warns = 0)
            Close.ORDINARY -> Verdict.Returned(value, warns = 1)
            Close.ERROR -> Verdict.Escaped(Node(f.e3), warns = 0)
        }

        /** 取消 / 普通 / 业务异常型 P：原异常胜出，收尾失败按序追加；唯有后来的 Error 接任。 */
        private fun failureRow(p: Node, close: Close, f: Failures): Verdict = when (close) {
            Close.NONE -> Verdict.Escaped(p, warns = 0)
            Close.CANCELLATION -> Verdict.Escaped(p + Node(f.c3), warns = 0)
            Close.ORDINARY -> Verdict.Escaped(p + Node(f.o3), warns = 0)
            Close.ERROR -> Verdict.Escaped(Node(f.e3, p), warns = 0)
        }

        /** Error 型 P：收尾的任何失败都挂在它下面（含后来的 Error）。 */
        private fun errorRow(p: Node, close: Close, f: Failures): Verdict = when (close) {
            Close.NONE -> Verdict.Escaped(p, warns = 0)
            Close.CANCELLATION -> Verdict.Escaped(p + Node(f.c3), warns = 0)
            Close.ORDINARY -> Verdict.Escaped(p + Node(f.o3), warns = 0)
            Close.ERROR -> Verdict.Escaped(p + Node(f.e3), warns = 0)
        }
    }
}

/** 一格用到的异常实例：下标 1 = 主体失败 B，2 = 逃出处理器的失败 H，3 = 收尾失败 K。 */
class Failures {
    val c1 = CancellationException("c1-message")
    val s1 = SyncException(SyncErrorCode.AUTHENTICATION_FAILED, SyncOperation.SCAN)
    val o1 = IllegalStateException("o1-message")
    val e1 = OutOfMemoryError("e1-message")
    val c2 = CancellationException("c2-message")
    val o2 = IllegalStateException("o2-message")
    val e2 = OutOfMemoryError("e2-message")
    val c3 = CancellationException("c3-message")
    val o3 = IllegalStateException("o3-message")
    val e3 = OutOfMemoryError("e3-message")
}

/** 主体失败 B：无 / 取消 / 带码业务异常 / 其他普通异常 / Error。 */
enum class Body(val failure: Failures.() -> Throwable?) {
    NONE({ null }),
    CANCELLATION({ c1 }),
    BUSINESS({ s1 }),
    ORDINARY({ o1 }),
    ERROR({ e1 }),
}

/** 逃出处理器的失败 H（主体成功时是成功簿记 / 发布自己逃出的失败）。 */
enum class Escape(val failure: Failures.() -> Throwable?) {
    NONE({ null }),
    CANCELLATION({ c2 }),
    ORDINARY({ o2 }),
    ERROR({ e2 }),
}

/** 收尾失败 K。 */
enum class Close(val failure: Failures.() -> Throwable?) {
    NONE({ null }),
    CANCELLATION({ c3 }),
    ORDINARY({ o3 }),
    ERROR({ e3 }),
}

/** 入口各步骤被进入的次数：close 恰好一次；处理器只在主体失败后进入；成功簿记只在主体成功后进入。 */
class Calls {
    var close = 0
    var handler = 0
    var publish = 0
}
