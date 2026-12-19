package cn.vectory.syncplayer

import android.app.Application
import android.util.Log
import cn.vectory.syncplayer.di.StorageBootstrap
import cn.vectory.syncplayer.security.AppLockManager
import cn.vectory.syncplayer.storage.VolumeReadiness
import cn.vectory.syncplayer.sync.SyncStoragePort
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.security.Security
import javax.inject.Inject
import javax.inject.Provider

@HiltAndroidApp
class SyncPlayerApp : Application() {
    @Inject lateinit var appLockManager: AppLockManager

    @Inject lateinit var syncStoragePort: Provider<SyncStoragePort>
    @Inject lateinit var storageBootstrap: StorageBootstrap
    @Inject lateinit var volumeReadiness: VolumeReadiness

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        registerX25519Aliases()
        appLockManager.register()
        initStorage()
    }

    /**
     * v2 启动存储初始化：确保 storage_dataset 单行存在（datasetId 是外部卷路径成分，
     * 缺行时外部写入 fail-closed）。失败不影响启动——下次启动再试；期间外部下载
     * 会因 datasetIdSource 抛错而失败（安全方向）。
     */
    private fun initStorage() {
        appScope.launch {
            // The readiness gate must open whatever happens below (a failing provider, a
            // cancelled bootstrap): MediaContentProvider waits on it before touching a card.
            try {
                try {
                    storageBootstrap.ensureDatasetId()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "storage bootstrap skipped: ${e.javaClass.simpleName}")
                }
                try {
                    syncStoragePort.get().restoreVolumesAtStartup()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "volume restoration skipped: ${e.javaClass.simpleName}")
                }
            } finally {
                volumeReadiness.finishFirstAttempt()
            }
        }
    }

    /**
     * Android Conscrypt 注册的算法名是 "XDH"，而 SSHJ 硬编码查找 "X25519"。
     * 通过 JCA 标准别名机制将 "X25519" 映射到 "XDH"，让 SSHJ 的 Curve25519
     * 密钥交换能正常使用 Conscrypt 的实现。
     */
    private companion object {
        private const val TAG = "SyncPlayerApp"
    }

    private fun registerX25519Aliases() {
        for (provider in Security.getProviders()) {
            if (provider.getService("KeyPairGenerator", "XDH") != null) {
                provider.put("Alg.Alias.KeyPairGenerator.X25519", "XDH")
                provider.put("Alg.Alias.KeyAgreement.X25519", "XDH")
                provider.put("Alg.Alias.KeyFactory.X25519", "XDH")
                break
            }
        }
    }
}
