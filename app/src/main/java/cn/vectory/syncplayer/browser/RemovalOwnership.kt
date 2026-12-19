package cn.vectory.syncplayer.browser

import android.content.Context
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.BrowseItem
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.storage.StorageState
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.sync.syncErrorMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

enum class RemovalOwnership { Unknown, Protected, Standalone }

data class RemovalScope(
    val ownership: RemovalOwnership = RemovalOwnership.Unknown,
    val inSyncRoot: Boolean = false,
)

internal data class SyncPathProtection(
    val isBase: Boolean,
    val containsBase: Boolean,
    val inBase: Boolean,
) {
    val overlaps: Boolean get() = isBase || containsBase || inBase
}

/** Uses library paths, independently of the physical path on either storage volume. */
internal fun canonicalRemovalPath(path: String): String? {
    if (path.any { it == '\\' || it == '\u0000' }) return null
    val components = path.split('/').filter(String::isNotEmpty)
    if (components.any { it == "." || it == ".." }) return null
    return components.joinToString("/")
}

private fun String.isBelow(parent: String): Boolean =
    length > parent.length &&
        (parent.isEmpty() || (startsWith(parent) && this[parent.length] == '/'))

internal class RemovalRoots private constructor(private val paths: Set<String>) {
    fun protection(path: String): SyncPathProtection? {
        val key = canonicalRemovalPath(path) ?: return null
        return canonicalProtection(key)
    }

    private fun canonicalProtection(key: String) = SyncPathProtection(
        isBase = key in paths,
        containsBase = paths.any { it.isBelow(key) },
        inBase = paths.any { key.isBelow(it) },
    )

    fun scope(path: String, row: VideoItemEntity? = null): RemovalScope {
        val key = canonicalRemovalPath(path) ?: return RemovalScope()
        val protection = canonicalProtection(key)
        val inRoot = protection.isBase || protection.inBase
        return when {
            protection.overlaps || row?.syncRelationId != null || row?.remoteModifiedTime != null ->
                RemovalScope(RemovalOwnership.Protected, inRoot)
            key.isBlank() -> RemovalScope()
            else -> RemovalScope(RemovalOwnership.Standalone)
        }
    }

    companion object {
        fun from(paths: List<String>): RemovalRoots? {
            val keys = paths.mapTo(mutableSetOf()) { path ->
                val key = canonicalRemovalPath(path) ?: return null
                if (key.isNotEmpty() && key.isBlank()) return null
                key
            }
            return RemovalRoots(keys)
        }
    }
}

/** READY downloads always store remoteModifiedTime. SET NULL keeps it on detached rows. */
internal fun VideoItemEntity.isStandalone(roots: RemovalRoots): Boolean =
    id > 0 && storageState == StorageState.READY.name &&
        roots.scope(relativePath, this).ownership == RemovalOwnership.Standalone

internal fun isInsideRemovalFolder(path: String, folder: String): Boolean =
    canonicalRemovalPath(path)?.isBelow(folder) == true

internal fun observeRemovalScope(
    item: BrowseItem,
    roots: Flow<RemovalRoots?>,
    videoRepository: VideoRepository,
): Flow<RemovalScope> {
    if (item.isDirectory) return roots.map { it?.scope(item.relativePath) ?: RemovalScope() }
    // Search projections omit syncRelationId and download metadata. Observe the actual row
    // while the menu is open so a rebound or replaced row also updates its permissions.
    val rows = flow {
        emitAll(videoRepository.getItemsInFolder(item.relativePath.substringBeforeLast('/', "")))
    }
    return combine(roots, rows) { currentRoots, folderRows ->
        val row = folderRows.firstOrNull {
            it.id == item.videoItemId && it.relativePath == item.relativePath
        }
        if (row == null || row.storageState != StorageState.READY.name || currentRoots == null) {
            RemovalScope()
        } else {
            currentRoots.scope(row.relativePath, row)
        }
    }.catch {
        if (it is CancellationException) throw it
        emit(RemovalScope())
    }
}

/** In-memory evidence of the media instance the user selected. */
internal class ManualRemovalTarget(private val row: VideoItemEntity) {
    private val iv = row.iv?.copyOf()
    val id: Long get() = row.id
    val path: String get() = row.relativePath

    fun matches(current: VideoItemEntity): Boolean =
        id == current.id && path == current.relativePath &&
            row.syncRelationId == current.syncRelationId &&
            row.remoteModifiedTime == current.remoteModifiedTime && row.dateSynced == current.dateSynced &&
            row.fileSize == current.fileSize && row.volumeId == current.volumeId &&
            row.storageFormat == current.storageFormat && row.generation == current.generation &&
            row.storageState == current.storageState && iv.contentEquals(current.iv)
}

class FolderRemovalSnapshot internal constructor(
    internal val path: String,
    internal val targets: List<ManualRemovalTarget>,
) {
    val fileCount: Int get() = targets.size
}

internal class RemovalScopeChanged :
    SyncException(SyncErrorCode.ACCESS_DENIED, SyncOperation.DELETE)

internal fun removalErrorMessage(error: Throwable, context: Context): String =
    if (error is RemovalScopeChanged) context.getString(R.string.removal_scope_changed)
    else syncErrorMessage(error, context)
