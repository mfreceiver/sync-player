package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.dao.PendingSyncActionDao
import cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncActionType
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Pending task 持久化的簿记封装（从 [SyncEngine] 上帝类渐进拆分，plan 12.2.0 Task 4）。
 *
 * 职责边界（刻意保持窄）：
 *  - 只封装 pending_sync_action 表的读写与终态标记；
 *  - **不持有任何锁**——所有 `*Locked` 方法的互斥由 [SyncEngine] 的
 *    `storageOperationMutex` 持有后调用（等价迁移：锁编排留在 Engine，
 *    一次同步的生命周期不允许被隐藏到私有协程里）；
 *  - 不编排同步执行本身（`consumeAndExecute` 的 锁 + 执行 + CE 清理 + 终态
 *    顺序仍由 Engine 负责，本类只提供其中 DAO 段的等价实现）。
 *
 * actionGroup 0 encodes downloads, actionGroup 1 encodes local removals,
 * and actionGroup 2 encodes both-ends removals.
 * A malformed persisted batch is rejected as a unit.
 *  - [cancelCleanup] 在 [NonCancellable] 中尝试 markCancelled + deleteByRelationId，
    逐项捕获 DAO 的 Exception（含 CE）：取消清理不因 DAO 的普通故障升级为崩溃，行可能清掉
    也可能留下；原 CancellationException 由调用点在清理正常返回后决定是否重抛，DAO 的 Error 越过 catch；
 *  - [finalize] 不在 NonCancellable 中执行（与原 `consumeAndExecute` 尾段一致），
 *    DAO 异常照常上抛。
 */
internal class SyncPendingTaskManager(
    private val pendingSyncActionDao: PendingSyncActionDao
) {

    /** 迁自原 `SyncEngine.setPendingTask` 锁内体（互斥由 Engine 的 storageOperationMutex 持有）。 */
    suspend fun setPendingTaskLocked(task: PendingSyncTask) {
        val entities = mutableListOf<PendingSyncActionEntity>()
        task.toDownload.forEach { entities.add(toEntity(task, 0, it)) }
        task.toDelete.forEach { entities.add(toEntity(task, 1, it)) }
        task.toDeleteBoth.forEach { entities.add(toEntity(task, 2, it)) }
        pendingSyncActionDao.replaceForRelation(task.relationId, entities)
    }

    private fun toEntity(task: PendingSyncTask, group: Int, action: SyncAction) = PendingSyncActionEntity(
        relationId = task.relationId,
        relationName = task.relationName,
        localBasePath = task.localBasePath,
        actionGroup = group,
        actionType = action.type.name,
        relativePath = action.relativePath,
        fileSize = action.fileSize,
        remoteModifiedTime = action.remoteModifiedTime
    )

    suspend fun readExactRows(task: PendingSyncTask): List<PendingSyncActionEntity>? {
        val rows = pendingSyncActionDao.getByRelationId(task.relationId)
        if (rows.any { it.id <= 0 || it.status != "PENDING" } ||
            rows.map { it.id }.toSet().size != rows.size
        ) return null
        val decoded = decode(task.relationId, rows) ?: return null
        val expectedSize = task.toDownload.size + task.toDelete.size + task.toDeleteBoth.size
        if (rows.size != expectedSize || !matchesTask(decoded, task)) return null
        return rows
    }

    private fun matchesTask(decoded: PendingSyncTask, task: PendingSyncTask): Boolean {
        val headerMatches = decoded.relationName == task.relationName &&
            decoded.localBasePath == task.localBasePath
        val actionsMatch = decoded.toDownload.toSet() == task.toDownload.toSet() &&
            decoded.toDelete.toSet() == task.toDelete.toSet() &&
            decoded.toDeleteBoth.toSet() == task.toDeleteBoth.toSet()
        return headerMatches && actionsMatch
    }

    suspend fun markRunning(relationId: Long) = pendingSyncActionDao.markRunning(relationId)

    /** Legacy relation-only reads may recover downloads. Destructive rows require a RunKey. */
    suspend fun consumePendingTaskLocked(relationId: Long): PendingSyncTask? {
        pendingSyncActionDao.resetRunningToPending(relationId)
        val rows = pendingSyncActionDao.getPendingByRelationId(relationId)
        val task = decode(relationId, rows) ?: return null
        if (task.toDelete.isNotEmpty() || task.toDeleteBoth.isNotEmpty()) return null
        markRunning(relationId)
        return task
    }

    private fun decode(relationId: Long, rows: List<PendingSyncActionEntity>): PendingSyncTask? {
        val first = rows.firstOrNull() ?: return null
        val downloads = mutableListOf<SyncAction>()
        val removals = mutableListOf<SyncAction>()
        val bothEndsRemovals = mutableListOf<SyncAction>()
        val targets = mutableSetOf<String>()
        for (row in rows) {
            val action = decodeRow(relationId, first, row) ?: return null
            if (!targets.add(localTargetPath(first.localBasePath, action))) return null
            when (action.type) {
                SyncActionType.DOWNLOAD -> downloads.add(action)
                SyncActionType.DELETE_LOCAL -> removals.add(action)
                SyncActionType.DELETE_BOTH -> bothEndsRemovals.add(action)
                SyncActionType.SKIP -> return null
            }
        }
        return PendingSyncTask(
            relationId, first.relationName, first.localBasePath, downloads, removals, bothEndsRemovals
        )
    }

    private fun localTargetPath(localBasePath: String, action: SyncAction): String {
        if (action.type != SyncActionType.DOWNLOAD) return action.relativePath
        val base = localBasePath.split('/').filter { it.isNotEmpty() }.joinToString("/")
        return if (base.isEmpty()) action.relativePath else "$base/${action.relativePath}"
    }

    private fun decodeRow(
        relationId: Long,
        first: PendingSyncActionEntity,
        row: PendingSyncActionEntity,
    ): SyncAction? {
        val validHeader = row.relationId == relationId &&
            row.relationName == first.relationName &&
            row.localBasePath == first.localBasePath
        if (!validHeader || !row.relativePath.isCanonicalSyncPath() || row.fileSize < 0) return null
        val type = when (row.actionGroup) {
            0 -> SyncActionType.DOWNLOAD
            1 -> SyncActionType.DELETE_LOCAL
            2 -> SyncActionType.DELETE_BOTH
            else -> return null
        }
        if (row.actionType != type.name) return null
        return SyncAction(type, row.relativePath, row.fileSize, row.remoteModifiedTime)
    }

    /**
     * 迁自原 `consumeAndExecute` 的 CancellationException 清理块：
     * NonCancellable 窄域内尝试 markCancelled + deleteByRelationId，逐项捕获 DAO 的
     * Exception（含 CE）；行可能清掉也可能留下，本方法正常返回后，Engine 的调用点
     * 随后决定是否重抛原 CancellationException。
     */
    suspend fun cancelCleanup(relationId: Long) {
        withContext(NonCancellable) {
            try {
                pendingSyncActionDao.markCancelled(relationId)
            } catch (_: Exception) {
            }
            try {
                pendingSyncActionDao.deleteByRelationId(relationId)
            } catch (_: Exception) {
            }
        }
    }

    /** 迁自原 `consumeAndExecute` 尾段：成功 → markCompleted；失败 → markFailed；随后清行。 */
    suspend fun finalize(relationId: Long, success: Boolean) {
        if (success) pendingSyncActionDao.markCompleted(relationId)
        else pendingSyncActionDao.markFailed(relationId)
        pendingSyncActionDao.deleteByRelationId(relationId)
    }
}
