package cn.vectory.syncplayer.sync.smb

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.sync.RemoteDownloadVersion
import cn.vectory.syncplayer.sync.RemotePresence
import cn.vectory.syncplayer.sync.RemoteScanQuarantineBlockedException
import cn.vectory.syncplayer.sync.quarantineLaneRelativeDir
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jcifs.smb.SmbFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SmbFileClientQuarantineSessionTest {

    private val context = mockk<Context>(relaxed = true)
    private val factory = mockk<SmbFileFactory>()
    private val client = SmbFileClient(context, smbFileFactory = factory)
    private val source = SyncSource(
        name = "s",
        protocol = SyncProtocol.SMB,
        host = "host",
        port = 445,
        username = "u",
        password = "p",
    )
    private val root = "smb://host/media/movies/"
    private lateinit var rootDir: SmbFile

    @Before
    fun setUp() {
        val cm = mockk<ConnectivityManager>()
        val network = mockk<android.net.Network>()
        val caps = mockk<NetworkCapabilities>()
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        every { cm.activeNetwork } returns network
        every { cm.getNetworkCapabilities(network) } returns caps
        every { caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
        rootDir = mockk<SmbFile>(relaxed = true) { every { exists() } returns true }
        every { factory.create(root, any()) } returns rootDir
        runBlocking { client.connect(source, "/media/movies") }
    }

    private fun stubRegularFile(): SmbFile = mockk(relaxed = true) {
        every { isFile } returns true
        every { isDirectory } returns false
        every { length() } returns 10L
        every { lastModified } returns 2_000L
    }

    private fun stubDir(name: String, vararg children: SmbFile): SmbFile = mockk(relaxed = true) {
        every { this@mockk.name } returns "$name/"
        every { exists() } returns true
        every { isDirectory } returns true
        every { listFiles() } returns arrayOf(*children)
        every { list() } returns children.map { it.name }.toTypedArray()
    }

    @Test
    fun `verifyDeleteQuarantineClean is read-only and performs zero mutations when dir is missing`() = runBlocking {
        val quarantine = mockk<SmbFile>(relaxed = true) {
            every { exists() } returns false
        }
        every { factory.create("${root}.sync-player-quarantine/", any()) } returns quarantine
        // jcifs reports zero matches as an empty array (never null).
        every { rootDir.listFiles(".sync-player-quarantine") } returns emptyArray()

        client.verifyDeleteQuarantineClean()

        verify(exactly = 0) { quarantine.mkdir() }
        verify(exactly = 0) { quarantine.renameTo(any(), any()) }
        verify(exactly = 0) { quarantine.delete() }
        verify(exactly = 1) { quarantine.close() }
        verify(exactly = 1) { rootDir.close() }
    }

    @Test
    fun `verifyDeleteQuarantineClean blocks when absence cannot be confirmed and keeps zero mutations`() =
        runBlocking {
            // Stage A probe uncertainty (exists() swallows UnknownHostException) must fail closed:
            // a later recovery could otherwise leave old-run leftovers behind the lane-only checks.
            val quarantine = mockk<SmbFile>(relaxed = true) {
                every { exists() } returns false
            }
            every { factory.create("${root}.sync-player-quarantine/", any()) } returns quarantine
            every { rootDir.listFiles(".sync-player-quarantine") } throws java.net.UnknownHostException("flap")

            val err = runCatching { client.verifyDeleteQuarantineClean() }.exceptionOrNull() as SyncException

            assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, err.code)
            verify(exactly = 0) { quarantine.mkdir() }
            verify(exactly = 0) { quarantine.renameTo(any(), any()) }
            verify(exactly = 0) { quarantine.delete() }
        }

    @Test
    fun `verifyDeleteQuarantineClean blocks when the two enumerations disagree`() = runBlocking {
        // jcifs swallows mid-pagination failures and silently ends the listing, so a clean first
        // page is not proof of a clean tree. A second independent query must agree.
        val quarantine = mockk<SmbFile>(relaxed = true) {
            every { exists() } returns true
            every { isDirectory } returns true
            every { listFiles() } returns emptyArray()
            every { list() } returns arrayOf("leftover-on-later-page")
        }
        every { factory.create("${root}.sync-player-quarantine/", any()) } returns quarantine

        val err = runCatching { client.verifyDeleteQuarantineClean() }.exceptionOrNull() as SyncException

        assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, err.code)
        verify(exactly = 0) { quarantine.mkdir() }
        verify(exactly = 0) { quarantine.renameTo(any(), any()) }
        verify(exactly = 0) { quarantine.delete() }

        val truncatedLane = mockk<SmbFile>(relaxed = true) {
            every { name } returns "lane-0/"
            every { exists() } returns true
            every { isDirectory } returns true
            every { listFiles() } returns emptyArray()
            every { list() } returns arrayOf("leftover-in-nested-page")
        }
        val nestedQuarantine = stubDir(".sync-player-quarantine", stubDir("run-old", truncatedLane))
        every { factory.create("${root}.sync-player-quarantine/", any()) } returns nestedQuarantine

        val nestedErr = runCatching { client.verifyDeleteQuarantineClean() }.exceptionOrNull() as SyncException
        assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, nestedErr.code)
    }

    @Test
    fun `verifyDeleteQuarantineClean allows empty nested subdirs and blocks nested or flat files`() = runBlocking {
        val emptyLane = stubDir("lane-0")
        val emptyRun = stubDir("run-old", emptyLane)
        val cleanRoot = stubDir(".sync-player-quarantine", emptyRun)
        every { factory.create("${root}.sync-player-quarantine/", any()) } returns cleanRoot

        client.verifyDeleteQuarantineClean()
        verify(exactly = 0) { cleanRoot.mkdir() }

        val nestedFile = mockk<SmbFile>(relaxed = true) {
            every { name } returns "leftover"
            every { isDirectory } returns false
        }
        val dirtyLane = stubDir("lane-0", nestedFile)
        val dirtyRun = stubDir("run-old", dirtyLane)
        val nestedRoot = stubDir(".sync-player-quarantine", dirtyRun)
        every { factory.create("${root}.sync-player-quarantine/", any()) } returns nestedRoot

        val nestedErr = runCatching { client.verifyDeleteQuarantineClean() }.exceptionOrNull() as SyncException
        assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, nestedErr.code)

        val flatRoot = stubDir(".sync-player-quarantine", nestedFile)
        every { factory.create("${root}.sync-player-quarantine/", any()) } returns flatRoot

        val flatErr = runCatching { client.verifyDeleteQuarantineClean() }.exceptionOrNull() as SyncException
        assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, flatErr.code)
    }

    @Test
    fun `lane-scoped quarantineAndDelete checks own lane subdir on every file and closes handles`() = runBlocking {
        val runId = "run-smb-1"
        val lane0Rel = quarantineLaneRelativeDir(runId, 0)
        val quarantineRoot = mockk<SmbFile>(relaxed = true) {
            every { exists() } returnsMany listOf(false, true)
            every { isDirectory } returns true
        }
        val runDir = mockk<SmbFile>(relaxed = true) {
            every { exists() } returnsMany listOf(false, true)
            every { isDirectory } returns true
        }
        val laneDir = mockk<SmbFile>(relaxed = true) {
            every { exists() } returnsMany listOf(false, true, true, true, true)
            every { isDirectory } returns true
            every { listFiles() } returns emptyArray()
        }
        every { factory.create("${root}.sync-player-quarantine/", any()) } returns quarantineRoot
        every { factory.create("${root}.sync-player-quarantine/$runId/", any()) } returns runDir
        every { factory.create("${root}$lane0Rel/", any()) } returns laneDir

        val originals = listOf("a.mp4", "b.mp4", "c.mp4").associateWith { stubRegularFile() }
        originals.forEach { (name, file) -> every { factory.create(root + name, any()) } returns file }
        val isolated = stubRegularFile()
        every {
            factory.create(match { it.startsWith("${root}$lane0Rel/scan-") }, any())
        } returns isolated

        client.ensureDeleteQuarantineLanes(runId, listOf(0))
        client.verifyDeleteQuarantineLaneEmpty(runId, 0)
        for (name in originals.keys) {
            client.quarantineAndDelete(
                name, RemoteDownloadVersion(10L, 2_000L), "scan", quarantineLaneDir = lane0Rel,
            ) { true }
        }

        verify(exactly = 1) { quarantineRoot.mkdir() }
        verify(exactly = 1) { runDir.mkdir() }
        verify(exactly = 1) { laneDir.mkdir() }
        // 1 verifyDeleteQuarantineLaneEmpty + 3 per-file checks on laneDir.
        verify(exactly = 4) { laneDir.listFiles() }
        verify(exactly = 0) { quarantineRoot.listFiles() }
        originals.values.forEach { verify(exactly = 1) { it.close() } }
        verify(exactly = 6) { isolated.close() }
        verify(exactly = 3) { isolated.delete() }
    }

    @Test
    fun `external file planted in lane subdir after Stage A blocks subsequent rename on SMB`() = runBlocking {
        val runId = "run-smb-2"
        val lane0Rel = quarantineLaneRelativeDir(runId, 0)
        val laneDir = mockk<SmbFile>(relaxed = true) {
            every { exists() } returns true
            every { isDirectory } returns true
            every { listFiles() } returnsMany listOf(
                emptyArray(),
                arrayOf(mockk(relaxed = true) { every { isDirectory } returns false }),
            )
        }
        every { factory.create("${root}$lane0Rel/", any()) } returns laneDir

        val original = stubRegularFile()
        every { factory.create("${root}a.mp4", any()) } returns original
        val isolated = stubRegularFile()
        every {
            factory.create(match { it.startsWith("${root}$lane0Rel/scan-") }, any())
        } returns isolated

        client.verifyDeleteQuarantineLaneEmpty(runId, 0)
        val err = runCatching {
            client.quarantineAndDelete(
                "a.mp4", RemoteDownloadVersion(10L, 2_000L), "scan", quarantineLaneDir = lane0Rel,
            ) { true }
        }.exceptionOrNull() as SyncException

        assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, err.code)
        verify(exactly = 2) { laneDir.listFiles() }
        verify(exactly = 0) { original.renameTo(any(), any()) }
        verify(exactly = 0) { isolated.delete() }
    }

    @Test
    fun `listFiles and probePresence allow empty nested quarantine subdirs and block nested or flat files`() =
        runBlocking {
            val movieUrl = mockk<java.net.URL> { every { this@mockk.toString() } returns "${root}movie.mp4" }
            val movie = mockk<SmbFile>(relaxed = true) {
                every { name } returns "movie.mp4"
                every { path } returns "${root}movie.mp4"
                every { url } returns movieUrl
                every { isDirectory } returns false
                every { isFile } returns true
                every { length() } returns 10L
                every { lastModified } returns 2_000L
            }
            val missing = mockk<SmbFile>(relaxed = true) {
                every { inputStream } throws jcifs.smb.SmbException(
                    jcifs.smb.NtStatus.NT_STATUS_OBJECT_NAME_NOT_FOUND,
                    false,
                )
            }
            every { factory.create("${root}gone.mp4", any()) } returns missing
            val emptyQuarantine = stubDir(".sync-player-quarantine", stubDir("run-1", stubDir("lane-0")))
            val cleanRoot = mockk<SmbFile>(relaxed = true) {
                every { path } returns root
                every { exists() } returns true
                every { isDirectory } returns true
                every { listFiles() } returns arrayOf(emptyQuarantine, movie)
                every { listFiles(".sync-player-quarantine") } returns arrayOf(emptyQuarantine)
            }
            every { factory.create(root, any()) } returns cleanRoot

            val scanned = client.listFiles("/media/movies")
            assertEquals(listOf("movie.mp4"), scanned.map { it.path })
            assertEquals(RemotePresence.ProvenAbsent, client.probePresence("gone.mp4"))

            val nestedFile = mockk<SmbFile>(relaxed = true) {
                every { name } returns "leftover"
                every { isDirectory } returns false
            }
            val nestedQuarantine = stubDir(".sync-player-quarantine", stubDir("run-1", stubDir("lane-0", nestedFile)))
            every { cleanRoot.listFiles() } returns arrayOf(nestedQuarantine, movie)
            every { cleanRoot.listFiles(".sync-player-quarantine") } returns arrayOf(nestedQuarantine)

            val nestedScanErr = runCatching { client.listFiles("/media/movies") }.exceptionOrNull()
            assertTrue(nestedScanErr is RemoteScanQuarantineBlockedException)
            assertEquals(
                RemotePresence.Unknown(SyncErrorCode.SCAN_QUARANTINE_BLOCKED),
                client.probePresence("gone.mp4"),
            )

            val flatQuarantine = stubDir(".sync-player-quarantine", nestedFile)
            every { cleanRoot.listFiles() } returns arrayOf(flatQuarantine, movie)
            every { cleanRoot.listFiles(".sync-player-quarantine") } returns arrayOf(flatQuarantine)

            val flatScanErr = runCatching { client.listFiles("/media/movies") }.exceptionOrNull()
            assertTrue(flatScanErr is RemoteScanQuarantineBlockedException)
            assertEquals(
                RemotePresence.Unknown(SyncErrorCode.SCAN_QUARANTINE_BLOCKED),
                client.probePresence("gone.mp4"),
            )
        }

    @Test
    fun `standalone quarantineAndDelete without lane subdir checks root dir per file and closes handles`() =
        runBlocking {
            val quarantine = mockk<SmbFile>(relaxed = true) {
                every { exists() } returns true
                every { isDirectory } returns true
                every { listFiles() } returns emptyArray()
            }
            every { factory.create("${root}.sync-player-quarantine/", any()) } returns quarantine

            val originalA = stubRegularFile()
            val originalB = stubRegularFile()
            every { factory.create("${root}a.mp4", any()) } returns originalA
            every { factory.create("${root}b.mp4", any()) } returns originalB
            val isolated = stubRegularFile()
            every {
                factory.create(match { it.startsWith("${root}.sync-player-quarantine/scan-") }, any())
            } returns isolated

            client.quarantineAndDelete("a.mp4", RemoteDownloadVersion(10L, 2_000L), "scan") { true }
            client.quarantineAndDelete("b.mp4", RemoteDownloadVersion(10L, 2_000L), "scan") { true }

            verify(exactly = 2) { quarantine.listFiles() }
            verify(exactly = 2) { quarantine.close() }
            verify(exactly = 1) { originalA.close() }
            verify(exactly = 1) { originalB.close() }
            verify(exactly = 4) { isolated.close() }
            verify(exactly = 2) { isolated.delete() }
        }
}
