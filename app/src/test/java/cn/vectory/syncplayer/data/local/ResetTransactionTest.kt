package cn.vectory.syncplayer.data.local

import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.data.local.entity.PendingSyncActionEntity
import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class ResetTransactionTest {
    @Test
    fun secondClearFailureRollsBackAll() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            db.insertTestRelations(1)
            val id = db.videoItemDao().upsert(VideoItemEntity(relativePath = "a.mp4", fileName = "a.mp4", fileSize = 10))
            db.playbackRecordDao().upsert(PlaybackRecordEntity(videoItemId = id))
            db.pendingSyncActionDao().insertAll(listOf(PendingSyncActionEntity(
                relationId = 1, relationName = "r", localBasePath = "media", actionGroup = 0,
                actionType = "DELETE_LOCAL", relativePath = "a.mp4",
            )))
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_second_clear BEFORE DELETE ON pending_sync_action " +
                    "BEGIN SELECT RAISE(ABORT, 'test'); END"
            )

            val failure = runCatching { db.clearMediaForStorageReset() }.exceptionOrNull()

            assertTrue(failure is SQLiteConstraintException)
            assertEquals(1, db.videoItemDao().getTotalItemCount())
            assertEquals(1, db.pendingSyncActionDao().getByRelationId(1).size)
            db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM playback_record").use {
                it.moveToFirst()
                assertEquals(1, it.getInt(0))
            }
        } finally {
            db.close()
        }
    }
}
