package cn.vectory.syncplayer.provider

import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.data.local.AppDatabase
import cn.vectory.syncplayer.data.local.dao.StorageDatasetDao
import cn.vectory.syncplayer.data.local.dao.VideoItemDao
import cn.vectory.syncplayer.data.local.entity.StorageDatasetEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.storage.MediaFileStore
import cn.vectory.syncplayer.storage.VolumeReadiness
import cn.vectory.syncplayer.storage.VolumeRestorePort
import dagger.hilt.android.EntryPointAccessors
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.FileDescriptor
import java.io.FileNotFoundException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class MediaContentProviderTest {

    @Test
    fun jpegMimeIsCanonical() {
        assertEquals("image/jpeg", MediaContentProvider.getMimeType("photo.jpg"))
    }

    private lateinit var provider: MediaContentProvider
    private val readiness = VolumeReadiness()
    private val store = mockk<MediaFileStore>()
    private val thumb = Uri.parse("content://cn.vectory.syncplayer.media/thumb/1")
    private val media = Uri.parse("content://cn.vectory.syncplayer.media/media/1")

    @After
    fun tearDown() {
        provider.shutdownProxyThread()
        unmockkStatic(EntryPointAccessors::class, ParcelFileDescriptor::class)
    }

    @Before
    fun setUp() {
        val controller = Robolectric.buildContentProvider(MediaContentProvider::class.java)
        provider = controller.create().get()
    }

    @Test
    fun getTypeUsesReadyFileNameAndSpecificMimeTypes() {
        val rows = mapOf(
            1L to "movie.MP4", 2L to "movie.mkv", 3L to "photo.heic",
            4L to "photo.HEIF", 5L to "unknown.xyz",
        ).mapValues { (id, name) ->
            VideoItemEntity(id = id, relativePath = name, fileName = name, fileSize = 10)
        }
        val dao = mockk<VideoItemDao> { every { getByIdSync(any()) } answers { rows[firstArg()] } }
        val database = mockk<AppDatabase> { every { videoItemDao() } returns dao }
        val endpoint = mockk<MediaProviderEntryPoint> {
            every { appDatabase() } returns database
            every { ioDispatcher() } returns Dispatchers.IO
        }
        mockkStatic(EntryPointAccessors::class)
        every { EntryPointAccessors.fromApplication(any(), MediaProviderEntryPoint::class.java) } returns endpoint

        val expected = listOf("video/mp4", "video/x-matroska", "image/heic", "image/heif", "application/octet-stream")
        expected.forEachIndexed { index, mime ->
            assertEquals(mime, provider.getType(MediaUris.mediaUri((index + 1).toLong(), "ignored")))
        }
    }

    @Test
    fun openFile_rejectsWriteMode() {
        val uri = Uri.parse("content://cn.vectory.syncplayer.media/media/1")
        assertThrows(FileNotFoundException::class.java) {
            provider.openFile(uri, "w")
        }
    }

    @Test
    fun openFile_rejectsReadWriteMode() {
        val uri = Uri.parse("content://cn.vectory.syncplayer.media/media/1")
        assertThrows(FileNotFoundException::class.java) {
            provider.openFile(uri, "rw")
        }
    }

    @Test
    fun openFile_rejectsAppendMode() {
        val uri = Uri.parse("content://cn.vectory.syncplayer.media/media/1")
        assertThrows(FileNotFoundException::class.java) {
            provider.openFile(uri, "wa")
        }
    }

    @Test
    fun pendingMediaIsAbsentFromAllProviderEntryPoints() {
        val database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .build()
        try {
            val rowId = runBlocking {
                database.videoItemDao().upsert(VideoItemEntity(
                    relativePath = "private/film.mp4", fileName = "film.mp4",
                    fileSize = 10, storageState = "PENDING"
                ))
            }
            val endpoint = mockk<MediaProviderEntryPoint> {
                every { appDatabase() } returns database
                every { ioDispatcher() } returns Dispatchers.IO
            }
            mockkStatic(EntryPointAccessors::class)
            every { EntryPointAccessors.fromApplication(any(), MediaProviderEntryPoint::class.java) } returns endpoint
            val uri = MediaUris.mediaUri(rowId, "film.mp4")

            assertNull(provider.getType(uri))
            provider.query(uri, null, null, null, null).use { assertEquals(0, it.count) }
            val error = assertThrows(FileNotFoundException::class.java) { provider.openFile(uri, "r") }
            assertFalse(error.message.orEmpty().contains("film.mp4"))
            assertFalse(error.message.orEmpty().contains(uri.toString()))
            verify(exactly = 0) { endpoint.mediaFileStore() }
        } finally {
            database.close()
        }
    }

    private fun stubExternalEntryPoint(
        volumeAvailable: Boolean = true,
        onWait: () -> Unit = {}
    ): VolumeRestorePort {
        val row = VideoItemEntity(
            id = 1, relativePath = "movie.mp4", fileName = "movie.mp4", fileSize = 8,
            volumeId = "external:card", storageFormat = "CTR_V2", generation = "gen", iv = ByteArray(8),
        )
        val dao = mockk<VideoItemDao> { every { getByIdSync(row.id) } returns row }
        val datasets = mockk<StorageDatasetDao> {
            every { getSync() } returns StorageDatasetEntity(datasetId = "dataset")
        }
        val database = mockk<AppDatabase> {
            every { videoItemDao() } returns dao
            every { storageDatasetDao() } returns datasets
        }
        val port = mockk<VolumeRestorePort> {
            every { isVolumeAvailable(row.volumeId) } returns volumeAvailable
        }
        val entryPoint = mockk<MediaProviderEntryPoint> {
            every { ioDispatcher() } returns Dispatchers.IO
            every { appDatabase() } returns database
            every { mediaFileStore() } returns store
            every { volumeRestorePort() } returns port
            every { volumeReadiness() } answers {
                onWait()
                readiness
            }
        }
        mockkStatic(EntryPointAccessors::class)
        every { EntryPointAccessors.fromApplication(any(), MediaProviderEntryPoint::class.java) } returns entryPoint
        return port
    }

    @Test
    fun coldThumbnailOpenWaitsAndSucceedsAfterRestoration() {
        val waiting = CountDownLatch(1)
        val port = stubExternalEntryPoint { waiting.countDown() }
        coEvery { store.readThumbBytes(any()) } returns ByteArray(8)
        val caller = Executors.newSingleThreadExecutor()
        try {
            val open = caller.submit<ParcelFileDescriptor?> { provider.openFile(thumb, "r") }

            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            assertFalse(open.isDone)
            coVerify(exactly = 0) { store.readThumbBytes(any()) }

            readiness.finishFirstAttempt()
            checkNotNull(open.get(2, TimeUnit.SECONDS)).close()
            coVerify(exactly = 1) { store.readThumbBytes(any()) }
            coVerify(exactly = 0) { port.restoreVolumesAtStartup() }
        } finally {
            caller.shutdownNow()
        }
    }

    @Test
    fun coldOpenTriggersVolumeRestoreExactlyOnceWhenVolumeUnavailable() {
        val port = stubExternalEntryPoint(volumeAvailable = false)
        coEvery { port.restoreVolumesAtStartup() } coAnswers { }
        coEvery { store.readThumbBytes(any()) } returns ByteArray(8)
        readiness.finishFirstAttempt()

        checkNotNull(provider.openFile(thumb, "r")).close()

        coVerify(exactly = 1) { port.restoreVolumesAtStartup() }
        coVerify(exactly = 1) { store.readThumbBytes(any()) }
    }

    @Test
    fun coldExternalMediaTimeoutReturnsSanitizedFileNotFound() {
        stubExternalEntryPoint()
        provider.volumeReadyTimeoutMs = 30

        val error = assertThrows(FileNotFoundException::class.java) {
            provider.openFile(media, "r")
        }

        assertFalse(error.message.orEmpty().contains(media.toString()))
        assertFalse(error.message.orEmpty().contains("movie.mp4"))
        assertFalse(error.message.orEmpty().contains("/"))
        verify(exactly = 0) { store.contentKey(any()) }
        coVerify(exactly = 0) { store.openRead(any()) }
    }

    @Test
    fun coldStartConcurrentThumbnailsWaitForReadinessBeyondFourCallers() {
        val waiting = CountDownLatch(6)
        stubExternalEntryPoint { waiting.countDown() }
        coEvery { store.readThumbBytes(any()) } returns ByteArray(8)
        val pool = Executors.newFixedThreadPool(6)
        val readers = mutableListOf<ParcelFileDescriptor>()
        try {
            val futures = List(6) {
                pool.submit<ParcelFileDescriptor> { checkNotNull(provider.openFile(thumb, "r")) }
            }
            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            assertTrue(futures.none { it.isDone })
            coVerify(exactly = 0) { store.readThumbBytes(any()) }

            readiness.finishFirstAttempt()
            futures.forEach { readers += it.get(5, TimeUnit.SECONDS) }
            assertEquals(6, readers.size)
            coVerify(exactly = 6) { store.readThumbBytes(any()) }
        } finally {
            readers.forEach { runCatching { it.close() } }
            pool.shutdownNow()
        }
    }

    @Test
    fun saturatedThumbnailPipeRejectsNinthOpenAfterBoundedWait() {
        stubExternalEntryPoint()
        readiness.finishFirstAttempt()
        provider.thumbSlotWaitMs = 40L
        coEvery { store.readThumbBytes(any()) } returns ByteArray(8)
        val writersStarted = CountDownLatch(8)
        val releaseWriters = CountDownLatch(1)
        val writersClosed = CountDownLatch(8)
        val threads = java.util.concurrent.ConcurrentHashMap.newKeySet<Thread>()
        val writeSide = mockk<ParcelFileDescriptor> {
            every { fileDescriptor } answers {
                threads.add(Thread.currentThread())
                writersStarted.countDown()
                check(releaseWriters.await(5, TimeUnit.SECONDS))
                FileDescriptor()
            }
            every { close() } answers { writersClosed.countDown() }
        }
        mockkStatic(ParcelFileDescriptor::class)
        every { ParcelFileDescriptor.createPipe() } answers {
            arrayOf(mockk(relaxed = true), writeSide)
        }
        val readers = mutableListOf<ParcelFileDescriptor>()
        try {
            repeat(8) { readers += checkNotNull(provider.openFile(thumb, "r")) }
            assertTrue(writersStarted.await(2, TimeUnit.SECONDS))

            assertThrows(FileNotFoundException::class.java) { provider.openFile(thumb, "r") }
            assertEquals(8, threads.count(Thread::isAlive))
            coVerify(exactly = 8) { store.readThumbBytes(any()) }
        } finally {
            releaseWriters.countDown()
            readers.forEach { it.close() }
        }
        assertTrue(writersClosed.await(2, TimeUnit.SECONDS))
    }
}
