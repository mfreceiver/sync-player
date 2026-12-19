package cn.vectory.syncplayer.di

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.local.AppDatabase
import cn.vectory.syncplayer.data.local.entity.SyncLogEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * v13.6.0 及更早版本把服务器主机名格式化进网络错误文案并落库；Room 停在 v6，
 * 这些行跨升级存活。升级后的二进制（[DatabaseModule.provideDatabase]）打开数据库时
 * 把它们改写为通用文案，日志行保留。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class SyncLogLegacyErrorScrubTest {

    /** 旧版本二进制写下的一行：字段与 `sync_log` 各列一一对应（`dryRun` 恒为 0）。 */
    private data class LegacyRow(
        val timestamp: Long,
        val action: String,
        val path: String,
        val fileSize: Long?,
        val status: String,
        val message: String?,
    )

    private lateinit var db: AppDatabase
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setup() {
        context.getDatabasePath(DATABASE_NAME).let { file ->
            file.parentFile?.mkdirs()
            file.delete()
        }
        // 旧版本二进制：没有修复回调，按 v13.6.0 的文案原样写库。
        val legacy = Room.databaseBuilder(context, AppDatabase::class.java, DATABASE_NAME)
            .allowMainThreadQueries()
            .build()
        try {
            val sqlite = legacy.openHelper.writableDatabase
            LEGACY_ROWS.forEach { insertLegacyRow(sqlite, it) }
        } finally {
            legacy.close()
        }

        db = DatabaseModule.provideDatabase(context)
    }

    @After
    fun teardown() {
        db.close()
    }

    @Test
    fun preUpgradeHostErrorsAreReplacedAndRowsAreKept() = runTest {
        assertScrubbed(db.syncLogDao().getRecent())
    }

    @Test
    fun reopeningTheDatabaseDoesNotRewriteAgain() = runTest {
        val first = db.syncLogDao().getRecent()
        db.close()
        db = DatabaseModule.provideDatabase(context)

        val reopened = db.syncLogDao().getRecent()
        assertScrubbed(reopened)
        assertEquals(first, reopened)
    }

    private fun assertScrubbed(rows: List<SyncLogEntity>) {
        assertEquals(LEGACY_ROWS.size, rows.size)
        val byPath = rows.associateBy { it.relativePath }

        fun row(path: String) = byPath.getValue(path)

        // 三种旧格式 → 各自的通用资源（按资源身份断言，不断言文案）。
        assertEquals(context.getString(R.string.error_unknown_host_generic), row("/").errorMessage)
        assertEquals(
            context.getString(R.string.error_connection_refused_generic),
            row("movies/a.mkv").errorMessage,
        )
        assertEquals(
            context.getString(R.string.error_connection_timeout_generic),
            row("movies/b.mkv").errorMessage,
        )
        assertNull(row("movies/d.mkv").errorMessage)

        // 日志行的其他列不动。
        LEGACY_ROWS.forEach { old ->
            val kept = row(old.path)
            assertEquals(old.action, kept.action)
            assertEquals(old.status, kept.status)
            assertEquals(old.timestamp, kept.timestamp)
            assertEquals(old.fileSize, kept.fileSize)
            // 不带主机名的失败行、成功行：文案原样保留。
            if (old.path in UNTOUCHED_PATHS) assertEquals(old.message, kept.errorMessage)
        }

        rows.forEach { entity ->
            HOST_SENTINELS.forEach { host ->
                val leaked = entity.errorMessage.orEmpty().contains(host)
                assertFalse("$host must not survive the upgrade in ${entity.relativePath}", leaked)
            }
        }
    }

    private fun insertLegacyRow(sqlite: SupportSQLiteDatabase, row: LegacyRow) {
        sqlite.execSQL(
            "INSERT INTO sync_log(timestamp, dryRun, action, relativePath, fileSize, status, errorMessage) " +
                "VALUES(?, 0, ?, ?, ?, ?, ?)",
            arrayOf<Any?>(row.timestamp, row.action, row.path, row.fileSize, row.status, row.message),
        )
    }

    private companion object {
        const val DATABASE_NAME = "sync-player.db"

        val HOST_SENTINELS = listOf("nas-secret.local", "10.0.0.7", "media.example.com:22")

        /** 不带主机名的失败行与成功行：不得被改写。 */
        val UNTOUCHED_PATHS = setOf("movies/c.mkv", "movies/d.mkv")

        /** 旧格式里 `%s` 的位置就是主机名。 */
        val LEGACY_ROWS = listOf(
            LegacyRow(
                timestamp = 1_000L, action = "SCAN", path = "/", fileSize = null, status = "FAILED",
                message = "无法解析主机地址: ${HOST_SENTINELS[0]}",
            ),
            LegacyRow(
                timestamp = 2_000L, action = "DOWNLOAD", path = "movies/a.mkv", fileSize = 42L, status = "FAILED",
                message = "连接被拒绝，请检查主机地址 ${HOST_SENTINELS[1]} 是否可达",
            ),
            LegacyRow(
                timestamp = 3_000L, action = "DOWNLOAD", path = "movies/b.mkv", fileSize = null,
                status = "FAILED",
                message = "连接超时，请检查网络连接和主机地址 ${HOST_SENTINELS[2]}",
            ),
            LegacyRow(
                timestamp = 4_000L, action = "DELETE_LOCAL", path = "movies/c.mkv", fileSize = null,
                status = "FAILED",
                message = "download-failed-without-host",
            ),
            LegacyRow(
                timestamp = 5_000L, action = "DOWNLOAD", path = "movies/d.mkv", fileSize = 7L,
                status = "SUCCESS",
                message = null,
            ),
        )
    }
}
