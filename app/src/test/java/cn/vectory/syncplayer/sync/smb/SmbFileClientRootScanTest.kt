package cn.vectory.syncplayer.sync.smb

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.data.model.RemoteFile
import cn.vectory.syncplayer.sync.RemoteDownloadVersion
import cn.vectory.syncplayer.sync.RemoteScanIncompleteException
import cn.vectory.syncplayer.sync.RemoteScanQuarantineBlockedException
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jcifs.SmbConstants
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * BUG-006: scanning the SMB root (`/`) must fail closed with SCAN_INCOMPLETE instead of
 * returning a "successful" snapshot.
 *
 * Two root-scan poison channels are closed here:
 *  - entry rejection: with an empty share the URL model cannot express any entry's
 *    relative path (`smb://host//` has no share segment), so any output — an empty list
 *    (E8 empty-snapshot hole: zero entries or only empty directories) or host-prefixed
 *    garbage paths — would make dryRun derive DELETE_LOCAL for every local video;
 *  - anchored extraction: leaf URLs must start with the constructed scan-root URL
 *    (`smb://host/share/base/`); any structural surprise (foreign host, missing marker)
 *    must throw instead of silently misattributing or falling back to a bare filename.
 *
 * Browsing root is unaffected: `listDirectories("/")` goes through `listShares()`,
 * never through `listFiles()`.
 *
 * Asserts exception types, enum codes, and relative paths only — never message text.
 */
class SmbFileClientRootScanTest {

    private val context = mockk<Context>(relaxed = true)
    private val factory = mockk<SmbFileFactory>()
    private val client = SmbFileClient(context, smbFileFactory = factory)

    private val source = SyncSource(
        name = "s",
        protocol = SyncProtocol.SMB,
        host = "host",
        port = 445,
        username = "u",
        password = "p"
    )

    private fun stubNetworkOk() {
        val cm = mockk<ConnectivityManager>()
        val network = mockk<android.net.Network>()
        val caps = mockk<NetworkCapabilities>()
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        every { cm.activeNetwork } returns network
        every { cm.getNetworkCapabilities(network) } returns caps
        every { caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
    }

    private fun newSmbFileMock(): jcifs.smb.SmbFile = mockk(relaxed = true)

    private fun stubRootConnect() {
        stubNetworkOk()
        val rootProbe = newSmbFileMock()
        every { factory.create("smb://host/", any()) } returns rootProbe
    }

    private suspend fun connectRoot() {
        client.connect(source, "/")
    }

    private fun assertScanIncomplete(e: Throwable?) {
        assertTrue(
            "expected RemoteScanIncompleteException but was ${e?.javaClass}",
            e is RemoteScanIncompleteException
        )
        assertEquals(SyncErrorCode.SCAN_INCOMPLETE, (e as RemoteScanIncompleteException).code)
    }

    // ------------------------------------------------------------- root scan (entry rejection)

    @Test
    fun `root scan with files throws RemoteScanIncompleteException with SCAN_INCOMPLETE`() = runBlocking {
        stubRootConnect()
        val rootDir = newSmbFileMock()
        every { factory.create("smb://host//", any()) } returns rootDir
        every { rootDir.exists() } returns true
        every { rootDir.isDirectory } returns true
        val shareDir = newSmbFileMock()
        every { shareDir.url.toString() } returns "smb://host/media/"
        every { shareDir.isDirectory } returns true
        val leaf = newSmbFileMock()
        every { leaf.name } returns "f1.mp4"
        every { leaf.url.toString() } returns "smb://host/media/f1.mp4"
        every { leaf.isDirectory } returns false
        every { leaf.length() } returns 1L
        every { leaf.lastModified } returns 0L
        every { shareDir.listFiles() } returns arrayOf(leaf)
        every { rootDir.listFiles() } returns arrayOf(shareDir)

        connectRoot()
        val e = runCatching { client.listFiles("/") }.exceptionOrNull()

        assertScanIncomplete(e)
    }

    @Test
    fun `root scan with empty enumeration throws instead of returning empty snapshot`() = runBlocking {
        stubRootConnect()
        val rootDir = newSmbFileMock()
        every { factory.create("smb://host//", any()) } returns rootDir
        every { rootDir.exists() } returns true
        every { rootDir.isDirectory } returns true
        every { rootDir.listFiles() } returns arrayOf()

        connectRoot()
        val e = runCatching { client.listFiles("/") }.exceptionOrNull()

        assertScanIncomplete(e)
    }

    @Test
    fun `non-empty quarantine directory throws SCAN_QUARANTINE_BLOCKED with guidance code`() = runBlocking {
        // neon P2-4: 隔离目录非空 = 上次删除被中断，fail-closed 但需给用户
        // 可排查的错误码（而非笼统 SCAN_INCOMPLETE「请检查网络」）。
        stubNetworkOk()
        val dir = newSmbFileMock()
        every { factory.create("smb://host/media/", any()) } returns dir
        every { dir.exists() } returns true
        every { dir.isDirectory } returns true
        val quarantine = newSmbFileMock()
        every { quarantine.name } returns ".sync-player-quarantine/"
        every { quarantine.isDirectory } returns true
        val leftover = newSmbFileMock()
        every { leftover.name } returns "scan-1/f1.mp4"
        every { quarantine.listFiles() } returns arrayOf(leftover)
        every { dir.listFiles() } returns arrayOf(quarantine)
        client.connect(source, "/media")

        val e = runCatching { client.listFiles("media") }.exceptionOrNull()

        assertTrue(
            "expected RemoteScanQuarantineBlockedException but was ${e?.javaClass}",
            e is RemoteScanQuarantineBlockedException
        )
        assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, (e as SyncException).code)
    }

    @Test
    fun `empty quarantine directory is skipped without failing the scan`() = runBlocking {
        stubNetworkOk()
        val dir = newSmbFileMock()
        every { factory.create("smb://host/media/", any()) } returns dir
        every { dir.exists() } returns true
        every { dir.isDirectory } returns true
        val quarantine = newSmbFileMock()
        every { quarantine.name } returns ".sync-player-quarantine/"
        every { quarantine.isDirectory } returns true
        every { quarantine.listFiles() } returns arrayOf()
        every { dir.listFiles() } returns arrayOf(quarantine)
        client.connect(source, "/media")

        val result = client.listFiles("media")

        assertEquals(emptyList<RemoteFile>(), result)
    }

    @Test
    fun `root scan with only empty directories throws instead of returning empty snapshot`() = runBlocking {
        stubRootConnect()
        val rootDir = newSmbFileMock()
        every { factory.create("smb://host//", any()) } returns rootDir
        every { rootDir.exists() } returns true
        every { rootDir.isDirectory } returns true
        val emptyShareDir = newSmbFileMock()
        every { emptyShareDir.url.toString() } returns "smb://host/media/"
        every { emptyShareDir.isDirectory } returns true
        every { emptyShareDir.listFiles() } returns arrayOf()
        every { rootDir.listFiles() } returns arrayOf(emptyShareDir)

        connectRoot()
        val e = runCatching { client.listFiles("/") }.exceptionOrNull()

        assertScanIncomplete(e)
    }

    // ------------------------------------------------------------- normal share (regression lock)

    @Test
    fun `normal share scan returns host-free relative paths`() = runBlocking {
        stubNetworkOk()
        val dir = newSmbFileMock()
        // One factory URL serves both the connect probe and the listFiles directory object.
        every { factory.create("smb://host/media/movies/", any()) } returns dir
        every { dir.exists() } returns true
        every { dir.isDirectory } returns true
        val leaf = newSmbFileMock()
        every { leaf.name } returns "f1.mp4"
        every { leaf.url.toString() } returns "smb://host/media/movies/f1.mp4"
        every { leaf.isDirectory } returns false
        every { leaf.length() } returns 1L
        every { leaf.lastModified } returns 0L
        every { dir.listFiles() } returns arrayOf(leaf)
        client.connect(source, "/media/movies")

        val result = client.listFiles("media/movies")

        assertEquals(listOf("f1.mp4"), result.map { it.path })
    }

    @Test
    fun `SMB moves and rechecks the object before deleting only its quarantine path`() = runBlocking {
        stubNetworkOk()
        val root = "smb://host/media/movies/"
        val dir = newSmbFileMock()
        every { factory.create(root, any()) } returns dir
        every { dir.exists() } returns true
        val quarantine = newSmbFileMock()
        every { factory.create("${root}.sync-player-quarantine/", any()) } returns quarantine
        every { quarantine.exists() } returns true
        every { quarantine.isDirectory } returns true
        every { quarantine.listFiles() } returns emptyArray()
        val original = newSmbFileMock()
        every { factory.create("${root}f1.mp4", any()) } returns original
        val isolated = newSmbFileMock()
        every { factory.create(match { it.startsWith("${root}.sync-player-quarantine/scan-") }, any()) } returns isolated
        for (file in listOf(original, isolated)) {
            every { file.isFile } returns true
            every { file.length() } returns 1L
            every { file.lastModified } returns 2000L
        }
        client.connect(source, "/media/movies")

        client.quarantineAndDelete("f1.mp4", RemoteDownloadVersion(1L, 2000L), "scan") { true }

        io.mockk.verifyOrder {
            original.length()
            quarantine.listFiles()
            original.renameTo(isolated, false)
            isolated.length()
            isolated.delete()
        }
        io.mockk.verify(exactly = 0) { original.delete() }
    }

    @Test
    fun `SMB refuses a quarantine populated after the preview`() = runBlocking {
        stubNetworkOk()
        val root = "smb://host/media/movies/"
        val dir = newSmbFileMock()
        every { factory.create(root, any()) } returns dir
        every { dir.exists() } returns true
        val original = newSmbFileMock()
        every { factory.create("${root}f1.mp4", any()) } returns original
        every { original.isFile } returns true
        every { original.length() } returns 1L
        every { original.lastModified } returns 2000L
        val quarantine = newSmbFileMock()
        every { factory.create("${root}.sync-player-quarantine/", any()) } returns quarantine
        every { quarantine.exists() } returns true
        every { quarantine.isDirectory } returns true
        every { quarantine.listFiles() } returns arrayOf(newSmbFileMock())
        val destination = newSmbFileMock()
        every { factory.create(match { it.startsWith("${root}.sync-player-quarantine/scan-") }, any()) } returns destination
        client.connect(source, "/media/movies")

        val error = runCatching {
            client.quarantineAndDelete("f1.mp4", RemoteDownloadVersion(1L, 2000L), "scan") { true }
        }
            .exceptionOrNull() as SyncException

        assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, error.code)
        verify(exactly = 0) { original.renameTo(any(), any()); destination.delete() }
    }

    @Test
    fun `SMB checks fresh attributes at open and again before commit`() = runBlocking {
        stubNetworkOk()
        val root = "smb://host/media/movies/"
        val dir = newSmbFileMock()
        every { factory.create(root, any()) } returns dir
        every { dir.exists() } returns true
        val opened = newSmbFileMock()
        val atOpen = newSmbFileMock()
        val beforeCommit = newSmbFileMock()
        every { factory.create("${root}f1.mp4", any()) } returnsMany listOf(opened, atOpen, beforeCommit)
        every { opened.openInputStream(SmbConstants.FILE_SHARE_READ) } returns mockk(relaxed = true) {
            every { read(any<ByteArray>()) } returnsMany listOf(1, -1)
        }
        for (file in listOf(opened, atOpen, beforeCommit)) {
            every { file.isFile } returns true
            every { file.length() } returns 1
        }
        every { opened.lastModified } returns 2000L
        every { atOpen.lastModified } returns 2000L
        every { beforeCommit.lastModified } returns 3000L
        client.connect(source, "/media/movies")
        val expected = RemoteDownloadVersion(1, 2000)
        val sink = ByteArrayOutputStream()

        assertTrue(client.downloadConfirmedTo("f1.mp4", expected, sink))
        val error = runCatching { client.verifyDownloadVersion("f1.mp4", expected) }.exceptionOrNull() as SyncException

        assertEquals(1, sink.size())
        assertEquals(SyncErrorCode.SCAN_INCOMPLETE, error.code)
        verify(exactly = 1) { atOpen.lastModified; beforeCommit.lastModified }
    }

    // ------------------------------------------------------------- anchored extraction

    @Test
    fun `url outside scan root containing marker substring throws instead of silent misattribution`() = runBlocking {
        stubNetworkOk()
        val dir = newSmbFileMock()
        every { factory.create("smb://host/media/movies/", any()) } returns dir
        every { dir.exists() } returns true
        every { dir.isDirectory } returns true
        val leaf = newSmbFileMock()
        every { leaf.name } returns "f1.mp4"
        every { leaf.url.toString() } returns "smb://other-host/media/movies/f1.mp4"
        every { leaf.isDirectory } returns false
        every { dir.listFiles() } returns arrayOf(leaf)
        client.connect(source, "/media/movies")

        val e = runCatching { client.listFiles("media/movies") }.exceptionOrNull()

        assertScanIncomplete(e)
    }

    @Test
    fun `url lacking marker entirely throws instead of filename fallback`() = runBlocking {
        stubNetworkOk()
        val dir = newSmbFileMock()
        every { factory.create("smb://host/media/movies/", any()) } returns dir
        every { dir.exists() } returns true
        every { dir.isDirectory } returns true
        val leaf = newSmbFileMock()
        every { leaf.name } returns "f1.mp4"
        every { leaf.url.toString() } returns "smb://host/media/series/f1.mp4"
        every { leaf.isDirectory } returns false
        every { dir.listFiles() } returns arrayOf(leaf)
        client.connect(source, "/media/movies")

        val e = runCatching { client.listFiles("media/movies") }.exceptionOrNull()

        assertScanIncomplete(e)
    }
}
