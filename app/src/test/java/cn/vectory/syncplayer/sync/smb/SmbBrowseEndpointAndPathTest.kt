package cn.vectory.syncplayer.sync.smb

import android.content.Context
import android.net.ConnectivityManager
import cn.vectory.syncplayer.data.model.RemoteFile
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.sync.RemoteScanIncompleteException
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import jcifs.CIFSContext
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Properties

/**
 * S6 round-four tests covering:
 * - T1: single-segment browse listing normalization and invalid-entry filtering
 * - T3: absolute DNS trailing root dot real locator & malformed-dot rejection
 * - T4: literal percent in SMB shares and subdirectories (list vs probe locator + scan)
 * - T5 / boundary: server root vs share root on default and non-default ports
 */
class SmbBrowseEndpointAndPathTest {

    private val context = mockk<Context>(relaxed = true)
    private val fileFactory = mockk<SmbFileFactory>()
    private val createdContexts = mutableListOf<CIFSContext>()
    private val contextFactory = SmbContextFactory { _: Properties, _: NtlmPasswordAuthenticator ->
        realSmbCifsContext().also { createdContexts += it }
    }
    private val client = SmbFileClient(
        context = context,
        smbFileFactory = fileFactory,
        smbContextFactory = contextFactory
    )

    private fun smbSource(host: String = "smb.example", port: Int = 1445) = SyncSource(
        name = "smb-r4",
        protocol = SyncProtocol.SMB,
        host = host,
        port = port,
        username = "u",
        password = "p"
    )

    private fun mockDirEntry(name: String, url: String): SmbFile = mockk<SmbFile>(relaxed = true).also {
        every { it.isDirectory } returns true
        every { it.name } returns name
        every { it.url.toString() } returns url
        every { it.lastModified } returns 1_000L
    }

    private fun mockParentDir(children: Array<SmbFile>): SmbFile = mockk<SmbFile>(relaxed = true).also {
        every { it.connect() } just Runs
        every { it.exists() } returns true
        every { it.isDirectory } returns true
        every { it.listFiles() } returns children
    }

    @Test
    fun `real jcifs directory entry emits single navigable segment in listDirectories and listShares`() = runBlocking {
        stubOnlineNetwork(context)
        val realCtx = realSmbCifsContext()
        val parent = SmbFile("smb://smb.example:1445/media/", realCtx)
        val realChild = realSmbEntry(parent, "subdir", isDirectory = true)
        assertEquals("subdir/", realChild.name)
        val sameAsShare = realSmbEntry(parent, "media", isDirectory = true)
        val bareChild = mockDirEntry("plain", "smb://smb.example:1445/media/plain/")
        var dirChildren = arrayOf(realChild)
        val dirSpy = stubRealSmbDir(parent) { dirChildren }

        val share1 = mockDirEntry("media/", "smb://smb.example/media/")
        val share2 = mockDirEntry("My Media/", "smb://smb.example/My Media/")
        val rootDir = mockParentDir(arrayOf(share1, share2))
        every { fileFactory.create(any(), any()) } answers {
            if (firstArg<String>() == "smb://smb.example/") rootDir else dirSpy
        }

        client.connect(smbSource("smb.example", 1445), "/media")
        val single = client.listDirectories("/media")
        assertEquals(1, single.size)
        assertEquals("subdir", single.single().name)
        assertEquals("subdir", single.single().path)

        dirChildren = arrayOf(bareChild, sameAsShare)
        val extra = client.listDirectories("/media")
        assertEquals(listOf("plain", "media"), extra.map { it.name })
        assertEquals(listOf("plain", "media"), extra.map { it.path })

        client.connect(smbSource("smb.example", 445), "/")
        val shares = client.listShares()
        assertEquals(listOf("media", "My Media"), shares.map { it.name })
        assertEquals(listOf("media", "My Media"), shares.map { it.path })
    }

    @Test
    fun `browse listing drops non-single-segment entries keeps valid siblings and fails loud on enum error`() =
        runBlocking {
            stubOnlineNetwork(context)
            val badNames = listOf("/", "./", "../", "a//", "a/b/", "bad\\dir/", "bad?dir/", "bad#dir/")
            val badChildren = badNames.map { mockDirEntry(it, "smb://smb.example:1445/media/$it") }
            val goodChild = mockDirEntry("v2.0/", "smb://smb.example:1445/media/v2.0/")
            val dir = mockParentDir((badChildren + goodChild).toTypedArray())

            val badShares = badNames.map { mockDirEntry(it, "smb://smb.example/$it") }
            val goodShare = mockDirEntry("v2.0/", "smb://smb.example/v2.0/")
            val root = mockParentDir((badShares + goodShare).toTypedArray())
            every { fileFactory.create(any(), any()) } answers {
                if (firstArg<String>() == "smb://smb.example/") root else dir
            }

            client.connect(smbSource("smb.example", 1445), "/media")
            val dirs = client.listDirectories("/media")
            assertEquals(listOf("v2.0"), dirs.map { it.name })
            assertEquals(listOf("v2.0"), dirs.map { it.path })

            every { dir.listFiles() } throws IOException("dir enum failed")
            val dirErr = runCatching { client.listDirectories("/media") }.exceptionOrNull() as? SyncException
            assertEquals(SyncOperation.BROWSE, dirErr?.operation)

            client.connect(smbSource("smb.example", 445), "/")
            val shares = client.listShares()
            assertEquals(listOf("v2.0"), shares.map { it.name })
            assertEquals(listOf("v2.0"), shares.map { it.path })

            every { root.listFiles() } throws IOException("share enum failed")
            val shareErr = runCatching { client.listShares() }.exceptionOrNull() as? SyncException
            assertEquals(SyncOperation.BROWSE, shareErr?.operation)
        }

    @Test
    fun `trailing root dot DNS hostname preserves root dot in real locator and port precedence`() = runBlocking {
        stubOnlineNetwork(context)
        val seenUrls = mutableListOf<String>()
        val roots = mutableListOf<SmbFile>()
        every { fileFactory.create(any(), any()) } answers {
            val url = firstArg<String>()
            val cifs = secondArg<CIFSContext>()
            seenUrls += url
            val real = SmbFile(url, cifs)
            stubRealSmbDir(real) { emptyArray() }.also { dir -> roots += dir }
        }

        val cases = listOf(
            "smb.example." to 1445,
            "smb.example.:1445" to 2445
        )
        for ((host, fieldPort) in cases) {
            val countBefore = seenUrls.size
            client.connect(smbSource(host, fieldPort), "/")
            assertEquals("smb://smb.example.:1445/", seenUrls.last())
            val locator = SmbFile(seenUrls.last(), createdContexts.last()).locator
            assertEquals("smb.example.", locator.server)
            assertEquals(1445, locator.port)
            assertNull(locator.share)
            assertTrue(locator.isRoot)
            val err = runCatching { client.listDirectories("/") }.exceptionOrNull() as? SyncException
            assertEquals(SyncErrorCode.UNKNOWN, err?.code)
            assertEquals(SyncOperation.BROWSE, err?.operation)
            assertEquals("smb.example.", err?.host)
            assertEquals(countBefore + 1, seenUrls.size)
            verify(exactly = 0) { roots.last().listFiles() }
        }

        for ((host, fieldPort) in listOf("smb.example." to 0, "smb.example." to 445, "smb.example.:0" to 1445)) {
            client.connect(smbSource(host, fieldPort), "/")
            assertEquals("smb://smb.example./", seenUrls.last())
            val locator = SmbFile(seenUrls.last(), createdContexts.last()).locator
            assertEquals("smb.example.", locator.server)
            assertEquals(445, locator.port)
            assertNull(locator.share)
            assertTrue(locator.isRoot)
        }
        val outOfRange = runCatching {
            client.connect(smbSource("smb.example.:65536", 445), "/")
        }.exceptionOrNull() as? SyncException
        assertEquals(SyncErrorCode.UNKNOWN, outOfRange?.code)
        assertEquals(SyncOperation.CONNECT, outOfRange?.operation)
        assertEquals("smb.example.", outOfRange?.host)
    }

    @Test
    fun `malformed dot and host inputs fail before network check and factories without exposing host`() = runBlocking {
        val cm = mockk<ConnectivityManager>()
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        every { cm.activeNetwork } returns null
        every { cm.getNetworkCapabilities(null) } returns null

        val badHosts = listOf(
            ".",
            ".smb",
            "smb..example.",
            "smb.example..",
            "smb%20.example",
            "smb.example.:+1445",
            "smb.example.:9999999999999999999999",
            "smb.example./share"
        )
        for (host in badHosts) {
            val err = runCatching { client.connect(smbSource(host, 1445), "/") }.exceptionOrNull() as? SyncException
            assertEquals("host=$host", SyncErrorCode.UNKNOWN, err?.code)
            assertEquals("host=$host", SyncOperation.CONNECT, err?.operation)
            assertNull("host=$host", err?.host)
        }
        verify(exactly = 0) { context.getSystemService(Context.CONNECTIVITY_SERVICE) }
        verify(exactly = 0) { fileFactory.create(any(), any()) }
        assertTrue(createdContexts.isEmpty())
    }

    @Test
    fun `literal percent subdirectories match real list and probe locators and scan files`() = runBlocking {
        stubOnlineNetwork(context)
        val realCtx = realSmbCifsContext()
        val mediaParent = SmbFile("smb://smb.example:1445/media/", realCtx)

        for (segment in listOf("100% real", "%2e%2e", "%2f")) {
            val listEntry = realSmbEntry(mediaParent, segment, isDirectory = true)
            assertEquals("$segment/", listEntry.name)
            var probeUrl = ""
            every { fileFactory.create(any(), any()) } answers {
                val url = firstArg<String>()
                val cifs = secondArg<CIFSContext>()
                probeUrl = url
                val dir = SmbFile(url, cifs)
                val leaf = realSmbEntry(dir, "clip.mp4", isDirectory = false, length = 128L)
                stubRealSmbDir(dir) { arrayOf(leaf) }
            }

            client.connect(smbSource("smb.example", 1445), "/media/$segment")
            val probeLocator = SmbFile(probeUrl, realCtx).locator
            val listLocator = listEntry.locator
            assertEquals("media", listLocator.share)
            assertEquals("media", probeLocator.share)
            assertEquals("\\$segment\\", listLocator.uncPath)
            assertEquals("\\$segment\\", probeLocator.uncPath)
            assertEquals(1445, listLocator.port)
            assertEquals(1445, probeLocator.port)
            assertFalse(listLocator.isRoot)
            assertFalse(probeLocator.isRoot)

            val scanned = mutableListOf<RemoteFile>()
            client.scanFiles("media/$segment") { scanned += it }
            assertEquals(listOf("clip.mp4"), scanned.map { it.path })
        }
    }

    @Test
    fun `literal percent share name preserves case space percent and dollar across browse and scan`() = runBlocking {
        stubOnlineNetwork(context)
        val shareName = "Media 100%\$"
        val shareEntry = mockDirEntry("$shareName/", "smb://smb.example/$shareName/")
        val rootDir = mockParentDir(arrayOf(shareEntry))
        var shareUrl = ""
        every { fileFactory.create(any(), any()) } answers {
            val url = firstArg<String>()
            val cifs = secondArg<CIFSContext>()
            if (url == "smb://smb.example/") {
                rootDir
            } else {
                shareUrl = url
                val dir = SmbFile(url, cifs)
                val leaf = realSmbEntry(dir, "clip.mp4", isDirectory = false, length = 64L)
                stubRealSmbDir(dir) { arrayOf(leaf) }
            }
        }

        client.connect(smbSource("smb.example", 445), "/")
        val shares = client.listShares()
        assertEquals(listOf(shareName), shares.map { it.name })
        assertEquals(listOf(shareName), shares.map { it.path })

        client.connect(smbSource("smb.example", 1445), shareName)
        val locator = SmbFile(shareUrl, createdContexts.last()).locator
        assertEquals(shareName, locator.share)
        assertEquals("\\", locator.uncPath)
        assertEquals(1445, locator.port)
        assertFalse(locator.isRoot)

        val scanned = mutableListOf<RemoteFile>()
        client.scanFiles(shareName) { scanned += it }
        assertEquals(listOf("clip.mp4"), scanned.map { it.path })
    }

    @Test
    fun `server root and share root contrast on 445 and 1445`() = runBlocking {
        stubOnlineNetwork(context)
        val seenUrls = mutableListOf<String>()
        val root445 = mockParentDir(arrayOf(mockDirEntry("media/", "smb://smb.example/media/")))
        val root1445 = mockParentDir(emptyArray())
        every { fileFactory.create(any(), any()) } answers {
            val url = firstArg<String>()
            val cifs = secondArg<CIFSContext>()
            seenUrls += url
            when (url) {
                "smb://smb.example/" -> root445
                "smb://smb.example:1445/" -> root1445
                else -> {
                    val dir = SmbFile(url, cifs)
                    val leaf = realSmbEntry(dir, "clip.mp4", isDirectory = false, length = 32L)
                    stubRealSmbDir(dir) { arrayOf(leaf) }
                }
            }
        }

        client.connect(smbSource("smb.example", 445), "/")
        assertEquals(listOf("media"), client.listDirectories("/").map { it.name })
        val countAfterRoot445 = seenUrls.size
        assertTrue(runCatching { client.scanFiles("/") {} }.exceptionOrNull() is RemoteScanIncompleteException)
        assertEquals(countAfterRoot445, seenUrls.size)

        client.connect(smbSource("smb.example", 1445), "/")
        val countAfterConnect1445 = seenUrls.size
        val rootBrowseErr = runCatching { client.listDirectories("/") }.exceptionOrNull() as? SyncException
        assertEquals(SyncErrorCode.UNKNOWN, rootBrowseErr?.code)
        assertEquals(SyncOperation.BROWSE, rootBrowseErr?.operation)
        assertEquals(countAfterConnect1445, seenUrls.size)
        verify(exactly = 0) { root1445.listFiles() }
        assertTrue(runCatching { client.scanFiles("/") {} }.exceptionOrNull() is RemoteScanIncompleteException)

        for (port in listOf(445, 1445)) {
            client.connect(smbSource("smb.example", port), "/media")
            val locator = SmbFile(seenUrls.last(), createdContexts.last()).locator
            assertEquals("media", locator.share)
            assertFalse(locator.isRoot)
            assertTrue(client.listDirectories("media").isEmpty())
            val scanned = mutableListOf<RemoteFile>()
            client.scanFiles("media") { scanned += it }
            assertEquals(listOf("clip.mp4"), scanned.map { it.path })
        }
    }
}
