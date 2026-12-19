package cn.vectory.syncplayer.di

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.data.local.AppDatabase
import java.io.File
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** v5 导出结构破坏性升级到 v6，建表完成后补种 dataset。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class DatabaseSeedAfterDestructiveMigrationTest {

    private lateinit var dbFile: File
    private lateinit var db: AppDatabase

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        dbFile = context.getDatabasePath("sync-player.db")
        dbFile.parentFile?.mkdirs()
        dbFile.delete()

        val asset = "/${AppDatabase::class.java.name}/5.json"
        val schema = checkNotNull(javaClass.getResourceAsStream(asset))
            .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        val tables = schema.getJSONArray("entities")
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { old ->
            for (i in 0 until tables.length()) {
                val table = tables.getJSONObject(i)
                val tableName = table.getString("tableName")
                old.execSQL(table.getString("createSql").replace("\${TABLE_NAME}", tableName))
                val indexes = table.optJSONArray("indices") ?: continue
                for (j in 0 until indexes.length()) {
                    old.execSQL(indexes.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", tableName))
                }
            }
            val setupQueries = schema.getJSONArray("setupQueries")
            for (i in 0 until setupQueries.length()) {
                old.execSQL(setupQueries.getString(i))
            }
            old.execSQL("CREATE TABLE legacy_video (id INTEGER PRIMARY KEY, path TEXT NOT NULL)")
            old.execSQL("INSERT INTO storage_dataset(id, datasetId, createdAt) VALUES(1, 'v5-dataset', 0)")
            old.version = schema.getInt("version")
        }

        db = Room.databaseBuilder(context, AppDatabase::class.java, "sync-player.db")
            .fallbackToDestructiveMigration(dropAllTables = true)
            .addCallback(DatabaseModule.DatasetSeedCallback())
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun teardown() {
        db.close()
    }

    @Test
    fun destructiveMigrationSeedsDatasetWithoutCrash() = kotlinx.coroutines.test.runTest {
        // 首次查询即触发打开/迁移：旧实现在 onDestructiveMigration 里 INSERT 新表会崩
        //（no such table: storage_dataset）。
        val dataset = db.storageDatasetDao().get()!!
        assertNotNull("storage_dataset must be seeded after destructive migration", dataset)
        assertTrue(dataset.datasetId.isNotBlank())
        assertNotEquals("v5-dataset", dataset.datasetId)
        assertEquals(1L, dataset.id.toLong())

        // 旧表被破坏性迁移 dropAllTables 清掉。
        val cursor = db.openHelper.readableDatabase
            .query("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='legacy_video'")
        cursor.use {
            it.moveToFirst()
            assertEquals(0, it.getInt(0))
        }

        // 重开一次：INSERT OR IGNORE 幂等（不重复行、不换 datasetId）。
        db.close()
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.databaseBuilder(context, AppDatabase::class.java, "sync-player.db")
            .fallbackToDestructiveMigration(dropAllTables = true)
            .addCallback(DatabaseModule.DatasetSeedCallback())
            .allowMainThreadQueries()
            .build()
        assertEquals(dataset.datasetId, db.storageDatasetDao().get()?.datasetId)
    }
}
