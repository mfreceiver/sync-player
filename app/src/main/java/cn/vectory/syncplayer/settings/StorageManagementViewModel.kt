package cn.vectory.syncplayer.settings

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.local.dao.VideoItemDao
import cn.vectory.syncplayer.data.local.AppDatabase
import cn.vectory.syncplayer.data.local.clearMediaForStorageReset
import cn.vectory.syncplayer.storage.StorageAccessFailure
import cn.vectory.syncplayer.domain.coroutines.IoDispatcher
import cn.vectory.syncplayer.sync.OwnedRemovalResult
import cn.vectory.syncplayer.sync.SyncEngine
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.sync.SyncExternalCandidate
import cn.vectory.syncplayer.sync.SyncSpaceOutcome
import cn.vectory.syncplayer.sync.VOLUME_ID_INTERNAL
import cn.vectory.syncplayer.sync.SyncStoragePort
import cn.vectory.syncplayer.sync.SyncVolumeInfo
import cn.vectory.syncplayer.sync.SyncVolumeTarget
import cn.vectory.syncplayer.sync.toSyncErrorCode
import cn.vectory.syncplayer.ui.util.formatFileSize
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

enum class VolumeOperation { SET_DEFAULT, REGISTER, UNREGISTER }

data class VolumeOperationError(val seq: Long, val operation: VolumeOperation, val code: SyncErrorCode?)

data class StorageState(
    val usableSpaceLabel: String = "—",
    val mediaFileCount: Int = 0,
    val canReset: Boolean = false,
    val isResetting: Boolean = false,
    val resetWarning: String? = null,
    // 外部 SD v2：卷列表（默认存储位置区）与重置可用性（任一有数据的卷不可达 → 禁止全库重置）。
    val volumes: List<SyncVolumeInfo> = emptyList(),
    val externalCandidates: List<SyncExternalCandidate> = emptyList(),
    val pendingUnregisterVolumeId: String? = null,
    val volumeOperationError: VolumeOperationError? = null,
    val inFlightOperation: VolumeOperation? = null,
    val isRefreshing: Boolean = false,
) {
    val volumeOperationsEnabled: Boolean get() = !isResetting && inFlightOperation == null
}

@HiltViewModel
class StorageManagementViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val videoItemDao: VideoItemDao,
    private val database: AppDatabase,
    private val syncEngine: SyncEngine,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    // 外部 SD v2：存储端口，必填（生产由 DI 绑定 DualVolumeSyncStoragePort；测试显式传入）。
    // 设置页对存储的一切读取（含可用空间）都只经端口，不再直接依赖 MediaFileStore。
    private val storagePort: SyncStoragePort,
) : ViewModel() {

    private val _state = MutableStateFlow(StorageState())
    val state: StateFlow<StorageState> = _state.asStateFlow()

    /**
     * refresh 代次失效（epoch）——发布顺序保证。每次 refresh 领取单调递增代次，
     * 任一时刻只有最新代次允许写 _state；旧代次在成功路径与降级路径的发布点都做
     * 代次比对，失配即丢弃，消灭"过期刷新覆盖"。
     */
    private val refreshEpoch = AtomicLong(0)
    private val volumeErrorSequence = AtomicLong(0)
    private val _registrationNotice = MutableStateFlow<Long?>(null)
    val registrationNotice = _registrationNotice.asStateFlow()

    fun clearRegistrationNotice(id: Long) {
        _registrationNotice.compareAndSet(id, null)
    }

    init {
        refresh()
    }

    fun refresh() {
        val epoch = refreshEpoch.incrementAndGet()   // 领取代次；旧 refresh 发布权即时失效
        viewModelScope.launch {
            refreshNow(epoch)
        }
    }

    private suspend fun refreshNow(epoch: Long) {
        _state.update { it.copy(isRefreshing = true) }
        try {
            val count = withContext(ioDispatcher) {
                try { videoItemDao.getTotalItemCount() } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    Log.w(TAG, "Storage count unavailable: code=DATABASE_ERROR")
                    Int.MAX_VALUE  // fail-closed: unknown → treat as "has files" → can reset only
                }
            }
            // 可用空间经存储端口读取（单卷 / 双卷端口同一入口）。端口给出 Unavailable
            // （卷解析失败 / stat 非法 / StorageAccessFailure）或 0 字节时显示 "—"。
            val usableSpaceLabel = withContext(ioDispatcher) {
                try {
                    when (val space = storagePort.usableSpace(SyncVolumeTarget.INTERNAL)) {
                        is SyncSpaceOutcome.Available ->
                            space.usableBytes.takeIf { it > 0L }?.let(::formatFileSize) ?: "—"
                        is SyncSpaceOutcome.Unavailable -> "—"
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) { "—" }
            }
            val syncRunning = syncEngine.progress.value.isRunning
            // 外部 SD v2：卷列表 + 全部有数据的卷必须可达才允许重置（fail-closed：
            // 任一卷不可达 → canReset=false；绝不基于「可达卷」做部分重置）。
            val volumes = withContext(ioDispatcher) {
                try {
                    storagePort.listVolumes()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) { emptyList() }
            }
            val candidates = withContext(ioDispatcher) {
                try {
                    storagePort.listExternalCandidates()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) { emptyList() }
            }
            val allOwnedReachable = withContext(ioDispatcher) {
                try {
                    val owned = storagePort.ownedVolumeIds()
                    owned.isNotEmpty() && owned.all { storagePort.isVolumeAvailable(it) } &&
                        (owned.all { it == VOLUME_ID_INTERNAL } || storagePort.ownedDatasetId() != null)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) { false }
            }
            if (refreshEpoch.get() != epoch) return   // 乱序守卫：发布前自检代次
            _state.update { current ->
                current.copy(
                    usableSpaceLabel = usableSpaceLabel,
                    mediaFileCount = count,
                    canReset = count > 0 && !syncRunning && allOwnedReachable,
                    volumes = volumes,
                    externalCandidates = candidates,
                    pendingUnregisterVolumeId = current.pendingUnregisterVolumeId?.takeIf { id ->
                        volumes.any { it.volumeId == id && it.isExternal }
                    },
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Log.w(TAG, "Storage refresh failed: code=STORAGE_ERROR")
            if (refreshEpoch.get() != epoch) return   // 旧失败不得覆盖新成功
            // 降级：状态不可知 → 禁用重置（fail-closed）；空间显示 "—"。
            _state.update {
                it.copy(
                    usableSpaceLabel = "—",
                    canReset = false,
                    externalCandidates = emptyList(),
                    pendingUnregisterVolumeId = null,
                )
            }
        } finally {
            if (refreshEpoch.get() == epoch) {
                _state.update { it.copy(isRefreshing = false) }
            }
        }
    }

    fun resetStorage() {
        val previous = _state.getAndUpdate {
            if (!it.volumeOperationsEnabled) it
            else it.copy(isResetting = true, resetWarning = null, pendingUnregisterVolumeId = null)
        }
        if (!previous.volumeOperationsEnabled) return
        viewModelScope.launch {
            try {
                withContext(ioDispatcher) {
                    syncEngine.storageOperationMutex.withLock {
                        val owned = storagePort.ownedVolumeIds()
                        check(owned.isNotEmpty())
                        if (owned.any { !storagePort.isVolumeAvailable(it) }) {
                            throw VolumeUnreachableException()
                        }
                        val datasetId = if (owned.any { it != VOLUME_ID_INTERNAL }) {
                            storagePort.ownedDatasetId() ?: throw ResetPartialException(0, 1)
                        } else null

                        var deleted = 0
                        for (volumeId in owned) {
                            val expectedDataset = if (volumeId == VOLUME_ID_INTERNAL) null else datasetId
                            val result = storagePort.removeOwned(volumeId, expectedDataset)
                            deleted += result.deleted
                            when (result) {
                                is OwnedRemovalResult.Complete -> Unit
                                is OwnedRemovalResult.VolumeUnavailable -> throw VolumeUnreachableException()
                                OwnedRemovalResult.DatasetMissing -> throw ResetPartialException(deleted, 1)
                                // Partial always reports at least one failure, whatever a port implementation returns.
                                is OwnedRemovalResult.Partial -> throw ResetPartialException(deleted, maxOf(result.failed, 1))
                            }
                        }
                        database.clearMediaForStorageReset()
                    }
                }
                _state.update { it.copy(resetWarning = null) }
                refreshNow(refreshEpoch.incrementAndGet())
            } catch (e: VolumeUnreachableException) {
                _state.update {
                    it.copy(
                        isResetting = false,
                        resetWarning = context.getString(R.string.storage_reset_volume_unavailable)
                    )
                }
            } catch (e: ResetPartialException) {
                // P1-14：部分删除失败 ⇒ DB 未清（保行），用户可重试 reset。
                _state.update {
                    it.copy(
                        isResetting = false,
                        resetWarning = context.getString(R.string.storage_reset_partial, e.deleted, e.failed)
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Log.w(TAG, "Reset failed: code=STORAGE_ERROR")
                _state.update { it.copy(resetWarning = context.getString(R.string.storage_reset_failed)) }
            } finally {
                _state.update { it.copy(isResetting = false) }
            }
        }
    }

    /** 内部信号：存在不可达卷，重置被拒绝（不用于 UI 文案判断）。 */
    private class VolumeUnreachableException : Exception()

    /** P1-14：部分文件删除失败——reset 未清 DB（保行），携带已删/失败计数供提示。 */
    private class ResetPartialException(val deleted: Int, val failed: Int) : Exception()

    fun setDefaultVolume(volumeId: String) {
        runVolumeOperation(VolumeOperation.SET_DEFAULT) {
            storagePort.setDefaultWriteVolume(volumeId)
        }
    }

    fun registerVolume(volumeId: String? = null) {
        runVolumeOperation(VolumeOperation.REGISTER) {
            if (volumeId == null) storagePort.registerExternalVolume() != null
            else storagePort.registerExternalVolume(volumeId)
        }
    }

    fun requestUnregister(volumeId: String) {
        _state.update { current ->
            if (current.volumeOperationsEnabled && current.pendingUnregisterVolumeId == null &&
                current.volumes.any { it.volumeId == volumeId && it.isExternal }
            ) {
                current.copy(pendingUnregisterVolumeId = volumeId)
            } else {
                current
            }
        }
    }

    fun dismissUnregister() {
        _state.update { it.copy(pendingUnregisterVolumeId = null) }
    }

    fun confirmUnregister(volumeId: String? = _state.value.pendingUnregisterVolumeId) {
        if (volumeId == null) return
        runVolumeOperation(VolumeOperation.UNREGISTER, confirmedVolumeId = volumeId) {
            val stillRegistered = storagePort.listVolumes().any {
                it.volumeId == volumeId && it.isExternal
            }
            !stillRegistered || storagePort.unregisterExternalVolume(volumeId)
        }
    }

    private fun runVolumeOperation(
        operation: VolumeOperation,
        confirmedVolumeId: String? = null,
        action: suspend () -> Boolean,
    ) {
        fun canStart(current: StorageState): Boolean =
            current.volumeOperationsEnabled &&
                (confirmedVolumeId == null || current.pendingUnregisterVolumeId == confirmedVolumeId)

        val previous = _state.getAndUpdate {
            if (!canStart(it)) it
            else it.copy(inFlightOperation = operation, volumeOperationError = null, pendingUnregisterVolumeId = null)
        }
        if (!canStart(previous)) return

        viewModelScope.launch {
            fun failure(code: SyncErrorCode? = null) =
                VolumeOperationError(volumeErrorSequence.incrementAndGet(), operation, code)

            try {
                val error = try {
                    if (withContext(ioDispatcher) { action() }) null else failure()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SyncException) {
                    failure(e.code)
                } catch (e: StorageAccessFailure) {
                    failure(e.toSyncErrorCode())
                } catch (_: Exception) {
                    failure()
                }
                _state.update { it.copy(volumeOperationError = error) }
                if (error == null && operation == VolumeOperation.REGISTER) {
                    _registrationNotice.value = volumeErrorSequence.incrementAndGet()
                }
                refreshNow(refreshEpoch.incrementAndGet())
            } finally {
                _state.update { it.copy(inFlightOperation = null) }
            }
        }
    }

    companion object {
        private const val TAG = "StorageManagementVM"
    }
}
