package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.storage.MediaExistence
import cn.vectory.syncplayer.storage.MediaProbeState
import cn.vectory.syncplayer.storage.StorageAccessFailure
import cn.vectory.syncplayer.storage.StorageRef
import cn.vectory.syncplayer.storage.TmpProbeState
import cn.vectory.syncplayer.storage.VolumeIds
import java.io.OutputStream
/**
 * 包 B 的存储端口层（外部 SD 加密媒体存储 v2，任务包 B）。
 *
 * sync 层只依赖 [SyncStoragePort] 这一个抽象，不直接触碰 A 的
 * [cn.vectory.syncplayer.storage.MediaFileStore] /
 * [cn.vectory.syncplayer.storage.MediaVolumeRegistry]。生产代码只有一个实现：
 *  - [DualVolumeSyncStoragePort]：由 di/SyncModule.kt 绑定为 [SyncStoragePort]，包装 A 的
 *    冻结契约实现（StorageRef/WriteAttempt/VolumeResolver/StorageAccessFailure），
 *    负责 (a) StorageAccessFailure → [SyncException] 新错误码的 sink 边界转换，
 *    (b) 卷登记/默认卷的持久化恢复（UserPreferences）。
 * 消费者（[SyncEngine] / [SyncDeleteExecutor] / [SyncDownloadPipeline] 等）的 storagePort
 * 参数一律必填、没有默认实现；单元测试显式传入测试替身（mock / fake，或仅存在于测试
 * 源集的单内部卷适配 LegacySyncStoragePort）。
 *
 * 语义约束（设计文档 §同步，冻结）：
 *  - 每轮同步在 storageOperationMutex 内对默认卷做一次快照（[snapshotDefaultVolume]）；
 *  - existing 行按其自身 volumeId 选目标（[resolveRef] → 非 null 时沿用其卷），
 *    切换默认卷只影响新文件；
 *  - 写路径三阶段：newAttempt → openWriteSink → finalize/verifyReadable；
 *  - DB 提交走 CAS（[updateSyncStorageMetadata] 的 expectedOldGeneration），0 行即失败；
 *  - 卷不可用必须表现为结构化错误（[SyncErrorCode.STORAGE_UNAVAILABLE] 或 probe
 *    IO_ERROR → E8），绝不因“缺卡”推导出删除。
 */
const val VOLUME_ID_INTERNAL = VolumeIds.INTERNAL

/** 媒体文件在卷上的持久化格式（对应契约 StorageFormat；legacy 单卷为 PLAIN）。 */
enum class SyncStorageFormat { PLAIN, CTR_V2 }

/** 写入目标卷。 */
data class SyncVolumeTarget(val volumeId: String) {
    companion object {
        val INTERNAL = SyncVolumeTarget(VOLUME_ID_INTERNAL)
    }
}

/**
 * 一个媒体行的存储引用快照（对应契约 StorageRef；包内镜像，字段同构）。
 */
data class SyncStorageRef(
    val id: Long,
    val volumeId: String,
    val datasetId: String? = null,
    val generation: String? = null,
    val format: SyncStorageFormat = SyncStorageFormat.PLAIN,
    val iv: ByteArray? = null,
    val plainSize: Long = 0L,
)

/**
 * 一次写尝试（对应契约 WriteAttempt）。[impl] 携带 A 的真实 attempt（legacy 实现为
 * 纯镜像值，impl=null）；外部卷每次 attempt 刷新 generation/IV，失败全量重下不续写。
 */
class SyncWriteAttempt(
    val ref: SyncStorageRef,
    val attemptId: String,
    internal val impl: Any? = null,
) {
    val id: Long get() = ref.id
    val target: SyncVolumeTarget get() = SyncVolumeTarget(ref.volumeId)
}

/** 按卷读取可用空间的结果：读失败/卷离线结构化为错误码，不回退 Throwable.message。 */
sealed interface SyncSpaceOutcome {
    data class Available(val usableBytes: Long) : SyncSpaceOutcome
    data class Unavailable(val code: SyncErrorCode) : SyncSpaceOutcome
}

/** 设置页卷信息（用户可见层只拿标签资源，不暴露 UUID/路径）。 */
data class SyncVolumeInfo(
    val volumeId: String,
    val isExternal: Boolean,
    val isAvailable: Boolean,
    val usableBytes: Long? = null,
    val ownsRows: Boolean = false,
    val isDefault: Boolean = false,
    val totalBytes: Long? = null,
)

/** volumeId is for routing operations. Only label is user-facing. */
data class SyncExternalCandidate(val volumeId: String, val label: String, val isRegistered: Boolean)

/**
 * sync 包对存储层的唯一依赖面。所有方法 suspend；底层阻塞 IO 由实现方负责调度。
 */
interface SyncStoragePort {

    /** Removal-only APIs. Defaults cannot certify absence or authorize DB cleanup. */
    suspend fun resolveRemovalRef(id: Long): RefResolution =
        RefResolution.Invalid(SyncErrorCode.STORAGE_ERROR)

    suspend fun probeRemoval(snapshot: RemovalSnapshot): MediaExistence =
        throw SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.DELETE)

    suspend fun removeLocalFiles(id: Long, intent: RemovalIntent): DeleteOutcome =
        DeleteOutcome.Failed(SyncErrorCode.STORAGE_ERROR)

    /** Remove bytes belonging to this exact READY version under the storage operation lock. */
    suspend fun removeConfirmedFiles(expected: RemovalSnapshot): DeleteOutcome =
        DeleteOutcome.Failed(SyncErrorCode.STORAGE_ERROR)

    /** Current persisted dataset identity, without creating one. */
    suspend fun ownedDatasetId(): String? = null

    suspend fun removeOwned(volumeId: String, datasetId: String? = null): OwnedRemovalResult =
        OwnedRemovalResult.Partial(deleted = 0, failed = 1)


    /** 当前默认写入卷快照（调用方须在 storageOperationMutex 内取一次，整轮复用）。 */
    suspend fun snapshotDefaultVolume(): SyncVolumeTarget

    /** 读取某媒体行的存储引用；无引用（新文件）或引用不合法返回 null。 */
    suspend fun resolveRef(id: Long): SyncStorageRef?

    suspend fun defaultWriteVolumeId(): String

    /** 校验并持久化默认写入卷；返回 false 表示卷不存在/不可激活。 */
    suspend fun setDefaultWriteVolume(volumeId: String): Boolean

    fun isExternalVolume(volumeId: String): Boolean

    /** 卷此刻是否可达（legacy：内部卷恒 true）。 */
    fun isVolumeAvailable(volumeId: String): Boolean

    suspend fun listVolumes(): List<SyncVolumeInfo>

    suspend fun listExternalCandidates(): List<SyncExternalCandidate> = emptyList()

    /**
     * 冷启动恢复钩子（默认 no-op）：恢复持久化登记与默认写入卷。
     * 生产实现应在 Provider 首次读卡前调用（SyncPlayerApp / DI 初始化侧）；
     * 同步开始与设置页刷新也会经 snapshotDefaultVolume/listVolumes 幂等恢复。
     */
    suspend fun restoreVolumesAtStartup() {}

    /** Compatibility entry point for a single unregistered candidate. */
    suspend fun registerExternalVolume(): String? {
        val candidate = listExternalCandidates().singleOrNull { !it.isRegistered } ?: return null
        return candidate.volumeId.takeIf { registerExternalVolume(it) }
    }

    /** Register the specified mounted candidate after checking its storage capabilities. */
    suspend fun registerExternalVolume(volumeId: String): Boolean = false

    /** 设置页显式注销外部卷（不影响已打开 FD）；默认卷被注销时回落内部卷。 */
    suspend fun unregisterExternalVolume(volumeId: String): Boolean

    // ---- 写路径（三阶段提交） ----

    suspend fun newAttempt(id: Long, target: SyncVolumeTarget, expectedLength: Long): SyncWriteAttempt

    /** 打开写 sink；实现必须在边界把底层 IO/加密异常转换为 [SyncException]。 */
    suspend fun openWriteSink(attempt: SyncWriteAttempt): OutputStream

    suspend fun finalize(attempt: SyncWriteAttempt): Boolean

    suspend fun verifyReadable(attempt: SyncWriteAttempt)

    /** 取消未 finalize 的 tmp（attempt 未知时为安全 no-op）。 */
    suspend fun cancel(attempt: SyncWriteAttempt)

    suspend fun probePendingTmp(attempt: SyncWriteAttempt): TmpProbeState

    /** 删除已 finalize 的媒体文件（回滚用，幂等）。 */
    suspend fun deleteFinal(attempt: SyncWriteAttempt): Boolean

    /**
     * 扫描期本地 final 探测。卷不可用必须返回 [MediaProbeState.IO_ERROR]（→ E8
     * 清空 toDownload/toDelete，绝不按缺卡推导删除）。
     */
    suspend fun probeFinalized(id: Long, expectedSize: Long): MediaProbeState

    /**
     * 文件级 final 探测（不读 DB）：调用方已按行分类并持有 ref。卷不可用返回 [MediaProbeState.IO_ERROR]；
     * 仅 CancellationException 传播——store 抛出的任何其它异常都在端口边界折叠为 IO_ERROR。
     */
    suspend fun probeFinalized(ref: StorageRef, expectedSize: Long): MediaProbeState

    // ---- 空间 ----

    suspend fun usableSpace(target: SyncVolumeTarget): SyncSpaceOutcome

    // ---- 删除 / 存在性（按行路由到其所在卷） ----

    /**
     * 存在性探测的「不确定」有两种等价表达：返回 [MediaExistence.IO_ERROR]，或抛结构化
     * [SyncException]（如缺卡 → `STORAGE_UNAVAILABLE`、卷 IO 故障 → `STORAGE_IO_TRANSIENT`）。
     * [removeLocalFiles] 对两者同样 fail-closed：保留 DB 行、不删文件；任何调用方都不得把异常
     * 当作 [MediaExistence.NOT_FOUND]（红线：探测失败绝不按「猜测不存在」删除）。
     */
    suspend fun checkMediaExistence(id: Long): MediaExistence
    suspend fun checkThumbExistence(id: Long): MediaExistence
    suspend fun deleteMedia(id: Long): Boolean
    suspend fun deleteThumb(id: Long): Boolean

    // ---- 缩略图写入（两阶段写留在 MediaFileStore；异常原样传播） ----

    /**
     * 按 id 写缩略图：**只用于内部卷行**。调用方（metadata extractor 的 writeThumbRouted）的完整路由
     * （ADR-030 的 fail-closed 三态）：外部卷行且 `CTR_V2` + iv + generation 齐全 ⇒ 按已提交 ref 走 [writeThumb]
     * 的 ref 重载；确切的 internal + PLAIN 行 ⇒ 走这里；其余一律不写、只记安全日志（`ROW_UNREADABLE` /
     * `ROW_MISSING` / `METADATA_INCOMPLETE` / `ROUTE_MISMATCH`），绝不回退到这里——这个重载落的是内部明文路径。
     * 端口只做转发：这里不做任何捕获、重试或错误翻译，store 抛出的异常原样传播
     * （by-id 不经 `storageIo` 包装，store 的 `IOException` 原样抛出）。写失败的后果由调用方决定：
     * 视频的缩略图 pass 独立于元数据提取，按「非致命 miss」处理、元数据照常提交；图片的缩略图写入
     * 在同一个提取保护区内，写失败按提取失败早退——不提交宽高 / 拍摄时间，既有列值保留。
     * CancellationException 永不被吞。大小上限校验与 tmp→rename 两阶段提交都在
     * [cn.vectory.syncplayer.storage.MediaFileStore.writeThumb] 内（两个重载共用同一段实现；
     * rename 未发生同样算写失败、由 store 抛 `IOException`），端口不得复制、不得弱化。
     */
    suspend fun writeThumb(id: Long, bytes: ByteArray)

    /**
     * 按已提交 ref 写缩略图：ref 决定卷与格式（external CTR_V2 为 GCM tmp→原子 rename，
     * internal 明文 tmp→rename）。语义同按 id 的 [writeThumb]：纯转发，异常原样传播，
     * CancellationException 永不被吞；两阶段写与大小上限留在 MediaFileStore。store 内部经
     * `storageIo` 包装：IO 失败上抛 `StorageAccessFailure(IO_TRANSIENT)`，cause 是 store 抛出的
     * `IOException`（权限 / 空间不足另分类为 `SyncException` 的 `ACCESS_DENIED` / `INSUFFICIENT_SPACE`）。
     */
    suspend fun writeThumb(ref: StorageRef, bytes: ByteArray)

    /** 有 DB 行占用的卷集合（重置前可用性检查用）。 */
    suspend fun ownedVolumeIds(): Set<String>

    /** 删除某卷上本应用 dataset 的全部媒体（重置用，替代 deleteAllMedia）。 */
    suspend fun deleteAllOwned(volumeId: String, datasetId: String? = null): Pair<Int, Int>

    /**
     * CAS 提交同步元数据（storageState → READY）。expectedOldGeneration 非 null 时按
     * 世代比较，0 行受影响即失败（不复活并发删除行）。attempt.ref 携带卷/格式/IV/世代。
     */
    suspend fun updateSyncStorageMetadata(
        attempt: SyncWriteAttempt,
        expectedOldGeneration: String?,
        fileSize: Long,
        remoteModifiedTime: Long?,
        dateSynced: Long,
    ): Int
}

/** 契约 [StorageAccessFailure.Reason] → 新 [SyncErrorCode]（设计 §错误映射）。 */
internal fun StorageAccessFailure.toSyncErrorCode(): SyncErrorCode = when (reason) {
    StorageAccessFailure.Reason.VOLUME_UNAVAILABLE -> SyncErrorCode.STORAGE_UNAVAILABLE
    StorageAccessFailure.Reason.IO_TRANSIENT -> SyncErrorCode.STORAGE_IO_TRANSIENT
    StorageAccessFailure.Reason.KEY_UNAVAILABLE -> SyncErrorCode.KEY_UNAVAILABLE
    StorageAccessFailure.Reason.INVALID_REF -> SyncErrorCode.STORAGE_ERROR
}
