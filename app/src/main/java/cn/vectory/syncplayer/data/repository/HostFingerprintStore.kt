package cn.vectory.syncplayer.data.repository

import kotlinx.coroutines.flow.StateFlow

/** 条件清除已信任指纹的结果：区分已清除、被替代指纹替换、记录已移除。 */
enum class HostFingerprintForgetResult {
    CLEARED,
    REPLACED,
    ALREADY_REMOVED,
}

/**
 * TOFU 指纹信任库的窄读契约：data 层只读取/遗忘已信任的指纹，不依赖 SFTP 适配器
 * （端口在 data 侧定义，由 `sync.sftp` 的主机密钥校验器实现）。
 *
 * [trustStoreChanges] 在信任库变更（首次信任 / 遗忘）时发射单调递增的计数。
 */
interface HostFingerprintStore {
    fun readFingerprint(host: String, port: Int): HostFingerprint?

    fun forget(host: String, port: Int)

    fun forgetIfMatches(confirmed: HostFingerprint): HostFingerprintForgetResult

    val trustStoreChanges: StateFlow<Long>
}
