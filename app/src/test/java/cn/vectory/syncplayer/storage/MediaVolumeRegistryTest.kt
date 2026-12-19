package cn.vectory.syncplayer.storage

import android.content.Context
import cn.vectory.syncplayer.storage.volume.FileVolume
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MediaVolumeRegistryTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun `failed probe deletion prevents external registration`() {
        val registry = MediaVolumeRegistry(mockk<Context>(), mockk<StoragePaths>())
        mockkConstructor(FileVolume::class)
        try {
            every { anyConstructed<FileVolume>().delete(any()) } returns false

            assertNull(registry.registerExternal(ExternalCandidate("card", folder.root), "dataset"))

            verify(exactly = 1) { anyConstructed<FileVolume>().delete(any()) }
            assertEquals(listOf(registry.internalVolumeId), registry.registeredVolumeIds())
        } finally {
            unmockkConstructor(FileVolume::class)
        }
    }
}
