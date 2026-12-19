package cn.vectory.syncplayer.domain.sync

import kotlinx.coroutines.sync.Mutex

/**
 * 配置写门契约：源 / 关系 / 移除根等配置写入方在拿各自仓库锁之前先进入此门；
 * 写完成（含失败 / 取消）后推进 [revision]，读方用 revision 判断配置是否变过。
 *
 * 纯契约，仅依赖 [Mutex]；实现在同步引擎侧，经 DI 与引擎共用同一个进程级实例。
 */
interface SyncConfigurationGate {
    val mutex: Mutex

    val revision: Long

    suspend fun <T> write(block: suspend () -> T): T
}
