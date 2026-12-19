package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.storage.StorageFormat
import cn.vectory.syncplayer.storage.StorageRef
import cn.vectory.syncplayer.storage.StorageState
import cn.vectory.syncplayer.storage.VolumeIds

/** Comparison is by persisted values (including IV contents). Never log a snapshot. */
class RemovalSnapshot(
    val ref: StorageRef,
    val relationId: Long?,
    val relativePath: String,
    val dateSynced: Long,
    val remoteModifiedTime: Long?,
) {
    /** StorageRef equality omits datasetId, which is part of the external file path. */
    fun matches(other: RemovalSnapshot): Boolean =
        ref == other.ref && ref.datasetId == other.ref.datasetId &&
            relationId == other.relationId && relativePath == other.relativePath &&
            dateSynced == other.dateSynced && remoteModifiedTime == other.remoteModifiedTime
}

sealed interface RefResolution {
    data object NoRow : RefResolution
    data class Pending(val id: Long, val volumeId: String) : RefResolution
    data class Ready(val snapshot: RemovalSnapshot) : RefResolution
    data class Invalid(val code: SyncErrorCode) : RefResolution
}

sealed interface RemovalIntent {
    data object LocalCopy : RemovalIntent
    data object BothEnds : RemovalIntent
    data class Orphan(val expected: RemovalSnapshot) : RemovalIntent
}

/** Filesystem result only. Caller owns the lock, remote acknowledgement and DB transaction. */
sealed interface DeleteOutcome {
    data object Removed : DeleteOutcome
    data object AlreadyMissing : DeleteOutcome
    data object NoRow : DeleteOutcome
    data object Changed : DeleteOutcome
    data class Failed(val code: SyncErrorCode) : DeleteOutcome
}

sealed interface OwnedRemovalResult {
    val deleted: Int
    val failed: Int
    data class Complete(override val deleted: Int) : OwnedRemovalResult {
        override val failed: Int get() = 0
    }
    data class VolumeUnavailable(override val deleted: Int = 0, override val failed: Int = 0) : OwnedRemovalResult
    data object DatasetMissing : OwnedRemovalResult {
        override val deleted: Int get() = 0
        override val failed: Int get() = 0
    }
    data class Partial(override val deleted: Int, override val failed: Int) : OwnedRemovalResult
}

internal fun String?.isPathComponent(): Boolean =
    !isNullOrBlank() && this != "." && this != ".." && none { it == '/' || it == '\\' || it == '\u0000' }

/** Row → storage reference classification shared by every caller that resolves a DB row to a file. */
internal sealed interface RowRefResolution {
    data class Pending(val id: Long, val volumeId: String) : RowRefResolution
    data class Ready(val ref: StorageRef) : RowRefResolution
    data object Invalid : RowRefResolution
}

/**
 * Pure classification of persisted storage columns. Anything that is not exactly one of the
 * two legal layouts is [RowRefResolution.Invalid]: callers must fail closed on it, never
 * infer "file missing" from a malformed row (it may hold a real file under another format).
 * Volume reachability is the caller's check.
 */
internal fun resolveRowRef(
    id: Long,
    volumeId: String,
    storageFormat: String,
    storageState: String,
    fileSize: Long,
    generation: String?,
    iv: ByteArray?,
    datasetId: String?,
): RowRefResolution {
    val invalid = RowRefResolution.Invalid
    if (id <= 0 || fileSize < 0) return invalid
    val format = when {
        volumeId == VolumeIds.INTERNAL && storageFormat == StorageFormat.PLAIN.name -> StorageFormat.PLAIN
        VolumeIds.externalUuid(volumeId).isPathComponent() && storageFormat == StorageFormat.CTR_V2.name ->
            StorageFormat.CTR_V2
        else -> return invalid
    }
    if (storageState == StorageState.PENDING.name) {
        // A pending download owns no bytes yet: both fields must be absent.
        return if (iv == null && generation == null) RowRefResolution.Pending(id, volumeId) else invalid
    }
    if (storageState != StorageState.READY.name) return invalid
    val ref = when (format) {
        StorageFormat.PLAIN -> {
            if (iv != null || generation != null) return invalid
            StorageRef.internal(id, fileSize)
        }
        StorageFormat.CTR_V2 -> {
            if (iv?.size != 8 || !generation.isPathComponent() || !datasetId.isPathComponent()) return invalid
            StorageRef(id, volumeId, datasetId, generation, format, iv, fileSize)
        }
    }
    return RowRefResolution.Ready(ref)
}

internal fun classifyRemovalRef(row: VideoItemEntity?, datasetId: String?): RefResolution {
    if (row == null) return RefResolution.NoRow
    return when (val resolved = resolveRowRef(
        row.id, row.volumeId, row.storageFormat, row.storageState, row.fileSize, row.generation, row.iv, datasetId
    )) {
        is RowRefResolution.Pending -> RefResolution.Pending(resolved.id, resolved.volumeId)
        RowRefResolution.Invalid -> RefResolution.Invalid(SyncErrorCode.STORAGE_ERROR)
        is RowRefResolution.Ready -> RefResolution.Ready(
            RemovalSnapshot(
                resolved.ref, row.syncRelationId, row.relativePath, row.dateSynced, row.remoteModifiedTime
            )
        )
    }
}
