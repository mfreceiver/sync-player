package cn.vectory.syncplayer.di

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import cn.vectory.syncplayer.MainActivity
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.repository.HostFingerprint
import cn.vectory.syncplayer.data.repository.HostFingerprintForgetResult
import cn.vectory.syncplayer.data.repository.HostFingerprintStore
import cn.vectory.syncplayer.data.repository.UserPreferencesRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.data.local.dao.StorageDatasetDao
import cn.vectory.syncplayer.domain.sync.SyncConfigurationGate
import cn.vectory.syncplayer.domain.coroutines.IoDispatcher
import cn.vectory.syncplayer.storage.MediaFileStore
import cn.vectory.syncplayer.storage.VolumeReadiness
import cn.vectory.syncplayer.storage.VolumeRestorePort
import cn.vectory.syncplayer.storage.MediaVolumeRegistry
import cn.vectory.syncplayer.sync.ACTION_NAVIGATE_SYNC
import cn.vectory.syncplayer.sync.DualVolumeSyncStoragePort
import cn.vectory.syncplayer.sync.EXTRA_SYNC_RELATION_ID
import cn.vectory.syncplayer.sync.RemoteFileClientFactory
import cn.vectory.syncplayer.sync.SyncConfigurationWrites
import cn.vectory.syncplayer.sync.SyncContentIntentFactory
import cn.vectory.syncplayer.sync.SyncStoragePort
import cn.vectory.syncplayer.sync.sftp.SftpFileClient
import cn.vectory.syncplayer.sync.sftp.SyncPlayerHostKeyVerifier
import cn.vectory.syncplayer.sync.smb.SmbFileClient
import dagger.Lazy
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.StateFlow

/**
 * 外部 SD 加密媒体存储 v2（任务包 B）：同步/设置/维护链路的存储端口绑定。
 *
 * [DualVolumeSyncStoragePort] 包装实施者 A 的冻结契约实现（MediaFileStore v2 +
 * MediaVolumeRegistry + Room v5 卷列），并负责卷登记/默认卷偏好的持久化恢复。
 * sync 包内所有卷逻辑只面向 [SyncStoragePort]；契约变更的合入点是
 * [DualVolumeSyncStoragePort] 与本文件，不动管线/引擎。
 *
 * 同一模块还绑定远端文件客户端工厂 [RemoteFileClientFactory]：协议分支与 smb / sftp
 * 适配器的构造只出现在 di 层，sync 包不再 import `sync.smb` / `sync.sftp`。
 *
 * 同一模块还绑定同步通知的内容 PendingIntent 工厂 [SyncContentIntentFactory]：目标 Activity 与
 * `navigateTo` / `notification_relation_id` extras 的协议只在此处命名，sync 包不再引用 Activity。
 */
@Module
@InstallIn(SingletonComponent::class)
object SyncModule {

    /**
     * 进程里唯一的存储端口实例。单例作用域落在具体类上，两个契约各是一条无作用域的
     * 视图绑定：既保证 `SyncStoragePort` 与 [VolumeRestorePort] 注入到的是同一个对象，
     * 又让"同时实现两个契约"由编译器校验，而不是靠运行时 cast。
     */
    @Provides
    @Singleton
    internal fun provideDualVolumeSyncStoragePort(
        mediaFileStoreLazy: Lazy<MediaFileStore>,
        registry: MediaVolumeRegistry,
        videoRepository: VideoRepository,
        datasetDao: StorageDatasetDao,
        userPreferencesRepository: UserPreferencesRepository,
        volumeReadiness: VolumeReadiness,
        @ApplicationContext context: Context,
        @IoDispatcher ioDispatcher: CoroutineDispatcher
    ): DualVolumeSyncStoragePort = DualVolumeSyncStoragePort(
        storeLazy = mediaFileStoreLazy,
        registry = registry,
        videoRepository = videoRepository,
        datasetDao = datasetDao,
        userPreferencesRepository = userPreferencesRepository,
        ioDispatcher = ioDispatcher,
        volumeReadiness = volumeReadiness,
        context = context
    )

    /** 同一个 @Singleton 实例的宽视图：sync 包内所有卷逻辑只面向 [SyncStoragePort]。 */
    @Provides
    internal fun provideSyncStoragePort(port: DualVolumeSyncStoragePort): SyncStoragePort = port

    /**
     * 同一个 @Singleton 实例的窄视图：provider 在卷不可达时只经 [VolumeRestorePort]
     * 触发恢复，不依赖同步端口。
     */
    @Provides
    internal fun provideVolumeRestorePort(port: DualVolumeSyncStoragePort): VolumeRestorePort = port

    /**
     * TOFU 指纹信任库端口（T7）：实现在 `sync.sftp` 适配器。适配器在构造时即校验信任库、
     * 不可读时抛出 `SyncException`；而仓库是进程启动即创建的 @Singleton——这里把适配器
     * 构造推迟到首次使用（`lazy` 失败后会重试），保持"逐次 fail-closed（指纹读为 null、
     * 连接时拒绝）"的既有语义，而不是把损坏的信任库升级成启动崩溃。
     */
    @Provides
    @Singleton
    fun provideHostFingerprintStore(@ApplicationContext context: Context): HostFingerprintStore =
        object : HostFingerprintStore {
            private val verifier by lazy { SyncPlayerHostKeyVerifier(context) }

            override fun readFingerprint(host: String, port: Int): HostFingerprint? =
                verifier.readFingerprint(host, port)

            override fun forget(host: String, port: Int) = verifier.forget(host, port)

            override fun forgetIfMatches(confirmed: HostFingerprint): HostFingerprintForgetResult =
                verifier.forgetIfMatches(confirmed)

            override val trustStoreChanges: StateFlow<Long>
                get() = SyncPlayerHostKeyVerifier.trustStoreChanges
        }

    /**
     * 配置写门：与同步引擎共用同一个进程级实例（`SyncConfigurationWrites`）。data / browser
     * 侧的配置写入与移除根读取只依赖 [SyncConfigurationGate] 契约，不再引用 sync 包。
     */
    @Provides
    @Singleton
    fun provideSyncConfigurationGate(): SyncConfigurationGate = SyncConfigurationWrites

    /**
     * 远端文件客户端工厂：协议分支与传输适配器（`sync.smb` / `sync.sftp`）的构造收在 di 层，
     * sync 包只依赖 [RemoteFileClientFactory] 契约。工厂是进程级单例，但每次
     * [RemoteFileClientFactory.create] 都返回新客户端，连接生命周期归调用方。
     */
    @Provides
    @Singleton
    internal fun provideRemoteFileClientFactory(
        @ApplicationContext context: Context,
        // AND-090: pass the injected dispatcher through to the clients so their
        // withContext blocks are TestDispatcher-substitutable.
        @IoDispatcher ioDispatcher: CoroutineDispatcher
    ): RemoteFileClientFactory = RemoteFileClientFactory { protocol ->
        when (protocol) {
            SyncProtocol.SMB -> SmbFileClient(context, ioDispatcher = ioDispatcher)
            SyncProtocol.SFTP -> SftpFileClient(context, ioDispatcher = ioDispatcher)
        }
    }

    /**
     * 同步通知的内容 PendingIntent：目标 Activity 与导航 extras（`navigateTo` = "syncPreview" +
     * [EXTRA_SYNC_RELATION_ID]）的协议只在本 di 层绑定里命名，且必须与 MainActivity 读取的保持
     * 一致。requestCode 取 relation id：不同关系各持独立的 PendingIntent。
     */
    @Provides
    @Singleton
    internal fun provideSyncContentIntentFactory(): SyncContentIntentFactory =
        SyncContentIntentFactory { context, relationId ->
            val intent = Intent(context, MainActivity::class.java).apply {
                action = ACTION_NAVIGATE_SYNC
                putExtra("navigateTo", "syncPreview")
                putExtra(EXTRA_SYNC_RELATION_ID, relationId)
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            PendingIntent.getActivity(
                context,
                (relationId % Int.MAX_VALUE).toInt(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
}
