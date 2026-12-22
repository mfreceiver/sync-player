package cn.vectory.syncplayer.sync

import android.os.SystemClock
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncActionType
import cn.vectory.syncplayer.data.model.SyncRelation
import cn.vectory.syncplayer.data.model.SyncOutcome
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.domain.sync.SyncConfigurationGate
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.domain.sync.SyncRunOutcome
import cn.vectory.syncplayer.storage.VolumeIds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import java.util.IdentityHashMap
import java.util.UUID

data class RunKey(val relationId: Long, val nonce: UUID = UUID.randomUUID())

/** Configuration writers enter this gate before acquiring their repository locks. */
internal object SyncConfigurationWrites : SyncConfigurationGate {
    override val mutex = Mutex()
    // Both readers and writers access the revision under mutex.
    override var revision = 0L
        private set

    override suspend fun <T> write(block: suspend () -> T): T = mutex.withLock {
        try {
            block()
        } finally {
            // A failed or cancelled write can have changed one of its backing stores.
            revision++
        }
    }
}

internal class PlanScope(
    val endpoint: DeleteEndpoint,
    val relationCreatedAt: Long,
    val defaultVolume: SyncVolumeTarget,
    val defaultDataset: String?,
    private val relationName: String? = null,
) {
    fun matches(other: PlanScope): Boolean =
        endpoint == other.endpoint && relationCreatedAt == other.relationCreatedAt &&
            defaultVolume == other.defaultVolume && defaultDataset == other.defaultDataset &&
            relationName == other.relationName

    fun matchesRelation(relation: SyncRelation): Boolean =
        relation.id == endpoint.relationId && relation.syncSourceId == endpoint.sourceId &&
            relation.remotePath == endpoint.root && relation.localBasePath == endpoint.localRoot &&
            relation.createdAt == relationCreatedAt && (relationName == null || relation.name == relationName)

    companion object {
        suspend fun capture(endpoint: DeleteEndpoint, relation: SyncRelation, port: SyncStoragePort): PlanScope {
            val target = port.snapshotDefaultVolume()
            val dataset = if (VolumeIds.isExternal(target.volumeId)) port.ownedDatasetId() else null
            return PlanScope(endpoint, relation.createdAt, target, dataset, relation.name)
        }
    }
}

/** Captured under the configuration mutex. Only revalidation and commit hold that mutex. */
internal class VerifiedMirrorConfiguration(
    val relation: SyncRelation,
    val source: SyncSource,
    private val revalidate: suspend () -> Boolean,
) {
    private var revision = SyncConfigurationWrites.revision
    private var current = true

    // Called with SyncConfigurationWrites.mutex held.
    suspend fun isCurrent(): Boolean {
        if (current && revision != SyncConfigurationWrites.revision) {
            current = try {
                revalidate()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            revision = SyncConfigurationWrites.revision
        }
        return current
    }
}

internal sealed interface LocalPlanVersion {
    data object Missing : LocalPlanVersion
    class Ready(val snapshot: RemovalSnapshot) : LocalPlanVersion
    class Pending(val row: VideoItemEntity, val datasetId: String?) : LocalPlanVersion

    fun matches(other: LocalPlanVersion): Boolean = when (this) {
        Missing -> other === Missing
        is Ready -> other is Ready && snapshot.matches(other.snapshot)
        is Pending -> other is Pending && row.id == other.row.id &&
            row.syncRelationId == other.row.syncRelationId && row.relativePath == other.row.relativePath &&
            row.dateSynced == other.row.dateSynced && row.fileSize == other.row.fileSize &&
            row.remoteModifiedTime == other.row.remoteModifiedTime && row.volumeId == other.row.volumeId &&
            row.storageFormat == other.row.storageFormat && datasetId == other.datasetId
    }
}

internal class PlanRowEvidence(
    val action: SyncAction,
    val local: LocalPlanVersion,
    val opaqueId: Int,
    val deleteAuthorization: DeleteAuthorization? = null,
) {
    fun matches(other: PlanRowEvidence): Boolean =
        action == other.action && local.matches(other.local)
}

internal class PreviewPlanEvidence(
    val scope: PlanScope,
    rows: List<PlanRowEvidence>,
    private val scannedAt: Long = SystemClock.elapsedRealtime(),
) {
    val rows = rows.associateBy { it.action.selectionKey }

    fun isFresh(): Boolean = SystemClock.elapsedRealtime() - scannedAt < MAX_AGE_MS

    private companion object {
        const val MAX_AGE_MS = 5 * 60 * 1000L
    }
}

internal class ConfirmedMirrorPlan(
    val planId: Long,
    val selectionRevision: Long,
    val preview: PreviewPlanEvidence,
    actions: List<SyncAction>,
) {
    val rows: List<PlanRowEvidence> = actions.map { action ->
        preview.rows[action.selectionKey]?.takeIf { it.action === action }
            ?: throw SyncException(SyncErrorCode.SCAN_INCOMPLETE, SyncOperation.SCAN)
    }
    private var consumed = false

    /** Called under the engine's storage lock. */
    fun consume(actions: List<SyncAction>): Boolean {
        if (consumed) return false
        consumed = true
        return preview.isFresh() && rows.size == preview.rows.size && rows.size == actions.size &&
            actions.map { it.selectionKey }.toSet().size == rows.size &&
            rows.map { it.action }.toSet() == actions.toSet()
    }

    val localMirrorRemovals: Map<String, RemovalSnapshot> get() = rows
        .filter { it.action.type == SyncActionType.DELETE_LOCAL }
        .associate { it.action.relativePath to (it.local as LocalPlanVersion.Ready).snapshot }

    val bothEndsRemovals: Map<String, RemovalSnapshot> get() = rows
        .filter { it.action.type == SyncActionType.DELETE_BOTH }
        .associate { it.action.relativePath to (it.local as LocalPlanVersion.Ready).snapshot }

    fun deleteAuthorizationsMap(): IdentityHashMap<SyncAction, DeleteAuthorization> {
        val map = IdentityHashMap<SyncAction, DeleteAuthorization>()
        for (row in rows) {
            if (row.action.type == SyncActionType.DELETE_BOTH) {
                val auth = row.deleteAuthorization
                    ?: throw SyncException(SyncErrorCode.SCAN_INCOMPLETE, SyncOperation.SCAN)
                map[row.action] = auth
            }
        }
        return map
    }
}

internal suspend fun SyncStoragePort.capturePlanVersion(row: VideoItemEntity?): LocalPlanVersion {
    if (row == null) return LocalPlanVersion.Missing
    val resolved = resolveRemovalRef(row.id)
    return when (resolved) {
        is RefResolution.Ready -> {
            val current = resolved.snapshot
            val scanned = classifyRemovalRef(row, current.ref.datasetId) as? RefResolution.Ready
            if (scanned == null || !scanned.snapshot.matches(current)) {
                throw SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.SCAN)
            }
            LocalPlanVersion.Ready(current)
        }
        is RefResolution.Pending -> {
            val scanned = classifyRemovalRef(row, null) as? RefResolution.Pending
            if (scanned != resolved) throw SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.SCAN)
            val dataset = if (VolumeIds.isExternal(row.volumeId)) {
                ownedDatasetId() ?: throw SyncException(SyncErrorCode.STORAGE_UNAVAILABLE, SyncOperation.SCAN)
            } else null
            LocalPlanVersion.Pending(row, dataset)
        }
        is RefResolution.Invalid -> throw SyncException(resolved.code, SyncOperation.SCAN)
        RefResolution.NoRow -> throw SyncException(SyncErrorCode.STORAGE_ERROR, SyncOperation.SCAN)
    }
}

internal suspend fun SyncStoragePort.matchesRemoval(expected: RemovalSnapshot): Boolean {
    val current = resolveRemovalRef(expected.ref.id) as? RefResolution.Ready ?: return false
    return expected.matches(current.snapshot) && isVolumeAvailable(expected.ref.volumeId)
}

internal fun String.isCanonicalSyncPath(): Boolean =
    split('/').all { it.isPathComponent() && !it.equals(QUARANTINE_DIRECTORY, ignoreCase = true) }

internal class MirrorRemovalResult(
    var done: Int = 0,
    var held: Int = 0,
    var uncertain: Int = 0,
    var code: SyncErrorCode? = null,
)

data class RunCounts(
    val done: Int = 0,
    val held: Int = 0,
    val failed: Int = 0,
    val uncertain: Int = 0,
    val notStarted: Int = 0,
    val inFlight: Int = 0,
    val code: SyncErrorCode? = null,
)

internal data class SyncRunReceipt(
    val key: RunKey,
    val counts: RunCounts,
    val outcome: SyncRunOutcome,
    val reviewRequired: Boolean = false,
)

/**
 * 运行终态的唯一映射（ADR-045 补记）：正常回执、紧急回执与失败分支的进度相位、`lastSync` 快照、
 * 执行器结果都由同一组运行计数得出。全部完成 → [SyncRunOutcome.SUCCESS]；已有动作完成、失败、
 * 不确定或被扣住 → [SyncRunOutcome.PARTIAL_FAILED]；一个动作都没尝试 → [SyncRunOutcome.FAILED]。
 * 纯函数，留在类外控制类体积。
 */
internal fun decidedOutcome(success: Boolean, counts: RunCounts, actionCount: Int): SyncRunOutcome = when {
    success && counts.done == actionCount -> SyncRunOutcome.SUCCESS
    counts.failed + counts.uncertain + counts.held > 0 || counts.done > 0 -> SyncRunOutcome.PARTIAL_FAILED
    else -> SyncRunOutcome.FAILED
}

/** [decidedOutcome] 的结果对应的进度相位与 `lastSync` 快照状态；三者恒一致。 */
internal fun SyncRunOutcome.progressPhase(): SyncPhase = when (this) {
    SyncRunOutcome.SUCCESS -> SyncPhase.COMPLETED
    SyncRunOutcome.PARTIAL_FAILED -> SyncPhase.PARTIAL_FAILED
    SyncRunOutcome.FAILED -> SyncPhase.FAILED
    SyncRunOutcome.CANCELLED -> SyncPhase.CANCELLED
}

internal fun SyncRunOutcome.outcomeStatus(): SyncOutcome.Status = when (this) {
    SyncRunOutcome.SUCCESS -> SyncOutcome.Status.SUCCESS
    SyncRunOutcome.PARTIAL_FAILED -> SyncOutcome.Status.PARTIAL_FAILED
    SyncRunOutcome.FAILED -> SyncOutcome.Status.FAILED
    SyncRunOutcome.CANCELLED -> SyncOutcome.Status.CANCELLED
}


/** Adds the storage snapshot check to the transport's checks around quarantine. */
internal class ConfirmedRemoteDeleteGuard(
    val verify: suspend (String) -> Boolean,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ConfirmedRemoteDeleteGuard>
}

internal suspend fun isConfirmedRemoteDeleteCurrent(path: String): Boolean =
    currentCoroutineContext()[ConfirmedRemoteDeleteGuard]?.verify?.invoke(path) ?: true
