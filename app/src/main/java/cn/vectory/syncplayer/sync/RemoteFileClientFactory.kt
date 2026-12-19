package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.model.SyncProtocol

/**
 * 远端文件客户端工厂（契约）：每次 [create] 都返回一个**新的** [RemoteFileClient]，连接的
 * 生命周期归调用方（用完自行 close）。协议分支与传输适配器（smb / sftp）的构造都在 di 层
 * （di/SyncModule.kt），sync 包只依赖本接口——实现由 DI 绑定，测试显式传入替身。
 */
fun interface RemoteFileClientFactory {
    fun create(protocol: SyncProtocol): RemoteFileClient
}
