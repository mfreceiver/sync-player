package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.storage.MediaExistence
import cn.vectory.syncplayer.storage.MediaFileStore
import cn.vectory.syncplayer.storage.MediaProbeState
import cn.vectory.syncplayer.storage.StorageRef
import cn.vectory.syncplayer.storage.TmpProbeState
import dagger.Lazy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.OutputStream
/**
 * Legacy 单卷实现：适配现有 [MediaFileStore]（仅内部卷）。
 *
 * 仅存在于测试源集（app/src/test，T8）：生产代码不再引用本类，生产 DI 绑定
 * [DualVolumeSyncStoragePort]（见 di/SyncModule.kt）；需要「单内部卷」端口的单元测试
 * 显式构造本类并传入被测对象的 storagePort 参数。
 */
internal class LegacySyncStoragePort(
    private val storeLazy: Lazy<MediaFileStore>,
    private val videoRepository: VideoRepository? = null,
    private val defaultVolumeIdProvider: (suspend () -> String?)? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SyncStoragePort {

    private val store: MediaFileStore get() = storeLazy.get()

    override suspend fun snapshotDefaultVolume(): SyncVolumeTarget =
        SyncVolumeTarget(defaultWriteVolumeId())

    override suspend fun resolveRef(id: Long): SyncStorageRef? = null

    override suspend fun defaultWriteVolumeId(): String {
        val provider = defaultVolumeIdProvider ?: return VOLUME_ID_INTERNAL
        val raw = provider() ?: return VOLUME_ID_INTERNAL
        return raw.ifBlank { VOLUME_ID_INTERNAL }
    }

    override suspend fun setDefaultWriteVolume(volumeId: String): Boolean =
        volumeId == VOLUME_ID_INTERNAL // legacy 只有内部卷

    override fun isExternalVolume(volumeId: String): Boolean = false

    override fun isVolumeAvailable(volumeId: String): Boolean = volumeId == VOLUME_ID_INTERNAL

    override suspend fun registerExternalVolume(): String? = null

    override suspend fun unregisterExternalVolume(volumeId: String): Boolean = false

    override suspend fun listVolumes(): List<SyncVolumeInfo> {
        val defaultVolumeId = defaultWriteVolumeId()
        return listOf(
            SyncVolumeInfo(
                volumeId = VOLUME_ID_INTERNAL,
                isExternal = false,
                isAvailable = true,
                usableBytes = withContext(ioDispatcher) { store.usableSpace() }.takeIf { it > 0 },
                ownsRows = true,
                isDefault = defaultVolumeId == VOLUME_ID_INTERNAL,
            )
        )
    }

    override suspend fun newAttempt(
        id: Long,
        target: SyncVolumeTarget,
        expectedLength: Long,
    ): SyncWriteAttempt = SyncWriteAttempt(
        ref = SyncStorageRef(id = id, volumeId = target.volumeId, plainSize = expectedLength),
        attemptId = id.toString(),
    )

    override suspend fun openWriteSink(attempt: SyncWriteAttempt): OutputStream =
        withContext(ioDispatcher) { store.openWriteSink(attempt.id, attempt.ref.plainSize) }

    override suspend fun finalize(attempt: SyncWriteAttempt): Boolean =
        withContext(ioDispatcher) { store.finalize(attempt.id) }

    override suspend fun verifyReadable(attempt: SyncWriteAttempt) {
        withContext(ioDispatcher) { store.verifyReadable(attempt.id, attempt.ref.plainSize) }
    }

    override suspend fun cancel(attempt: SyncWriteAttempt) {
        withContext(ioDispatcher) { store.cancel(attempt.id) }
    }

    override suspend fun probePendingTmp(attempt: SyncWriteAttempt): TmpProbeState =
        withContext(ioDispatcher) { store.probePendingTmp(attempt.id) }

    override suspend fun deleteFinal(attempt: SyncWriteAttempt): Boolean =
        withContext(ioDispatcher) { store.delete(attempt.id) }

    override suspend fun resolveRemovalRef(id: Long): RefResolution = resolveRemovalRow {
        val repo = videoRepository ?: return@resolveRemovalRow RefResolution.Invalid(SyncErrorCode.DATABASE_ERROR)
        classifyRemovalRef(repo.getById(id), null).let { result ->
            if (result is RefResolution.Pending && result.volumeId != VOLUME_ID_INTERNAL) {
                RefResolution.Invalid(SyncErrorCode.STORAGE_UNAVAILABLE)
            } else result
        }
    }

    override suspend fun probeFinalized(id: Long, expectedSize: Long): MediaProbeState =
        scanProbe {
            when (resolveRemovalRef(id)) {
                is RefResolution.Ready -> store.probeFinalized(id, expectedSize)
                is RefResolution.Pending -> MediaProbeState.MISSING
                else -> MediaProbeState.IO_ERROR
            }
        }

    /** Legacy 只有内部卷：其它卷的 ref 一律 fail-closed；store 异常同样在端口边界折叠。 */
    override suspend fun probeFinalized(ref: StorageRef, expectedSize: Long): MediaProbeState =
        scanProbe {
            if (isVolumeAvailable(ref.volumeId)) store.probeFinalized(ref, expectedSize)
            else MediaProbeState.IO_ERROR
        }

    override suspend fun usableSpace(target: SyncVolumeTarget): SyncSpaceOutcome =
        SyncSpaceOutcome.Available(withContext(ioDispatcher) { store.usableSpace() })

    override suspend fun probeRemoval(snapshot: RemovalSnapshot): MediaExistence =
        probe(snapshot.ref, thumbnail = false)

    private suspend fun probe(ref: StorageRef, thumbnail: Boolean): MediaExistence =
        withContext(ioDispatcher) {
            requireInternal(ref.volumeId)
            if (thumbnail) store.checkThumbExistence(ref.id) else store.checkExistence(ref.id)
        }

    private suspend fun delete(ref: StorageRef, thumbnail: Boolean): Boolean =
        withContext(ioDispatcher) {
            requireInternal(ref.volumeId)
            if (thumbnail) store.deleteThumb(ref.id) else store.delete(ref.id)
        }

    private fun requireInternal(volumeId: String) {
        if (!isVolumeAvailable(volumeId)) {
            throw SyncException(SyncErrorCode.STORAGE_UNAVAILABLE, SyncOperation.DELETE)
        }
    }

    override suspend fun removeLocalFiles(id: Long, intent: RemovalIntent): DeleteOutcome =
        withContext(ioDispatcher) {
            removeFiles(resolveRemovalRef(id), intent, ::requireInternal, ::probe, ::delete)
        }

    override suspend fun removeConfirmedFiles(expected: RemovalSnapshot): DeleteOutcome =
        withContext(ioDispatcher) {
            removeFiles(
                resolveRemovalRef(expected.ref.id), RemovalIntent.LocalCopy,
                ::requireInternal, ::probe, ::delete, expected,
            )
        }

    override suspend fun checkMediaExistence(id: Long): MediaExistence =
        (resolveRemovalRef(id) as? RefResolution.Ready)?.let { probe(it.snapshot.ref, false) }
            ?: MediaExistence.IO_ERROR("reference")

    override suspend fun checkThumbExistence(id: Long): MediaExistence =
        (resolveRemovalRef(id) as? RefResolution.Ready)?.let { probe(it.snapshot.ref, true) }
            ?: MediaExistence.IO_ERROR("reference")

    override suspend fun deleteMedia(id: Long): Boolean =
        (resolveRemovalRef(id) as? RefResolution.Ready)?.let { delete(it.snapshot.ref, false) } ?: false

    override suspend fun deleteThumb(id: Long): Boolean =
        (resolveRemovalRef(id) as? RefResolution.Ready)?.let { delete(it.snapshot.ref, true) } ?: false

    // 缩略图写入：纯委托给 store（异常原样传播，与生产端口语义一致）。
    override suspend fun writeThumb(id: Long, bytes: ByteArray) = store.writeThumb(id, bytes)

    override suspend fun writeThumb(ref: StorageRef, bytes: ByteArray) = store.writeThumb(ref, bytes)

    override suspend fun ownedVolumeIds(): Set<String> =
        videoRepository?.getDistinctVolumeIds() ?: setOf(VOLUME_ID_INTERNAL)

    override suspend fun removeOwned(volumeId: String, datasetId: String?): OwnedRemovalResult =
        withContext(ioDispatcher) {
            if (!isVolumeAvailable(volumeId)) return@withContext OwnedRemovalResult.VolumeUnavailable()
            try {
                val (deleted, failed) = store.deleteAllMedia()
                if (failed == 0) OwnedRemovalResult.Complete(deleted) else OwnedRemovalResult.Partial(deleted, failed)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                OwnedRemovalResult.Partial(0, 1)
            }
        }

    override suspend fun deleteAllOwned(volumeId: String, datasetId: String?): Pair<Int, Int> =
        removeOwned(volumeId, datasetId).let { it.deleted to it.failed }

    override suspend fun updateSyncStorageMetadata(
        attempt: SyncWriteAttempt,
        expectedOldGeneration: String?,
        fileSize: Long,
        remoteModifiedTime: Long?,
        dateSynced: Long,
    ): Int {
        val repo = videoRepository
            ?: throw SyncException(SyncErrorCode.DATABASE_ERROR, SyncOperation.DOWNLOAD)
        return repo.updateSyncMetadata(attempt.id, fileSize, remoteModifiedTime, dateSynced)
    }
}
