package cn.vectory.syncplayer.data.local

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity
import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import cn.vectory.syncplayer.data.local.entity.ScanEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.domain.model.MediaKind
import cn.vectory.syncplayer.sync.SyncConfigurationWrites
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class DatabaseV6Test {
    private lateinit var db: AppDatabase
    private lateinit var staging: ScanStagingStore

    @Before
    fun setup() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        runBlocking { db.insertTestRelations(1, 2) }
        staging = ScanStagingStore(db)
    }

    @After
    fun teardown() {
        db.close()
    }

    @Test
    fun stagedEntriesBecomeReadableOnlyAfterCompleteEnumeration() = runBlocking {
        val scanId = staging.openScan(1)
        val directory = ScanEntry("folder", "folder", 0, 100, true, MediaKind.OTHER)
        val image = ScanEntry("folder/a.JPG", "a.JPG", 200, 300, false, MediaKind.IMAGE)

        staging.appendEntries(scanId, listOf(directory))
        expectUnavailable { staging.loadCompleteEntries(scanId) }
        staging.appendEntries(scanId, listOf(image))
        staging.markComplete(scanId)

        assertEquals(listOf(directory, image), staging.loadCompleteEntries(scanId))
        expectUnavailable { staging.appendEntries(scanId, listOf(image)) }

        val emptyId = staging.openScan(1)
        staging.markComplete(emptyId)
        assertTrue(staging.loadCompleteEntries(emptyId).isEmpty())
    }

    @Test
    fun duplicateBatchRollsBackAndFailedOrInterruptedScansStayUnreadable() = runBlocking {
        val scanId = staging.openScan(1)
        val initial = ScanEntry("a.mp4", "a.mp4", 100, 200, false, MediaKind.VIDEO)
        val other = initial.copy(remoteRelativePath = "b.mp4", name = "b.mp4")

        staging.appendEntries(scanId, listOf(initial))
        try {
            staging.appendEntries(scanId, listOf(other, initial))
            fail("duplicate entry must abort its batch")
        } catch (_: SQLiteConstraintException) {
            assertEquals(listOf(initial.remoteRelativePath), db.scanStagingDao().getEntries(scanId).map { it.remoteRelativePath })
        }
        staging.markFailed(scanId)
        expectUnavailable { staging.markComplete(scanId) }
        expectUnavailable { staging.loadCompleteEntries(scanId) }

        val interrupted = db.scanStagingDao().insertScan(ScanEntity(1, "former-process"))
        val active = staging.openScan(2)
        staging.purgeStaleScans(keep = 0)
        assertNull(db.scanStagingDao().getState(interrupted))
        assertNull(db.scanStagingDao().getState(scanId))
        expectUnavailable { staging.loadCompleteEntries(interrupted) }
        staging.markComplete(active)
        assertTrue(staging.loadCompleteEntries(active).isEmpty())
    }

    @Test
    fun pendingCopiesAreHiddenFromBrowserAndProviderUntilCommit() = runBlocking {
        val dao = db.videoItemDao()
        val id = dao.upsert(
            VideoItemEntity(
                relativePath = "Movies/a.mp4", parentPath = "Movies",
                fileName = "a.mp4", fileSize = 100, storageState = "PENDING"
            )
        )
        assertNull(dao.getByIdSync(id))
        assertEquals("PENDING", dao.getById(id)?.storageState)
        assertFalse(dao.hasAnyItemsFlow().first())
        assertTrue(dao.getItemsInFolder("Movies").first().isEmpty())
        assertTrue(dao.getSubFoldersOnce("").isEmpty())
        assertTrue(dao.getFlatItemsFlow().first().isEmpty())
        assertTrue(dao.searchByFileName("a").first().isEmpty())
        assertEquals(0, dao.getRecursiveFolderStats("Movies").totalVideoCount)

        assertEquals(1, dao.updateSyncStorageMetadata(
            id, null, "internal", "PLAIN", null, null, "READY", 100, 0, 1
        ))
        assertEquals(id, dao.getByIdSync(id)?.id)
        assertTrue(dao.hasAnyItemsFlow().first())
        assertEquals(1, dao.getItemsInFolder("Movies").first().size)
    }

    @Test
    fun placeholderRollbackPreservesReadyRowsAndDifferentAttempts() = runBlocking {
        val dao = db.videoItemDao()
        val pending = VideoItemEntity(
            relativePath = "a.mp4", fileName = "a.mp4",
            fileSize = 0, dateSynced = 5, storageState = "PENDING"
        )
        val pendingId = dao.upsert(pending)
        val readyId = dao.upsert(pending.copy(relativePath = "b.mp4", storageState = "READY"))
        val generatedId = dao.upsert(pending.copy(relativePath = "c.mp4", generation = "generation"))

        assertEquals(0, dao.deletePendingSyncPlaceholder(readyId, 5))
        assertEquals(0, dao.deletePendingSyncPlaceholder(generatedId, 5))
        assertEquals(0, dao.deletePendingSyncPlaceholder(pendingId, 6))
        assertEquals(1, dao.deletePendingSyncPlaceholder(pendingId, 5))
        assertNull(dao.getById(pendingId))
    }

    @Test
    fun placeholderCasNeverDeletesARowPromotedOrRewrittenAfterTheAttempt() = runBlocking {
        val dao = db.videoItemDao()
        val id = dao.upsert(
            VideoItemEntity(
                relativePath = "d.mp4", fileName = "d.mp4",
                fileSize = 0, dateSynced = 7, storageState = "PENDING"
            )
        )
        // 并发提交把同一行升级为 READY（带 generation）：旧尝试的回滚 CAS 必须返回 0。
        dao.upsert(checkNotNull(dao.getById(id)).copy(storageState = "READY", generation = "g1"))
        assertEquals(0, dao.deletePendingSyncPlaceholder(id, 7))
        assertEquals("READY", dao.getById(id)?.storageState)

        // 另一轮尝试把该行重新写成 PENDING 但 dateSynced 不同：旧快照仍不得删除新行。
        dao.upsert(checkNotNull(dao.getById(id)).copy(storageState = "PENDING", generation = null, dateSynced = 8))
        assertEquals(0, dao.deletePendingSyncPlaceholder(id, 7))
        assertEquals(8L, dao.getById(id)?.dateSynced)

        // 只有 id + dateSynced + PENDING + 无 generation 全部匹配才删除。
        assertEquals(1, dao.deletePendingSyncPlaceholder(id, 8))
        assertNull(dao.getById(id))
    }

    @Test
    fun persistedMediaKindDrivesFolderCountsAndFlatFilter() = runBlocking {
        val dao = db.videoItemDao()
        val video = VideoItemEntity(
            relativePath = "media/movie.MKV", parentPath = "media", fileName = "movie.MKV",
            fileSize = 1, duration = 100
        )
        val image = VideoItemEntity(
            relativePath = "media/photo.HEIF", parentPath = "media", fileName = "photo.HEIF",
            fileSize = 1, duration = 1, dateTaken = 200
        )
        val sidecar = VideoItemEntity(
            relativePath = "media/movie.nfo", parentPath = "media", fileName = "movie.nfo", fileSize = 1
        )
        // 落库类型与扩展名有意不一致：图片后缀、落库为 OTHER。
        val mistypedImage = VideoItemEntity(
            relativePath = "media/legacy.jpg", parentPath = "media", fileName = "legacy.jpg",
            mediaType = MediaKind.OTHER.name, fileSize = 1
        )
        val rows = listOf(image, sidecar, video, mistypedImage)
        dao.upsertAll(rows)

        assertEquals(setOf(MediaKind.VIDEO, MediaKind.IMAGE, MediaKind.OTHER),
            dao.getItemsInFolder("media").first().map { MediaKind.valueOf(it.mediaType) }.toSet())
        val counts = dao.getRecursiveFolderStats("media")
        assertEquals(4, counts.totalFileCount)
        assertEquals(1, counts.totalVideoCount)
        assertEquals(1, counts.totalImageCount)
        // mediaOnly 闸门仍看持久化的 mediaType（不是扩展名）：legacy.jpg 落库为 OTHER，被筛掉。
        // 断言只看成员与数量、不看行序——DAO 行顺序只是确定性的（relativePath, id），不是浏览
        // 排序契约：平铺与目录两种模式的排序都由 BrowseItemBuilder 决定。
        val flatRows = dao.getFlatItemsFiltered(1, 0, "OFF", 0)
        assertEquals(2, flatRows.size)
        assertEquals(setOf("media/movie.MKV", "media/photo.HEIF"), flatRows.map { it.relativePath }.toSet())
    }

    @Test
    fun deletingRelationKeepsLocalCopyAndPlaybackAndCascadesOnlyItsTasksAndScans() = runBlocking {
        val dao = db.videoItemDao()
        val id = dao.upsert(VideoItemEntity(
            syncRelationId = 1, relativePath = "a.mp4", fileName = "a.mp4", fileSize = 8, star = 4
        ))
        db.playbackRecordDao().upsert(PlaybackRecordEntity(videoItemId = id, position = 123))
        val action = PendingSyncActionEntity(
            relationId = 1, relationName = "relation", localBasePath = "media",
            actionGroup = 0, actionType = "DOWNLOAD", relativePath = "b.mp4"
        )
        db.pendingSyncActionDao().insertAll(listOf(action, action.copy(relationId = 2)))
        val scan = staging.openScan(1)
        staging.appendEntries(scan, listOf(ScanEntry("a.mp4", "a.mp4", 8, 1, false, MediaKind.VIDEO)))
        staging.markComplete(scan)
        val otherScan = staging.openScan(2)
        staging.markComplete(otherScan)

        SyncRelationRepository(db.syncRelationDao(), db.syncSourceDao(), SyncConfigurationWrites).delete(1)

        val copy = checkNotNull(dao.getByIdSync(id))
        assertNull(copy.syncRelationId)
        assertEquals(4, copy.star)
        assertEquals(123L, db.playbackRecordDao().getByVideoId(id)?.position)
        assertTrue(db.pendingSyncActionDao().getByRelationId(1).isEmpty())
        assertEquals(1, db.pendingSyncActionDao().getByRelationId(2).size)
        assertTrue(db.scanStagingDao().getEntries(scan).isEmpty())
        expectUnavailable { staging.loadCompleteEntries(scan) }
        assertTrue(staging.loadCompleteEntries(otherScan).isEmpty())
    }

    private suspend fun expectUnavailable(block: suspend () -> Unit) {
        try {
            block()
            fail("expected unavailable scan")
        } catch (_: IllegalStateException) {
            // The caller must distinguish an unavailable snapshot from a completed empty scan.
        }
    }
}
