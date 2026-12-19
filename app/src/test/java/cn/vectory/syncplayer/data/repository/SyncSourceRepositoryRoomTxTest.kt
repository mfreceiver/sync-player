package cn.vectory.syncplayer.data.repository

import androidx.security.crypto.EncryptedSharedPreferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.data.local.AppDatabase
import cn.vectory.syncplayer.data.local.entity.SyncRelationEntity
import cn.vectory.syncplayer.data.local.entity.SyncSourceEntity
import cn.vectory.syncplayer.sync.SyncConfigurationWrites
import cn.vectory.syncplayer.sync.sftp.SyncPlayerHostKeyVerifier
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executors

/**
 * Exercises durable row changes with real Room and independently scripted prefs commits.
 *
 * deliberate: stay on security-crypto 1.1.0 (deprecated upstream); see the security-crypto decision in DECISIONS.md
 */
@Suppress("DEPRECATION")
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class SyncSourceRepositoryRoomTxTest {

    private val fake = StatefulPrefsFake()
    private val encryptedPrefs = mockk<EncryptedSharedPreferences>(relaxed = true)
    private lateinit var db: AppDatabase
    private lateinit var mainThread: Thread

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "c3-io-tx").apply { isDaemon = true }
    }

    @Before
    fun setUp() {
        mainThread = Thread.currentThread()
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        every { encryptedPrefs.getString(any(), any()) } answers {
            fake.getString(firstArg(), secondArg())
        }
        every { encryptedPrefs.all } answers { fake.memory.toMap() }
        every { encryptedPrefs.edit() } answers { fake.newEditorMock() }
    }

    @After
    fun tearDown() {
        db.close()
        ioExecutor.shutdownNow()
    }

    private fun newRepository() = SyncSourceRepository(
        db.syncSourceDao(), { encryptedPrefs },
        ioExecutor.asCoroutineDispatcher(),
        SyncPlayerHostKeyVerifier(ApplicationProvider.getApplicationContext()),
        SyncConfigurationWrites
    )

    private fun entity(name: String = "nas") = SyncSourceEntity(
        id = 0L, name = name, protocol = "SFTP", host = "h", port = 22,
        username = "u", encryptedPassword = "ENCRYPTED"
    )

    @Test
    fun `interrupted update rejects old password after restart and resave repairs it`() = runTest {
        val dao = db.syncSourceDao()
        val id = dao.upsert(entity().copy(encryptedPassword = "revision-1"))
        val repo = newRepository()
        val old = dao.getById(id)!!
        fake.memory["pw_$id"] = "${old.encryptedPassword}\nold"
        fake.disk["pw_$id"] = "${old.encryptedPassword}\nold"
        val source = repo.getById(id)!!
        assertEquals(3, source.password.length)
        val oldDisk = fake.disk.toMap()

        repo.save(source.copy(host = "new-host", password = ""))
        val updated = dao.getById(id)!!
        assertTrue(old.encryptedPassword != updated.encryptedPassword)
        fake.memory.clear()
        fake.memory.putAll(oldDisk)

        val restarted = newRepository()
        val error = runCatching { restarted.getById(id) }.exceptionOrNull()
            as SyncSourceCredentialUncertainException
        assertEquals(SyncSourceCredentialUncertainException.State.MISSING, error.state)

        restarted.save(source.copy(host = "new-host", password = ""))
        assertEquals(0, restarted.getById(id)!!.password.length)
    }

    @Test
    fun `reads surface missing credential and remove dangling preference keys`() = runTest {
        val id = db.syncSourceDao().upsert(entity())
        fake.memory["pw_99"] = "orphan"
        fake.disk["pw_99"] = "orphan"
        fake.memory["other"] = "keep"

        val error = runCatching { newRepository().getAllWithCredentials() }.exceptionOrNull()
            as SyncSourceCredentialUncertainException
        assertEquals(SyncSourceCredentialUncertainException.State.MISSING, error.state)
        assertEquals(id, error.sourceId)
        assertEquals(setOf("other"), fake.disk.keys)
    }

    @Test
    fun `opening source list reconciles orphan credentials before emitting metadata`() = runTest {
        db.syncSourceDao().upsert(entity())
        fake.memory["pw_99"] = "orphan"
        fake.disk["pw_99"] = "orphan"

        assertEquals(1, newRepository().getAllFlow().first().size)
        assertEquals(0, fake.disk.size)
    }

    @Test
    fun `delete commits row before prefs and a later read clears a retained orphan`() = runTest {
        val dao = db.syncSourceDao()
        val rowId = dao.upsert(entity())
        fake.memory["pw_$rowId"] = "old-pw"
        fake.disk["pw_$rowId"] = "old-pw"
        fake.commitScript.addLast(false)

        newRepository().delete(rowId)

        assertNull(dao.getById(rowId))
        assertEquals(1, fake.disk.size)
        fake.memory.putAll(fake.disk) // restart from the last durable prefs state
        assertTrue(newRepository().getAll().isEmpty())
        assertTrue(fake.disk.isEmpty())
    }

    @Test
    fun `delete with restricted relation preserves source relation and credential`() = runTest {
        val dao = db.syncSourceDao()
        val relationDao = db.syncRelationDao()
        val rowId = dao.upsert(entity())
        relationDao.upsert(
            SyncRelationEntity(
                name = "rel", syncSourceId = rowId,
                remotePath = "/remote", localBasePath = "videos-x"
            )
        )
        fake.memory["pw_$rowId"] = "old-pw"
        fake.disk["pw_$rowId"] = "old-pw"

        val thrown = runCatching { newRepository().delete(rowId) }.exceptionOrNull()

        assertNotNull("FK RESTRICT must reject the delete", thrown)
        assertNotNull("source row preserved", dao.getById(rowId))
        assertEquals(
            "relation row preserved (RESTRICT, no cascade)",
            1, relationDao.getAll().count { it.syncSourceId == rowId }
        )
        assertEquals("old-pw", fake.disk["pw_$rowId"])
        fake.getStringThreadAssert(mainThread)
    }

    @Test
    fun `delete happy path removes row and credential durably`() = runTest {
        val dao = db.syncSourceDao()
        val rowId = dao.upsert(entity())
        fake.memory["pw_$rowId"] = "old-pw"
        fake.disk["pw_$rowId"] = "old-pw"

        newRepository().delete(rowId)

        assertNull("row removed", dao.getById(rowId))
        assertTrue("credential durably removed", !fake.disk.containsKey("pw_$rowId"))
        assertTrue(!fake.memory.containsKey("pw_$rowId"))
    }
}
