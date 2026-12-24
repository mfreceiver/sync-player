package cn.vectory.syncplayer.browser

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.domain.sync.SyncConfigurationGate
import cn.vectory.syncplayer.sync.SyncEngine
import cn.vectory.syncplayer.sync.SyncStoragePort
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class MediaShareTest {
    private val repository = mockk<VideoRepository>()
    private val resolver = mockk<ContentResolver>()
    private val context = mockk<Context> { every { contentResolver } returns resolver }
    private val builder = FileOperationsUseCase(repository, mockk<PlaybackRepository>(),
        mockk<SyncRelationRepository>(), mockk<SyncConfigurationGate>(), mockk<SyncEngine>(),
        mockk<SyncStoragePort>(), context)

    private fun item(id: Long, name: String, state: String = "READY") = VideoItemEntity(
        id = id, relativePath = name, fileName = name, fileSize = 10, storageState = state)

    @Test fun multipleItemsHaveReadOnlyGrantsAndCommonMime() = runTest {
        coEvery { repository.getById(1) } returns item(1, "one.jpg")
        coEvery { repository.getById(2) } returns item(2, "two.png")
        every { resolver.openFileDescriptor(any(), "r") } answers { mockk<ParcelFileDescriptor>(relaxed = true) }
        val intent = builder.buildShareIntent(listOf(1, 2))!!
        assertEquals(Intent.ACTION_SEND_MULTIPLE, intent.action)
        assertEquals("image/*", intent.type)
        assertEquals(2, intent.clipData!!.itemCount)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(0, intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }

    @Test fun sharingKeepsSpecificTypesAndWidensOnlyWhenNeeded() = runTest {
        coEvery { repository.getById(1) } returns item(1, "one.MP4")
        coEvery { repository.getById(2) } returns item(2, "two.m4v")
        coEvery { repository.getById(3) } returns item(3, "three.mkv")
        coEvery { repository.getById(4) } returns item(4, "four.heif")
        every { resolver.openFileDescriptor(any(), "r") } answers { mockk<ParcelFileDescriptor>(relaxed = true) }

        assertEquals("video/mp4", builder.buildShareIntent(listOf(1))!!.type)
        assertEquals("video/mp4", builder.buildShareIntent(listOf(1, 2))!!.type)
        assertEquals("video/*", builder.buildShareIntent(listOf(1, 3))!!.type)
        assertEquals("image/heif", builder.buildShareIntent(listOf(4))!!.type)
        assertEquals("*/*", builder.buildShareIntent(listOf(1, 4))!!.type)
    }

    @Test fun pendingOrUnreadableItemRejectsWholeSelection() = runTest {
        coEvery { repository.getById(1) } returns item(1, "one.jpg", "PENDING")
        assertNull(builder.buildShareIntent(listOf(1)))
        coEvery { repository.getById(1) } returns item(1, "one.jpg")
        every { resolver.openFileDescriptor(any(), "r") } throws java.io.FileNotFoundException()
        assertNull(builder.buildShareIntent(listOf(1)))
        assertNull(builder.buildShareIntent(emptyList()))
    }

    @Test fun cancellationPropagates() = runTest {
        coEvery { repository.getById(1) } throws CancellationException()
        try {
            builder.buildShareIntent(listOf(1))
            fail("Cancellation must propagate")
        } catch (_: CancellationException) { }
    }
}
