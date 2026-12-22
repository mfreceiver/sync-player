package cn.vectory.syncplayer.sync

import android.content.Context
import android.os.storage.StorageManager
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.local.dao.StorageDatasetDao
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.repository.UserPreferencesRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.storage.MediaExistence
import cn.vectory.syncplayer.storage.MediaFileStore
import cn.vectory.syncplayer.storage.MediaPaths
import cn.vectory.syncplayer.storage.MediaProbeState
import cn.vectory.syncplayer.storage.StorageAccessFailure
import cn.vectory.syncplayer.storage.StorageFormat
import cn.vectory.syncplayer.storage.StorageRef
import cn.vectory.syncplayer.storage.StorageState
import cn.vectory.syncplayer.storage.TmpProbeState
import cn.vectory.syncplayer.storage.VolumeIds
import cn.vectory.syncplayer.storage.VolumeReadiness
import cn.vectory.syncplayer.storage.VolumeRestorePort
import cn.vectory.syncplayer.storage.VolumeTarget
import cn.vectory.syncplayer.storage.WriteAttempt
import cn.vectory.syncplayer.storage.volume.FileStat
import cn.vectory.syncplayer.storage.volume.MediaVolume
import cn.vectory.syncplayer.storage.MediaVolumeRegistry
import dagger.Lazy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.OutputStream
private const val RESTORE_RETRY_MS = 10_000L

/**
 * 生产实现：包装 A 的双卷 [MediaFileStore] + [MediaVolumeRegistry] + Room v5 列。
 *
 * - **持久化归属 B**：登记的外部卷 uuid 集合与默认写入卷存 UserPreferencesRepository；
 *   [ensureVolumesConfigured] 负责冷启动恢复和节流重试。
 * - **边界转换**：[StorageAccessFailure] / IO 异常在端口边界转 [SyncException]，
 *   不吞 SyncException（CancellationException 先传播）。
 */
internal class DualVolumeSyncStoragePort(
    private val storeLazy: Lazy<MediaFileStore>,
    private val registry: MediaVolumeRegistry,
    private val videoRepository: VideoRepository,
    private val datasetDao: StorageDatasetDao,
    private val userPreferencesRepository: UserPreferencesRepository,
    private val ioDispatcher: CoroutineDispatcher,
    private val volumeReadiness: VolumeReadiness,
    private val context: Context,
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
) : SyncStoragePort, VolumeRestorePort {

    private val store: MediaFileStore get() = storeLazy.get()
    private val configureMutex = Mutex()

    // A binder timeout or cancelled sync waiter must not cancel restoration for other callers.
    private val restoreScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val restoreLock = Any()
    private var inFlight: Deferred<Unit>? = null
    private var allVolumesRestored = false
    private var retryAtMs: Long? = null

    private suspend fun ensureVolumesConfigured(forceRetry: Boolean = false) {
        currentCoroutineContext().ensureActive()
        val attempt = synchronized(restoreLock) {
            val running = inFlight?.takeUnless { it.isCompleted }
            when {
                running != null -> running
                allVolumesRestored -> null
                !forceRetry && retryAtMs?.let { elapsedMs() < it } == true -> null
                else -> restoreScope.async {
                    try {
                        val restored = try {
                            configureMutex.withLock { restoreConfiguration() }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            false
                        }
                        synchronized(restoreLock) {
                            allVolumesRestored = restored
                            retryAtMs = if (restored) null else elapsedMs() + RESTORE_RETRY_MS
                        }
                    } finally {
                        // The gate must open on every outcome (failure, cancellation, Error):
                        // Provider callers wait on it before probing the volume themselves.
                        volumeReadiness.finishFirstAttempt()
                    }
                }.also { inFlight = it }
            }
        }
        attempt?.await()
    }

    private suspend fun restoreConfiguration(): Boolean {
        val persisted = userPreferencesRepository.getRegisteredExternalVolumes()
            .map(::normalizeUuid).toSet()
        val missing = persisted.filterNot { registry.isAvailable(VolumeIds.external(it)) }.toMutableSet()
        if (missing.isNotEmpty()) {
            val datasetId = datasetDao.get()?.datasetId
            for (candidate in registry.enumerateExternalCandidates()) {
                val uuid = normalizeUuid(candidate.uuid)
                if (uuid in missing && registry.registerExternal(candidate, datasetId) != null) {
                    missing.remove(uuid)
                }
            }
        }
        // D1: keep a missing card's persisted registration and default write selection.
        val prefDefault = userPreferencesRepository.getDefaultWriteVolume()
        val defaultRestored = registry.setDefaultWriteVolume(prefDefault.ifBlank { VolumeIds.INTERNAL })
        return missing.isEmpty() && defaultRestored
    }

    private suspend fun ensureVolumeConfigured(volumeId: String) {
        if (VolumeIds.isExternal(volumeId)) ensureVolumesConfigured()
    }

    /** P1-6：登记 uuid 归一化——剥 "external:" 前缀，兼容历史混写格式。 */
    private fun normalizeUuid(raw: String): String = raw.removePrefix(VolumeIds.EXTERNAL_PREFIX)

    override suspend fun restoreVolumesAtStartup() {
        ensureVolumesConfigured()
    }

    override suspend fun snapshotDefaultVolume(): SyncVolumeTarget {
        ensureVolumesConfigured()
        // P1-6：以用户持久化选择为准（缺卡时不回落内部卷）；快照返回该卷后，后续
        // 空间预检/写入以 STORAGE_UNAVAILABLE 结构化失败（整卷停派），绝不静默写内部卷。
        val pref = userPreferencesRepository.getDefaultWriteVolume()
        return SyncVolumeTarget(pref.ifBlank { registry.defaultWriteTarget().volumeId })
    }

    override suspend fun resolveRemovalRef(id: Long): RefResolution =
        resolveRemovalRow { classifyRow(videoRepository.getById(id)) }

    private suspend fun classifyRow(row: VideoItemEntity?): RefResolution {
        val datasetId = if (row?.storageFormat == StorageFormat.CTR_V2.name &&
            row.storageState == StorageState.READY.name
        ) ownedDatasetId() else null
        return classifyRemovalRef(row, datasetId)
    }

    override suspend fun resolveRef(id: Long): SyncStorageRef? {
        val row = videoRepository.getById(id) ?: return null
        return when (val result = classifyRow(row)) {
            is RefResolution.Ready -> with(result.snapshot.ref) {
                SyncStorageRef(id, volumeId, datasetId, generation, SyncStorageFormat.valueOf(format.name), iv, plainSize)
            }
            is RefResolution.Pending -> SyncStorageRef(
                id = id,
                volumeId = result.volumeId,
                format = SyncStorageFormat.valueOf(row.storageFormat),
                plainSize = row.fileSize,
            )
            RefResolution.NoRow, is RefResolution.Invalid -> null
        }
    }

    override suspend fun defaultWriteVolumeId(): String =
        userPreferencesRepository.getDefaultWriteVolume()
            .ifBlank { registry.defaultWriteTarget().volumeId }

    override suspend fun setDefaultWriteVolume(volumeId: String): Boolean {
        ensureVolumesConfigured()
        return withVolumeConfigurationWrite {
            val ok = registry.setDefaultWriteVolume(volumeId)
            if (ok) userPreferencesRepository.setDefaultWriteVolume(volumeId)
            ok
        }
    }

    override fun isExternalVolume(volumeId: String): Boolean = VolumeIds.isExternal(volumeId)

    override fun isVolumeAvailable(volumeId: String): Boolean = registry.isAvailable(volumeId)

    override suspend fun listVolumes(): List<SyncVolumeInfo> {
        ensureVolumesConfigured(forceRetry = true)
        val owned = ownedVolumeIds()
        // P1-6：默认卷以用户持久化选择为准（缺卡不回落）。
        val prefDefault = userPreferencesRepository.getDefaultWriteVolume()
        val defaultVolumeId = prefDefault.ifBlank { registry.defaultWriteTarget().volumeId }
        val persistedExternal = userPreferencesRepository.getRegisteredExternalVolumes()
            .map(::normalizeUuid)
            .map(VolumeIds::external)
        val externalIds = (registry.registeredVolumeIds().filter(VolumeIds::isExternal) + persistedExternal)
            .distinct()
            .sorted()
        val volumeIds = listOf(VolumeIds.INTERNAL) + externalIds
        return volumeIds.map { volumeId ->
            val space = if (registry.isAvailable(volumeId)) {
                when (val r = store.space(VolumeTarget(volumeId))) {
                    is cn.vectory.syncplayer.storage.SpaceResult.Available -> r.bytes.takeIf { it >= 0 }
                    is cn.vectory.syncplayer.storage.SpaceResult.Unavailable -> null
                }
            } else null
            SyncVolumeInfo(
                volumeId = volumeId,
                isExternal = VolumeIds.isExternal(volumeId),
                isAvailable = registry.isAvailable(volumeId),
                usableBytes = space,
                totalBytes = if (space != null) store.totalSpace(VolumeTarget(volumeId)) else null,
                ownsRows = volumeId in owned,
                isDefault = volumeId == defaultVolumeId,
            )
        }
    }

    override suspend fun listExternalCandidates(): List<SyncExternalCandidate> = withContext(ioDispatcher) {
        val candidates = registry.enumerateExternalCandidates().distinctBy { it.uuid }.sortedBy { it.uuid }
        if (candidates.isEmpty()) return@withContext emptyList()
        val registered = userPreferencesRepository.getRegisteredExternalVolumes().map(::normalizeUuid).toSet()
        val forbiddenUuids = (candidates.map { it.uuid } + registered).filter { it.isNotBlank() }
        val storageManager = context.getSystemService(StorageManager::class.java)
        val labeled = candidates.map { candidate ->
            val description = try {
                storageManager?.getStorageVolume(candidate.dir)
                    ?.takeIf { it.uuid == candidate.uuid }
                    ?.getDescription(context)?.trim()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            val label = description?.takeIf {
                it.isNotBlank() && '/' !in it && '\\' !in it &&
                    it.none(Char::isISOControl) &&
                    forbiddenUuids.none { uuid -> it.contains(uuid, ignoreCase = true) }
            } ?: context.getString(R.string.storage_volume_external)
            SyncExternalCandidate(VolumeIds.external(candidate.uuid), label, candidate.uuid in registered)
        }
        val labelCounts = labeled.groupingBy { it.label }.eachCount()
        val usedLabels = labeled.filter { labelCounts.getValue(it.label) == 1 }
            .mapTo(mutableSetOf()) { it.label }
        val labelNumbers = mutableMapOf<String, Int>()
        labeled.map { candidate ->
            if (labelCounts.getValue(candidate.label) == 1) candidate
            else {
                var number = labelNumbers.getOrDefault(candidate.label, 0)
                var numbered: String
                var attempts = 0
                do {
                    number++
                    numbered = context.getString(R.string.storage_volume_numbered, candidate.label, number)
                    attempts++
                } while (!usedLabels.add(numbered) && attempts < labeled.size)
                labelNumbers[candidate.label] = number
                candidate.copy(label = numbered)
            }
        }
    }

    override suspend fun registerExternalVolume(): String? = withContext(ioDispatcher) {
        val registered = userPreferencesRepository.getRegisteredExternalVolumes().map(::normalizeUuid).toSet()
        val candidate = registry.enumerateExternalCandidates()
            .distinctBy { it.uuid }
            .singleOrNull { it.uuid !in registered }
            ?: return@withContext null
        val volumeId = VolumeIds.external(candidate.uuid)
        volumeId.takeIf { registerExternalVolume(it) }
    }

    override suspend fun registerExternalVolume(volumeId: String): Boolean = withVolumeConfigurationWrite {
        val uuid = VolumeIds.externalUuid(volumeId) ?: return@withVolumeConfigurationWrite false
        val candidate = registry.enumerateExternalCandidates().firstOrNull { it.uuid == uuid }
            ?: return@withVolumeConfigurationWrite false
        val persisted = userPreferencesRepository.getRegisteredExternalVolumes().map(::normalizeUuid).toSet()
        if (uuid in persisted && registry.isAvailable(volumeId)) {
            if (userPreferencesRepository.getDefaultWriteVolume() == volumeId &&
                registry.defaultWriteTarget().volumeId != volumeId
            ) {
                registry.setDefaultWriteVolume(volumeId)
            }
            return@withVolumeConfigurationWrite true
        }

        val isNewRegistration = uuid !in persisted
        val wasRegistered = isNewRegistration && volumeId in registry.registeredVolumeIds()
        val datasetId = datasetDao.get()?.datasetId
        if (registry.registerExternal(candidate, datasetId) == null) return@withVolumeConfigurationWrite false
        if (isNewRegistration) {
            // Finish the preference write or undo the new runtime registration before releasing the mutex.
            withContext(NonCancellable) {
                var saved = false
                try {
                    userPreferencesRepository.setRegisteredExternalVolumes(persisted + uuid)
                    saved = true
                } finally {
                    if (!saved && !wasRegistered) registry.unregisterExternal(volumeId)
                }
            }
        }
        if (userPreferencesRepository.getDefaultWriteVolume() == volumeId) {
            registry.setDefaultWriteVolume(volumeId)
        }
        synchronized(restoreLock) { retryAtMs = null }
        true
    }

    override suspend fun unregisterExternalVolume(volumeId: String): Boolean = withVolumeConfigurationWrite {
        val uuid = VolumeIds.externalUuid(volumeId) ?: return@withVolumeConfigurationWrite false
        registry.unregisterExternal(volumeId)
        val persisted = userPreferencesRepository.getRegisteredExternalVolumes()
            .map(::normalizeUuid).toSet()
        userPreferencesRepository.setRegisteredExternalVolumes(persisted - uuid)
        if (userPreferencesRepository.getDefaultWriteVolume() == volumeId) {
            registry.setDefaultWriteVolume(VolumeIds.INTERNAL)
            userPreferencesRepository.setDefaultWriteVolume(VolumeIds.INTERNAL)
        }
        synchronized(restoreLock) { retryAtMs = null }
        true
    }

    private suspend fun <T> withVolumeConfigurationWrite(block: suspend () -> T): T =
        SyncConfigurationWrites.write {
            configureMutex.withLock { withContext(ioDispatcher) { block() } }
        }

    // ---- 写路径 ----

    override suspend fun newAttempt(
        id: Long,
        target: SyncVolumeTarget,
        expectedLength: Long,
    ): SyncWriteAttempt {
        val attempt = storeGuarded(SyncOperation.DOWNLOAD, target.volumeId) {
            store.newAttempt(id, VolumeTarget(target.volumeId), expectedLength)
        }
        return SyncWriteAttempt(
            ref = SyncStorageRef(
                id = attempt.ref.id,
                volumeId = attempt.ref.volumeId,
                datasetId = attempt.ref.datasetId,
                generation = attempt.ref.generation,
                format = when (attempt.ref.format) {
                    StorageFormat.PLAIN -> SyncStorageFormat.PLAIN
                    StorageFormat.CTR_V2 -> SyncStorageFormat.CTR_V2
                },
                iv = attempt.ref.iv?.copyOf(),
                plainSize = attempt.ref.plainSize,
            ),
            attemptId = attempt.attemptId,
            impl = attempt,
        )
    }

    override suspend fun openWriteSink(attempt: SyncWriteAttempt): OutputStream {
        val impl = attempt.impl as? WriteAttempt
            ?: throw SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.DOWNLOAD)
        return storeGuarded(SyncOperation.DOWNLOAD, impl.ref.volumeId) { store.openWriteSink(impl) }
    }

    override suspend fun finalize(attempt: SyncWriteAttempt): Boolean {
        val impl = attempt.impl as? WriteAttempt
            ?: throw SyncException(SyncErrorCode.FINALIZE_FAILED, SyncOperation.DOWNLOAD)
        return storeGuarded(SyncOperation.DOWNLOAD, impl.ref.volumeId) { store.finalizeRef(impl) }
    }

    override suspend fun verifyReadable(attempt: SyncWriteAttempt) {
        val impl = attempt.impl as? WriteAttempt
            ?: throw SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.DOWNLOAD)
        storeGuarded(SyncOperation.DOWNLOAD, impl.ref.volumeId) { store.verifyReadable(impl.ref) }
    }

    override suspend fun cancel(attempt: SyncWriteAttempt) {
        val impl = attempt.impl as? WriteAttempt ?: return // 无底层 attempt ⇒ tmp 不可能存在
        storeGuarded(SyncOperation.DOWNLOAD, impl.ref.volumeId) { store.cancelRef(impl) }
    }

    override suspend fun probePendingTmp(attempt: SyncWriteAttempt): TmpProbeState {
        val impl = attempt.impl as? WriteAttempt
            ?: return TmpProbeState.UNKNOWN
        return storeGuarded(SyncOperation.DOWNLOAD, impl.ref.volumeId) { store.probePendingTmp(impl) }
    }

    override suspend fun deleteFinal(attempt: SyncWriteAttempt): Boolean {
        val impl = attempt.impl as? WriteAttempt
            ?: throw SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.DOWNLOAD)
        return storeGuarded(SyncOperation.DOWNLOAD, impl.ref.volumeId) { store.deleteRef(impl.ref) }
    }

    override suspend fun probeFinalized(id: Long, expectedSize: Long): MediaProbeState =
        withContext(ioDispatcher) {
            scanProbe {
                when (val result = resolveRemovalRef(id)) {
                    // Stage 7b：Ready 分支就是 ref 级成员（同一套守卫）——按 id / 按 ref 两条入口不各抄一份。
                    is RefResolution.Ready -> probeFinalized(result.snapshot.ref, expectedSize)
                    is RefResolution.Pending -> {
                        ensureVolumeConfigured(result.volumeId)
                        if (registry.isAvailable(result.volumeId)) MediaProbeState.MISSING else MediaProbeState.IO_ERROR
                    }
                    else -> MediaProbeState.IO_ERROR
                }
            }
        }

    // Stage 7b：ref 级入口——不读 DB：调用方（ScanStorageProbe）已经完成行分类；
    // 卷配置 + 探测前后复核卷可用性，与旧的按 id Ready 分支一致。
    override suspend fun probeFinalized(ref: StorageRef, expectedSize: Long): MediaProbeState =
        withContext(ioDispatcher) {
            scanProbe {
                ensureVolumeConfigured(ref.volumeId)
                if (!registry.isAvailable(ref.volumeId)) return@scanProbe MediaProbeState.IO_ERROR
                val outcome = store.probeFinalized(ref, expectedSize)
                if (registry.isAvailable(ref.volumeId)) outcome else MediaProbeState.IO_ERROR
            }
        }

    // ---- 空间 ----

    override suspend fun usableSpace(target: SyncVolumeTarget): SyncSpaceOutcome =
        try {
            ensureVolumeConfigured(target.volumeId)
            when (val r = store.space(VolumeTarget(target.volumeId))) {
                is cn.vectory.syncplayer.storage.SpaceResult.Available ->
                    SyncSpaceOutcome.Available(r.bytes)
                is cn.vectory.syncplayer.storage.SpaceResult.Unavailable ->
                    SyncSpaceOutcome.Unavailable(
                        when (r.reason) {
                            cn.vectory.syncplayer.storage.SpaceResult.Unavailable.Reason.VOLUME_MISSING ->
                                SyncErrorCode.STORAGE_UNAVAILABLE
                            cn.vectory.syncplayer.storage.SpaceResult.Unavailable.Reason.IO_ERROR ->
                                SyncErrorCode.STORAGE_IO_TRANSIENT
                        }
                    )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: StorageAccessFailure) {
            SyncSpaceOutcome.Unavailable(e.toSyncErrorCode())
        }

    // ---- 删除 / 存在性（按行卷路由） ----

    override suspend fun probeRemoval(snapshot: RemovalSnapshot): MediaExistence =
        probe(snapshot.ref, thumbnail = false)

    override suspend fun removeLocalFiles(id: Long, intent: RemovalIntent): DeleteOutcome =
        withContext(ioDispatcher) {
            removeFiles(
                current = resolveRemovalRef(id),
                intent = intent,
                requireAvailable = {
                    ensureVolumeConfigured(it)
                    volumeOf(it)
                },
                probe = ::probe,
                delete = ::delete,
            )
        }

    override suspend fun removeConfirmedFiles(expected: RemovalSnapshot): DeleteOutcome =
        withContext(ioDispatcher) {
            removeFiles(
                current = resolveRemovalRef(expected.ref.id),
                intent = RemovalIntent.LocalCopy,
                requireAvailable = {
                    ensureVolumeConfigured(it)
                    volumeOf(it)
                },
                probe = ::probe,
                delete = ::delete,
                expected = expected,
            )
        }

    private suspend fun probe(ref: StorageRef, thumbnail: Boolean): MediaExistence =
        storeGuarded(SyncOperation.DELETE, ref.volumeId) {
            val path = if (thumbnail) thumbPath(ref) else mediaPath(ref)
            val stat = volumeOf(ref.volumeId).strictStat(path)
            volumeOf(ref.volumeId)
            when (stat) {
                is FileStat.Exists -> MediaExistence.EXISTS
                FileStat.Missing -> MediaExistence.NOT_FOUND
                is FileStat.IoError -> MediaExistence.IO_ERROR("stat")
            }
        }

    private suspend fun delete(ref: StorageRef, thumbnail: Boolean): Boolean =
        storeGuarded(SyncOperation.DELETE, ref.volumeId) {
            volumeOf(ref.volumeId)
            val deleted = if (thumbnail) store.deleteThumb(ref) else store.deleteRef(ref)
            volumeOf(ref.volumeId)
            deleted
        }

    override suspend fun checkMediaExistence(id: Long): MediaExistence =
        probeById(id, thumbnail = false)

    override suspend fun checkThumbExistence(id: Long): MediaExistence =
        probeById(id, thumbnail = true)

    private suspend fun probeById(id: Long, thumbnail: Boolean): MediaExistence =
        when (val result = resolveRemovalRef(id)) {
            is RefResolution.Ready -> probe(result.snapshot.ref, thumbnail)
            else -> MediaExistence.IO_ERROR("reference")
        }

    override suspend fun deleteMedia(id: Long): Boolean =
        (resolveRemovalRef(id) as? RefResolution.Ready)?.let { delete(it.snapshot.ref, false) } ?: false

    override suspend fun deleteThumb(id: Long): Boolean =
        (resolveRemovalRef(id) as? RefResolution.Ready)?.let { delete(it.snapshot.ref, true) } ?: false

    // 缩略图写入（Stage 7c）：纯委托——不捕获、不重试、不翻译、不记录路径；缩略图失败由
    // 调用方按非致命 miss 处理，CancellationException 照常传播。大小上限与 tmp→rename
    // 两阶段写留在 MediaFileStore.writeThumb，这里不复制、不弱化。
    override suspend fun writeThumb(id: Long, bytes: ByteArray) = store.writeThumb(id, bytes)

    override suspend fun writeThumb(ref: StorageRef, bytes: ByteArray) = store.writeThumb(ref, bytes)

    override suspend fun ownedVolumeIds(): Set<String> {
        val ids = videoRepository.getDistinctVolumeIds()
        if (ids.any(VolumeIds::isExternal)) ensureVolumesConfigured()
        return ids
    }

    override suspend fun ownedDatasetId(): String? =
        datasetDao.get()?.datasetId?.takeIf { it.isPathComponent() }

    override suspend fun removeOwned(volumeId: String, datasetId: String?): OwnedRemovalResult =
        withContext(ioDispatcher) {
            var deleted = 0
            var failed = 0
            val isExternal = volumeId != VolumeIds.INTERNAL
            try {
                ensureVolumeConfigured(volumeId)
                val volume = registry.resolve(volumeId)
                    ?: return@withContext OwnedRemovalResult.VolumeUnavailable()
                val currentDataset = if (isExternal) {
                    ownedDatasetId()?.takeIf { datasetId == null || datasetId == it }
                        ?: return@withContext OwnedRemovalResult.DatasetMissing
                } else null
                try {
                    if (currentDataset == null) {
                        val counts = store.deleteAllMedia()
                        deleted = counts.first
                        failed = counts.second
                    } else {
                        val rel = MediaPaths.externalRootRel(currentDataset)
                        val entries = volume.listOwned(rel)
                        if (entries != null) {
                            deleteTree(volume, rel, entries) { isFile, removed ->
                                if (isFile) { if (removed) deleted++ else failed++ } else if (!removed) failed++
                            }
                        } else if (volume.strictStat(rel) != FileStat.Missing) {
                            failed++
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    failed++
                }
                when {
                    !registry.isAvailable(volumeId) -> OwnedRemovalResult.VolumeUnavailable(deleted, failed)
                    isExternal && ownedDatasetId() != currentDataset ->
                        OwnedRemovalResult.Partial(deleted, failed + 1)
                    failed > 0 -> OwnedRemovalResult.Partial(deleted, failed)
                    else -> OwnedRemovalResult.Complete(deleted)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                OwnedRemovalResult.Partial(deleted, failed + 1)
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
        val ref = attempt.ref
        return try {
            videoRepository.updateSyncStorageMetadata(
                id = ref.id,
                expectedOldGeneration = expectedOldGeneration,
                volumeId = ref.volumeId,
                storageFormat = when (ref.format) {
                    SyncStorageFormat.PLAIN -> StorageFormat.PLAIN
                    SyncStorageFormat.CTR_V2 -> StorageFormat.CTR_V2
                }.name,
                iv = ref.iv?.copyOf(),
                generation = ref.generation,
                storageState = cn.vectory.syncplayer.storage.StorageState.READY.name,
                fileSize = fileSize,
                remoteModifiedTime = remoteModifiedTime,
                dateSynced = dateSynced,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw SyncException(SyncErrorCode.DATABASE_ERROR, SyncOperation.DOWNLOAD, cause = e)
        }
    }

    // ---- 内部工具 ----

    /** store 调用边界：StorageAccessFailure/IO → 结构化 SyncException；CE/SyncException 先传播。 */
    private suspend fun <T> storeGuarded(
        operation: SyncOperation,
        volumeId: String,
        block: suspend () -> T,
    ): T {
        return try {
            withContext(ioDispatcher) {
                ensureVolumeConfigured(volumeId)
                block()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SyncException) {
            throw e
        } catch (e: StorageAccessFailure) {
            throw SyncException(e.toSyncErrorCode(), operation, cause = e)
        } catch (e: Exception) {
            throw SyncException(SyncErrorCode.STORAGE_IO_TRANSIENT, operation, cause = e)
        }
    }

    private fun volumeOf(volumeId: String): MediaVolume =
        registry.resolve(volumeId)
            ?: throw StorageAccessFailure(StorageAccessFailure.Reason.VOLUME_UNAVAILABLE)

    /** CTR_V2 references always carry datasetId/generation (enforced by [StorageRef.init]); fail closed if not. */
    private fun required(part: String?): String =
        part ?: throw StorageAccessFailure(StorageAccessFailure.Reason.INVALID_REF)

    private fun mediaPath(ref: StorageRef): String = when (ref.format) {
        StorageFormat.PLAIN -> MediaPaths.mediaRelPath(ref.id)
        StorageFormat.CTR_V2 -> MediaPaths.externalMediaRelPath(required(ref.datasetId), ref.id, required(ref.generation))
    }

    private fun thumbPath(ref: StorageRef): String = when (ref.format) {
        StorageFormat.PLAIN -> MediaPaths.thumbRelPath(ref.id)
        StorageFormat.CTR_V2 -> MediaPaths.externalThumbRelPath(required(ref.datasetId), ref.id, required(ref.generation))
    }

    /**
     * 深度优先删除。计数口径与内部卷 [MediaFileStore.deleteAllMedia] 一致：只有**文件**
     * 删除成功计 deleted；目录删除成功不计数，任何条目删除失败计 failed。
     * 非目录也非 regular 的条目（含符号链接）必须能列举为真实目录才递归——
     * [MediaVolume.listOwned] 对符号链接返回 null ⇒ 计失败并跳过，绝不跟随链接遍历。
     */
    private suspend fun deleteTree(
        volume: MediaVolume,
        dir: String,
        entries: List<String>,
        count: (isFile: Boolean, removed: Boolean) -> Unit,
    ) {
        for (name in entries) {
            currentCoroutineContext().ensureActive()
            val child = "$dir/$name"
            val isFile = when (volume.strictStat(child)) {
                FileStat.Missing -> continue
                is FileStat.Exists -> true
                is FileStat.IoError -> {
                    val children = volume.listOwned(child)
                    if (children == null) {
                        count(false, false)
                        continue
                    }
                    deleteTree(volume, child, children, count)
                    false
                }
            }
            count(isFile, volume.delete(child) || volume.strictStat(child) == FileStat.Missing)
        }
    }
}

internal inline fun resolveRemovalRow(read: () -> RefResolution): RefResolution =
    try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        RefResolution.Invalid(SyncErrorCode.DATABASE_ERROR)
    }

internal inline fun scanProbe(probe: () -> MediaProbeState): MediaProbeState =
    try {
        probe()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        MediaProbeState.IO_ERROR
    }

internal suspend fun removeFiles(
    current: RefResolution,
    intent: RemovalIntent,
    requireAvailable: suspend (String) -> Unit,
    probe: suspend (StorageRef, Boolean) -> MediaExistence,
    delete: suspend (StorageRef, Boolean) -> Boolean,
    expected: RemovalSnapshot? = null,
): DeleteOutcome {
    var errorCode = SyncErrorCode.STORAGE_ERROR
    return try {
        when (current) {
            RefResolution.NoRow -> return DeleteOutcome.NoRow
            is RefResolution.Invalid -> return DeleteOutcome.Failed(current.code)
            is RefResolution.Pending -> {
                requireAvailable(current.volumeId)
                return if (intent is RemovalIntent.Orphan) DeleteOutcome.Changed
                else DeleteOutcome.Failed(errorCode)
            }
            is RefResolution.Ready -> Unit
        }

        if (expected != null && !expected.matches(current.snapshot)) return DeleteOutcome.Changed
        val ref = expected?.ref ?: current.snapshot.ref
        requireAvailable(ref.volumeId)
        if (intent is RemovalIntent.Orphan && !intent.expected.matches(current.snapshot)) {
            return DeleteOutcome.Changed
        }
        val mediaMissing = when (probe(ref, false)) {
            MediaExistence.NOT_FOUND -> true
            MediaExistence.EXISTS -> false
            is MediaExistence.IO_ERROR -> return DeleteOutcome.Failed(errorCode)
        }
        if (!mediaMissing) {
            if (intent is RemovalIntent.Orphan) return DeleteOutcome.Changed
            if (!delete(ref, false) && probe(ref, false) != MediaExistence.NOT_FOUND) {
                return DeleteOutcome.Failed(errorCode)
            }
        }

        errorCode = SyncErrorCode.THUMBNAIL_ERROR
        when (probe(ref, true)) {
            MediaExistence.NOT_FOUND -> Unit
            is MediaExistence.IO_ERROR -> return DeleteOutcome.Failed(errorCode)
            MediaExistence.EXISTS -> if (!delete(ref, true) && probe(ref, true) != MediaExistence.NOT_FOUND) {
                return DeleteOutcome.Failed(errorCode)
            }
        }
        if (mediaMissing) DeleteOutcome.AlreadyMissing else DeleteOutcome.Removed
    } catch (e: CancellationException) {
        throw e
    } catch (e: StorageAccessFailure) {
        DeleteOutcome.Failed(e.toSyncErrorCode())
    } catch (e: SyncException) {
        DeleteOutcome.Failed(e.code)
    } catch (_: Exception) {
        DeleteOutcome.Failed(errorCode)
    }
}
