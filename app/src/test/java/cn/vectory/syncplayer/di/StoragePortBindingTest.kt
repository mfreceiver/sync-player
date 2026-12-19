package cn.vectory.syncplayer.di

import cn.vectory.syncplayer.sync.DualVolumeSyncStoragePort
import io.mockk.mockk
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * 存储端口的两条契约视图必须指向同一个实例：provider 的卷恢复（`VolumeRestorePort`）
 * 只有作用在 sync 实际写入的那个端口上才有意义。
 */
class StoragePortBindingTest {

    @Test
    fun `both contract views resolve to the same singleton instance`() {
        val port = mockk<DualVolumeSyncStoragePort>()

        assertSame(port, SyncModule.provideSyncStoragePort(port))
        assertSame(port, SyncModule.provideVolumeRestorePort(port))
        assertSame(
            SyncModule.provideSyncStoragePort(port),
            SyncModule.provideVolumeRestorePort(port)
        )
    }
}
