package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.debug.DebugLogger
import kotlinx.coroutines.CancellationException

/**
 * 收尾边界（ADR-031，`ARCHITECTURE.md` 不变量 14，`docs/specs/sync.md`「收尾断开规则」）：
 * 除首个 [Error] 可以接任外，资源收尾（断开连接、关闭客户端）不遮蔽正在传播的异常。
 * 无共享状态——每次调用的 primary 只存在于当前栈帧，调用点提供处理块、收尾块与安全日志标签。
 *
 * ## 什么是在飞（primary）
 * 进入收尾时，若删去这次收尾，调用方本来会收到哪个异常对象，它就是 primary：可以是 [CancellationException]、
 * SyncException、其他普通异常或 [Error]。进入 catch 只表示开始处理；只有失败处理器**正常返回**，原失败才在
 * [handling] 处被转成返回值。已经处理的异常不跨动作、尝试或 lane 继承。
 *
 * ## 处理一个尚未完成转换的失败（[handling]）
 *  - 处理块抛普通异常 ⇒ 原 [reason] 继续传播，新异常挂为它的 suppressed（调用方仍可读原错误码）；
 *  - 处理块抛 [CancellationException] 且原失败是普通异常 ⇒ 中止转换，取消接任，原失败挂在它下面；
 *    原失败自身就是取消时，处理块抛出的非 [Error] 异常挂在原取消下；
 *  - 任何一方是 [Error] ⇒ 最早的 [Error] 胜出，其余挂在它下面；
 *  - 同一实例不做自我抑制；原失败已有的 suppressed 树原样保留，日志不得展开它。
 *    「同一实例」只比较**单次合流**的两个对象：不跨合流去重（同一个对象可以在 suppressed 里重复出现，
 *    如 `S[O, O]`），也不检测 suppressed 环——调用方不得让两个异常互相 suppressed。
 *
 * ## 收尾（[finish] / [withCleanup]）
 *  - 有 primary 时，除后来的**首个** [Error] 可以接任外 primary 胜出（包括「正在外抛的普通异常 + 断开取消」）。
 *    有竞争才按发生顺序追加 suppressed，这条路径不另记断开 WARN。
 *  - 没有 primary 时：断开的取消 / [Error] 原样抛出；普通异常尝试写一次安全 WARN，日志后端正常返回或
 *    抛普通异常时保留返回值，抛取消 / [Error] 时由它携带关闭失败逃出（`docs/specs/sync.md`「收尾断开规则」第 3 条）。
 *    运行取消与断开自身抛出的取消来源不同，调用方不能单凭见到取消就取消整个 worker scope。
 *
 * 安全 WARN 只格式化固定标签、异常类别与错误码（[SyncSafeLog.failure]）：不含 message / path / 主机名，
 * 不展开 suppressed 树。WARN 后端自身失败只尝试一次：普通异常 ⇒ 放弃这一条记录；取消 / [Error] ⇒ 传播，
 * 并把原断开异常挂为它的 suppressed。
 *
 * 只用 `runCatching` 取异常，不新增 `catch (Throwable)` / `catch (Error)` 字面捕获。捕获、选择、记录与重抛
 * 之间没有挂起调用；真正的挂起清理只在 [withCleanup] 的 finally 或显式处理器内。块参数非 inline
 * （编译器禁止裸非局部 return）。多个必须尝试的收尾按资源所有权嵌套；已选定重试或丢弃时直接调用
 * [finish] 并传 `primary = null`。
 */
internal object CleanupBoundary {

    private const val TAG = "SyncEngine"

    /**
     * 包住**整个**失败处理分支（诊断、发布、快照、结果构造都在内）。
     * [reason] 是正在处理的主体失败；只有本方法的调用方可以把它转成返回值：
     *  - [block] 正常返回 ⇒ 交回它的值（[reason] 是取消时除外：原取消照常重抛）；
     *  - [block] 抛出 ⇒ 按类 KDoc 的规则合流后抛出胜出的那一个。
     */
    suspend fun <T> handling(reason: Throwable, block: suspend () -> T): T {
        val value = runCatching { block() }.getOrElse { throw winner(reason, it, handling = true) }
        if (reason is CancellationException) throw reason
        return value
    }

    /**
     * 收尾：[close] 逃出的异常与正在传播的 [primary] 合流（见类 KDoc）。
     * [primary] 为 null 表示没有在飞异常——此时断开的取消 / Error 原样传播，普通失败经 [safeWarnOnce]
     * 尝试记一次 WARN，日志后端正常返回或抛普通异常时保留返回值，抛取消 / Error 时由它携带关闭失败逃出
     * （`docs/specs/sync.md`「收尾断开规则」第 3 条）。
     */
    suspend fun finish(primary: Throwable?, label: String, close: suspend () -> Unit) {
        val later = runCatching { close() }.exceptionOrNull() ?: return
        if (primary != null) throw winner(primary, later, handling = false)
        if (later !is Exception || later is CancellationException) throw later
        safeWarnOnce(label, later)
    }

    /**
     * 在 [body] 外围记下真正逃出的对象，finally 里经 [finish] 与 [close] 合流。
     * 块内提前正常结束（带标签的 return）同样会走收尾。
     */
    suspend fun <T> withCleanup(label: String, close: suspend () -> Unit, body: suspend () -> T): T {
        var escaping: Throwable? = null
        try {
            return runCatching { body() }.getOrElse {
                escaping = it
                throw it
            }
        } finally {
            finish(escaping, label, close)
        }
    }

    /**
     * [first] 是更早的异常，[next] 是其后抛出的异常；[handling] 为 true 表示 [first] 正由一个失败处理器转换
     * （普通业务失败的转换可以被处理器的取消中止），为 false 表示已经进入收尾（只有后来的 Error 可以接任）。
     * `when` 分支按书写顺序匹配；败者挂为胜者的 suppressed，同一实例不做自我抑制（只比较本次合流的
     * 两个对象，见类 KDoc）。
     */
    private fun winner(first: Throwable, next: Throwable, handling: Boolean): Throwable {
        if (first === next) return first
        val promote = when {
            first is Error -> false
            next is Error -> true
            handling && next is CancellationException && first is Exception &&
                first !is CancellationException -> true
            else -> false
        }
        if (promote) {
            next.addSuppressed(first)
            return next
        }
        first.addSuppressed(next)
        return first
    }

    /**
     * 没有在飞异常时，断开的普通失败只尝试写一次安全 WARN（固定标签 + 异常类别 + 错误码）。
     * WARN 后端自身失败只尝试一次：普通异常 ⇒ 放弃这一条记录，返回值照常保留；取消 / Error ⇒ 传播，
     * 并把原断开异常挂为它的 suppressed（日志记录正是这个断开失败的处理步骤，故按 [handling] 合流）。
     */
    private fun safeWarnOnce(label: String, disconnectFailure: Throwable) {
        val backendFailure = runCatching {
            DebugLogger.w(TAG, SyncSafeLog.failure(label, disconnectFailure))
        }.exceptionOrNull() ?: return
        if (backendFailure is Exception && backendFailure !is CancellationException) return
        throw winner(disconnectFailure, backendFailure, handling = true)
    }
}
