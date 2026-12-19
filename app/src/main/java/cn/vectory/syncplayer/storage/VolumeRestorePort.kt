package cn.vectory.syncplayer.storage

/**
 * 供 MediaContentProvider 在卷不可达时触发恢复的窄契约，实现方为双卷端口
 * （`DualVolumeSyncStoragePort`，与同步端口共享同一个 @Singleton 实例）。
 *
 * provider 只需关心「卷现在是否可用」与「不可用时触发一次启动恢复」，
 * 因此直接依赖 storage 的本契约，而不经同步端口。
 */
interface VolumeRestorePort {
    fun isVolumeAvailable(volumeId: String): Boolean

    suspend fun restoreVolumesAtStartup()
}
