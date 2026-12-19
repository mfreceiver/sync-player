package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.dao.PendingSyncActionDao
import cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity
import cn.vectory.syncplayer.data.model.SyncAction
import cn.vectory.syncplayer.data.model.SyncActionType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Task 4 迁移测试：[SyncPendingTaskManager] 从 [SyncEngine] 迁出后的行为等价性。
 *
 * 覆盖 plan 12.2.0 remediation T4-C1：
 *  - actionGroup 0=download / 1=delete / 2=delete-both 实体映射；
 *  - 坏 actionType 阻断整个批次；
 *  - `consumePendingTaskLocked` 空表 → null 且不 markRunning；仅合法下载 → markRunning；
 *  - 含 toDelete / toDeleteBoth 的 legacy 消费被拒绝（删除只走确认计划，阶段 3 之前不恢复）；
 *  - `cancelCleanup` 吞 DAO 异常（NonCancellable 清理不得把 DB 故障升级为崩溃）；
 *  - `finalize` 成功 → markCompleted + deleteByRelationId；失败 → markFailed + deleteByRelationId。
 */
class SyncPendingTaskManagerTest {

    private val dao = mockk<PendingSyncActionDao>(relaxed = true)
    private val sut = SyncPendingTaskManager(dao)

    private val task = PendingSyncTask(
        relationId = 1L,
        relationName = "r",
        localBasePath = "videos",
        toDownload = listOf(SyncAction(SyncActionType.DOWNLOAD, "a.mp4", 10L, 5L)),
        toDelete = listOf(SyncAction(SyncActionType.DELETE_LOCAL, "b.mp4", 20L, 0L)),
        toDeleteBoth = listOf(SyncAction(SyncActionType.DELETE_BOTH, "c.mp4", 30L, 0L))
    )

    private fun pendingEntity(group: Int, actionType: String, path: String) = PendingSyncActionEntity(
        relationId = 1L, relationName = "r", localBasePath = "videos", actionGroup = group,
        actionType = actionType, relativePath = path, fileSize = 1L, remoteModifiedTime = 0L
    )

    @Test
    fun `setPendingTaskLocked maps download to group 0, delete to group 1 and delete both to group 2`() = runTest {
        sut.setPendingTaskLocked(task)

        coVerify {
            dao.replaceForRelation(1L, match { e ->
                e.size == 3 &&
                    e[0].actionGroup == 0 && e[0].actionType == "DOWNLOAD" &&
                    e[1].actionGroup == 1 && e[1].actionType == "DELETE_LOCAL" &&
                    e[2].actionGroup == 2 && e[2].actionType == "DELETE_BOTH"
            })
        }
    }

    @Test
    fun `consumePendingTaskLocked returns null when no pending rows`() = runTest {
        coEvery { dao.getPendingByRelationId(1L) } returns emptyList()

        assertNull(sut.consumePendingTaskLocked(1L))
        coVerify(exactly = 0) { dao.markRunning(any()) }
    }

    @Test
    fun `consumePendingTaskLocked rejects bad actionType without changing row status`() = runTest {
        coEvery { dao.getPendingByRelationId(1L) } returns listOf(
            pendingEntity(0, "GARBAGE", "a.mp4"),
            pendingEntity(1, "ALSO_BAD", "b.mp4")
        )

        assertNull(sut.consumePendingTaskLocked(1L))
        coVerify(exactly = 0) { dao.markRunning(any()); dao.deleteByRelationId(any()) }
    }

    @Test
    fun `legacy destructive rows are left pending`() = runTest {
        coEvery { dao.getPendingByRelationId(1L) } returns listOf(pendingEntity(1, "DELETE_LOCAL", "a.mp4"))
        assertNull(sut.consumePendingTaskLocked(1L))
        coVerify(exactly = 0) { dao.markRunning(any()); dao.deleteByRelationId(any()) }
    }

    @Test
    fun `legacy consume rejects pending delete both rows even alongside downloads`() = runTest {
        coEvery { dao.getPendingByRelationId(1L) } returnsMany listOf(
            listOf(pendingEntity(2, "DELETE_BOTH", "a.mp4")),
            listOf(pendingEntity(0, "DOWNLOAD", "b.mp4"), pendingEntity(2, "DELETE_BOTH", "c.mp4")),
        )

        repeat(2) { assertNull(sut.consumePendingTaskLocked(1L)) }
        coVerify(exactly = 0) { dao.markRunning(any()); dao.deleteByRelationId(any()) }
    }

    @Test
    fun `consumePendingTaskLocked still runs a download only task`() = runTest {
        coEvery { dao.getPendingByRelationId(1L) } returns listOf(
            pendingEntity(0, "DOWNLOAD", "a.mp4").copy(id = 1, fileSize = 10, remoteModifiedTime = 5)
        )

        val consumed = sut.consumePendingTaskLocked(1L)

        assertNotNull(consumed)
        assertEquals(SyncActionType.DOWNLOAD, consumed?.toDownload?.single()?.type)
        coVerify(exactly = 1) { dao.markRunning(1L) }
    }

    @Test
    fun `exact read rejects duplicate identities and unexpected action types`() = runTest {
        val download = pendingEntity(0, "DOWNLOAD", "a.mp4").copy(id = 1, fileSize = 10, remoteModifiedTime = 5)
        val removal = pendingEntity(1, "DELETE_LOCAL", "b.mp4").copy(id = 2, fileSize = 20)
        val both = pendingEntity(2, "DELETE_BOTH", "c.mp4").copy(id = 3, fileSize = 30)
        coEvery { dao.getByRelationId(1L) } returnsMany listOf(
            listOf(download, removal, both),
            listOf(download, removal, both.copy(id = 1)),
            listOf(download, removal, both.copy(actionGroup = 1)),
            listOf(download, removal, both.copy(relativePath = "replacement.mp4")),
            listOf(download, removal),
        )
        assertEquals(listOf(download, removal, both), sut.readExactRows(task))
        repeat(4) { assertNull(sut.readExactRows(task)) }
        coVerify(exactly = 0) { dao.markRunning(any()); dao.deleteByRelationId(any()) }
    }

    @Test
    fun `exact read rejects cross-type actions targeting the same local path`() = runTest {
        val sameDeleteBoth = PendingSyncTask(
            relationId = 1L,
            relationName = "r",
            localBasePath = "videos",
            toDownload = emptyList(),
            toDelete = listOf(SyncAction(SyncActionType.DELETE_LOCAL, "videos/a.mp4", 1L, 0L)),
            toDeleteBoth = listOf(SyncAction(SyncActionType.DELETE_BOTH, "videos/a.mp4", 1L, 0L)),
        )
        val downloadAndLocal = PendingSyncTask(
            relationId = 1L,
            relationName = "r",
            localBasePath = "videos",
            toDownload = listOf(SyncAction(SyncActionType.DOWNLOAD, "a.mp4", 1L, 0L)),
            toDelete = listOf(SyncAction(SyncActionType.DELETE_LOCAL, "videos/a.mp4", 1L, 0L)),
        )
        val downloadAndBoth = PendingSyncTask(
            relationId = 1L,
            relationName = "r",
            localBasePath = "videos",
            toDownload = listOf(SyncAction(SyncActionType.DOWNLOAD, "a.mp4", 1L, 0L)),
            toDelete = emptyList(),
            toDeleteBoth = listOf(SyncAction(SyncActionType.DELETE_BOTH, "videos/a.mp4", 1L, 0L)),
        )
        coEvery { dao.getByRelationId(1L) } returnsMany listOf(
            listOf(
                pendingEntity(1, "DELETE_LOCAL", "videos/a.mp4").copy(id = 1),
                pendingEntity(2, "DELETE_BOTH", "videos/a.mp4").copy(id = 2),
            ),
            listOf(
                pendingEntity(0, "DOWNLOAD", "a.mp4").copy(id = 3),
                pendingEntity(1, "DELETE_LOCAL", "videos/a.mp4").copy(id = 4),
            ),
            listOf(
                pendingEntity(0, "DOWNLOAD", "a.mp4").copy(id = 5),
                pendingEntity(2, "DELETE_BOTH", "videos/a.mp4").copy(id = 6),
            ),
        )

        assertNull(sut.readExactRows(sameDeleteBoth))
        assertNull(sut.readExactRows(downloadAndLocal))
        assertNull(sut.readExactRows(downloadAndBoth))
    }

    @Test
    fun `exact read accepts same filename under different directories`() = runTest {
        val differentDirs = PendingSyncTask(
            relationId = 1L,
            relationName = "r",
            localBasePath = "videos",
            toDownload = emptyList(),
            toDelete = listOf(SyncAction(SyncActionType.DELETE_LOCAL, "videos/dir1/a.mp4", 1L, 0L)),
            toDeleteBoth = listOf(SyncAction(SyncActionType.DELETE_BOTH, "videos/dir2/a.mp4", 1L, 0L)),
        )
        val downloadUnderBaseVsRoot = PendingSyncTask(
            relationId = 1L,
            relationName = "r",
            localBasePath = "videos",
            toDownload = listOf(SyncAction(SyncActionType.DOWNLOAD, "a.mp4", 1L, 0L)),
            toDelete = listOf(SyncAction(SyncActionType.DELETE_LOCAL, "a.mp4", 1L, 0L)),
        )
        val dirRows = listOf(
            pendingEntity(1, "DELETE_LOCAL", "videos/dir1/a.mp4").copy(id = 1),
            pendingEntity(2, "DELETE_BOTH", "videos/dir2/a.mp4").copy(id = 2),
        )
        val baseVsRootRows = listOf(
            pendingEntity(0, "DOWNLOAD", "a.mp4").copy(id = 3),
            pendingEntity(1, "DELETE_LOCAL", "a.mp4").copy(id = 4),
        )
        coEvery { dao.getByRelationId(1L) } returnsMany listOf(dirRows, baseVsRootRows)

        assertEquals(dirRows, sut.readExactRows(differentDirs))
        assertEquals(baseVsRootRows, sut.readExactRows(downloadUnderBaseVsRoot))
    }

    @Test
    fun `cancelCleanup swallows DAO failures`() = runTest {
        coEvery { dao.markCancelled(1L) } throws RuntimeException("db down")
        coEvery { dao.deleteByRelationId(1L) } throws RuntimeException("db down")

        sut.cancelCleanup(1L) // 不得抛出

        coVerify(exactly = 1) { dao.markCancelled(1L) }
        coVerify(exactly = 1) { dao.deleteByRelationId(1L) }
    }

    @Test
    fun `finalize marks completed on success and failed otherwise`() = runTest {
        sut.finalize(1L, true)
        coVerify(exactly = 1) { dao.markCompleted(1L) }
        coVerify(exactly = 1) { dao.deleteByRelationId(1L) }

        sut.finalize(1L, false)
        coVerify(exactly = 1) { dao.markFailed(1L) }
        coVerify(exactly = 2) { dao.deleteByRelationId(1L) }
    }
}
