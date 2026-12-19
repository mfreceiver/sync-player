package cn.vectory.syncplayer.di

import android.content.Context
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.data.repository.HostFingerprintStore
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.sync.sftp.SyncPlayerHostKeyVerifier
import io.mockk.every
import io.mockk.mockk
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * TOFU 信任库端口的绑定保持"逐次 fail-closed"：适配器构造会校验信任库，绑定必须把构造推迟到
 * 首次使用，仓库（进程启动即创建的 @Singleton）不会因损坏的信任库在装配时崩溃。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class HostFingerprintStoreBindingTest {

    private val dir = Files.createTempDirectory("di-host-fingerprint").toFile()

    @Test
    fun unreadableTrustStoreIsRejectedPerReadNotAtProvisioning() {
        dir.resolve("known_hosts.properties").writeText("scrambled")
        val store: HostFingerprintStore = SyncModule.provideHostFingerprintStore(context())
        val read = assertThrows(SyncException::class.java) { store.readFingerprint("h", 22) }
        assertEquals(SyncErrorCode.ACCESS_DENIED, read.code)
        assertThrows(SyncException::class.java) { store.forget("h", 22) }
        assertSame(SyncPlayerHostKeyVerifier.trustStoreChanges, store.trustStoreChanges)
    }

    @Test
    fun storeIsReReadOnceTrustStoreBecomesReadable() {
        dir.resolve("known_hosts.properties").writeText("scrambled")
        val store = SyncModule.provideHostFingerprintStore(context())
        assertThrows(SyncException::class.java) { store.readFingerprint("h", 22) }

        dir.resolve("known_hosts.properties").delete()

        assertNull(store.readFingerprint("h", 22))
    }

    private fun context(): Context = mockk { every { filesDir } returns dir }
}
