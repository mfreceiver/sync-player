package cn.vectory.syncplayer.storage

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class InternalResetEnumerationTest {
    @get:Rule val tmp = TemporaryFolder()
    private val dispatcher = StandardTestDispatcher()

    private fun store(root: File) = MediaFileStore(mockk { every { userdataRoot } returns root }, dispatcher)

    @Test
    fun nullRootListingFails() = runTest(dispatcher) {
        assertEquals(0 to 1, store(tmp.newFile()).deleteAllMedia())
    }

    @Test
    fun emptyRootSucceeds() = runTest(dispatcher) {
        assertEquals(0 to 0, store(tmp.newFolder()).deleteAllMedia())
    }

    @Test
    fun reopeningStorePreservesReadyMediaWithoutUpgradeMarker() = runTest(dispatcher) {
        val root = tmp.newFolder()
        val media = File(root, MediaPaths.mediaRelPath(1L)).apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(42))
        }

        assertEquals(MediaProbeState.VALID, store(root).probeFinalized(1L, 1L))
        assertEquals(MediaProbeState.VALID, store(root).probeFinalized(1L, 1L))
        assertEquals(42, media.readBytes().single().toInt())
    }
}
