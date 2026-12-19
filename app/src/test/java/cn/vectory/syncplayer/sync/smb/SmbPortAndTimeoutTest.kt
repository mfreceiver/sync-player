package cn.vectory.syncplayer.sync.smb

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.sync.QUARANTINE_DIRECTORY
import cn.vectory.syncplayer.sync.RemoteDownloadVersion
import cn.vectory.syncplayer.sync.RemotePresence
import cn.vectory.syncplayer.sync.RemoteScanIncompleteException
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import jcifs.CIFSContext
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbException
import jcifs.smb.SmbFile
import jcifs.util.transport.ConnectionTimeoutException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.util.Properties

/**
 * Tests for SMB port authority formatting, out-of-range port rejection, IPv6 bracketing,
 * same-host different-port session isolation, and silent [ConnectionTimeoutException] classification.
 *
 * Asserts factory URLs, exception types, [SyncErrorCode], [SyncOperation], host field,
 * and call counts only — never user-facing copy.
 */
class SmbPortAndTimeoutTest {

    private val context = mockk<Context>(relaxed = true)
    private val fileFactory = mockk<SmbFileFactory>()
    private val createdContexts = mutableListOf<CIFSContext>()
    private val contextFactory = SmbContextFactory { _: Properties, _: NtlmPasswordAuthenticator ->
        mockk<CIFSContext>(relaxed = true).also { createdContexts += it }
    }
    private val client = SmbFileClient(
        context = context,
        smbFileFactory = fileFactory,
        smbContextFactory = contextFactory
    )

    private fun smbSource(host: String = "127.0.0.1", port: Int = 445) = SyncSource(
        name = "smb-test",
        protocol = SyncProtocol.SMB,
        host = host,
        port = port,
        username = "test",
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

    private fun mockSmbFile(exists: Boolean = true, isDir: Boolean = true): SmbFile {
        val file = mockk<SmbFile>(relaxed = true)
        every { file.connect() } just Runs
        every { file.exists() } returns exists
        every { file.isDirectory } returns isDir
        return file
    }

    @Test
    fun `root probe uses non-default port in URL, omits default 445 and 0, and keeps host bare`() = runBlocking {
        stubNetworkOk()
        val seenUrls = mutableListOf<String>()
        val missingRoot = mockSmbFile()
        every { missingRoot.connect() } throws ConnectException()
        val okRoot = mockSmbFile(exists = true)
        every { fileFactory.create(any(), any()) } answers {
            val url = firstArg<String>()
            seenUrls += url
            if (url == "smb://127.0.0.1:1445/") missingRoot else okRoot
        }

        val failed = runCatching { client.testConnection(smbSource(port = 1445), "/") }.exceptionOrNull()
        assertTrue(client.testConnection(smbSource(port = 445), "/"))
        assertTrue(client.testConnection(smbSource(port = 0), "/"))

        assertEquals(
            listOf("smb://127.0.0.1:1445/", "smb://127.0.0.1/", "smb://127.0.0.1/"),
            seenUrls
        )
        assertTrue("expected SyncException, got $failed", failed is SyncException)
        assertEquals(SyncErrorCode.CONNECTION_REFUSED, (failed as SyncException).code)
        assertEquals("127.0.0.1", failed.host)
    }

    @Test
    fun `share probe uses non-default port in URL and omits default 445`() = runBlocking {
        stubNetworkOk()
        val seenUrls = mutableListOf<String>()
        val missing = mockSmbFile(exists = false)
        val ok = mockSmbFile(exists = true)
        every { fileFactory.create(any(), any()) } answers {
            val url = firstArg<String>()
            seenUrls += url
            if (url == "smb://127.0.0.1:1445/media/movies/") missing else ok
        }

        val failed = runCatching {
            client.connect(smbSource(port = 1445), "/media/movies")
        }.exceptionOrNull()
        client.connect(smbSource(port = 445), "/media/movies")

        assertEquals(
            listOf("smb://127.0.0.1:1445/media/movies/", "smb://127.0.0.1/media/movies/"),
            seenUrls
        )
        assertTrue("expected SyncException, got $failed", failed is SyncException)
        assertEquals(SyncErrorCode.PATH_NOT_FOUND, (failed as SyncException).code)
        assertEquals("127.0.0.1", failed.host)
    }

    @Test
    fun `listDirectories, listFiles, and listShares use non-default port and keep default 445 verbatim`() =
        runBlocking {
            stubNetworkOk()
            val seenUrls = mutableListOf<String>()
            val dir = mockSmbFile()
            val subDir = mockSmbFile()
            every { subDir.name } returns "sub/"
            every { subDir.url.toString() } returns "smb://127.0.0.1:1445/media/movies/sub/"
            val leaf = mockSmbFile(isDir = false)
            every { leaf.name } returns "clip.mp4"
            every { leaf.url.toString() } returns "smb://127.0.0.1:1445/media/movies/clip.mp4"
            val root = mockSmbFile()
            every { root.listFiles() } throws IOException("enum failed")
            every { fileFactory.create(any(), any()) } answers {
                val url = firstArg<String>()
                seenUrls += url
                if (url.endsWith("/media/movies/")) dir else root
            }

            client.connect(smbSource(port = 1445), "/media/movies")
            every { dir.listFiles() } returns arrayOf(subDir, leaf)
            val dirs = runCatching { client.listDirectories("media/movies") }
            every { dir.listFiles() } returns arrayOf(leaf)
            val files = runCatching { client.listFiles("media/movies") }
            val shareErr = runCatching { client.listShares() }.exceptionOrNull()

            every { dir.listFiles() } returns emptyArray()
            client.connect(smbSource(port = 445), "/media/movies")
            client.listDirectories("media/movies")

            assertEquals(
                listOf(
                    "smb://127.0.0.1:1445/media/movies/",
                    "smb://127.0.0.1:1445/media/movies/",
                    "smb://127.0.0.1:1445/media/movies/",
                    "smb://127.0.0.1/media/movies/",
                    "smb://127.0.0.1/media/movies/"
                ),
                seenUrls
            )
            assertEquals(listOf("sub"), dirs.getOrThrow().map { it.path })
            assertEquals(listOf("sub"), dirs.getOrThrow().map { it.name })
            assertEquals(listOf("clip.mp4"), files.getOrThrow().map { it.path })
            assertTrue("expected SyncException, got $shareErr", shareErr is SyncException)
            assertEquals("127.0.0.1", (shareErr as SyncException).host)
        }

    @Test
    fun `downloadTo and verifyDownloadVersion use non-default port and keep default 445 verbatim`() = runBlocking {
        stubNetworkOk()
        val seenUrls = mutableListOf<String>()
        val dir = mockSmbFile()
        val remote = mockSmbFile(isDir = false)
        every { remote.isFile } returns true
        every { remote.length() } returns 4L
        every { remote.lastModified } returns 2000L
        every { remote.inputStream } answers { ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)) }
        every { fileFactory.create(any(), any()) } answers {
            val url = firstArg<String>()
            seenUrls += url
            if (url.endsWith("/")) dir else remote
        }

        client.connect(smbSource(port = 1445), "/media/movies")
        val sink1445 = ByteArrayOutputStream()
        assertTrue(client.downloadTo("clip.mp4", sink1445))
        client.verifyDownloadVersion("clip.mp4", RemoteDownloadVersion(4L, 2000L))
        assertEquals(4, sink1445.size())

        client.connect(smbSource(port = 445), "/media/movies")
        val sink445 = ByteArrayOutputStream()
        assertTrue(client.downloadTo("clip.mp4", sink445))

        assertEquals(
            listOf(
                "smb://127.0.0.1:1445/media/movies/",
                "smb://127.0.0.1:1445/media/movies/clip.mp4",
                "smb://127.0.0.1:1445/media/movies/clip.mp4",
                "smb://127.0.0.1/media/movies/",
                "smb://127.0.0.1/media/movies/clip.mp4"
            ),
            seenUrls
        )
    }

    @Test
    fun `deleteFile, quarantineAndDelete, and probePresence use non-default port and keep default 445 verbatim`() =
        runBlocking {
            stubNetworkOk()
            val seenUrls = mutableListOf<String>()
            val dir = mockSmbFile()
            every { dir.listFiles() } returns emptyArray()
            every { dir.listFiles(QUARANTINE_DIRECTORY) } returns emptyArray()
            val file = mockSmbFile(isDir = false)
            every { file.isFile } returns true
            every { file.length() } returns 4L
            every { file.lastModified } returns 1000L
            every { file.inputStream } answers { ByteArrayInputStream(byteArrayOf()) }
            every { fileFactory.create(any(), any()) } answers {
                val url = firstArg<String>()
                seenUrls += url
                if (url.endsWith("/")) dir else file
            }

            client.connect(smbSource(port = 1445), "/media/movies")
            assertTrue(client.deleteFile("a.mp4"))
            client.quarantineAndDelete("b.mp4", RemoteDownloadVersion(4L, 1000L), "s1") { true }
            assertEquals(RemotePresence.Present, client.probePresence("c.mp4"))

            client.connect(smbSource(port = 445), "/media/movies")
            assertTrue(client.deleteFile("a.mp4"))

            val prefix1445 = "smb://127.0.0.1:1445/media/movies/"
            val prefix445 = "smb://127.0.0.1/media/movies/"
            assertEquals(prefix1445, seenUrls[0])
            assertEquals("${prefix1445}a.mp4", seenUrls[1])
            assertEquals("${prefix1445}b.mp4", seenUrls[2])
            assertTrue(seenUrls[3].startsWith("${prefix1445}$QUARANTINE_DIRECTORY/s1-"))
            assertEquals("${prefix1445}$QUARANTINE_DIRECTORY/", seenUrls[4])
            assertTrue(seenUrls[5].startsWith("${prefix1445}$QUARANTINE_DIRECTORY/s1-"))
            assertEquals("${prefix1445}c.mp4", seenUrls[6])
            assertEquals(prefix445, seenUrls[7])
            assertEquals("${prefix445}a.mp4", seenUrls[8])
        }

    @Test
    fun `unbracketed IPv6 literal is wrapped in brackets for non-default and default ports`() = runBlocking {
        stubNetworkOk()
        val seenUrls = mutableListOf<String>()
        val missingRoot = mockSmbFile()
        every { missingRoot.connect() } throws ConnectException()
        val ok = mockSmbFile(exists = true)
        every { fileFactory.create(any(), any()) } answers {
            val url = firstArg<String>()
            seenUrls += url
            if (url == "smb://[::1]:1445/") missingRoot else ok
        }

        val failed = runCatching {
            client.testConnection(smbSource(host = "::1", port = 1445), "/")
        }.exceptionOrNull()
        assertTrue(client.testConnection(smbSource(host = "::1", port = 445), "/"))
        client.connect(smbSource(host = "fe80::1", port = 1445), "/media")

        assertEquals(
            listOf("smb://[::1]:1445/", "smb://[::1]/", "smb://[fe80::1]:1445/media/"),
            seenUrls
        )
        assertTrue("expected SyncException, got $failed", failed is SyncException)
        assertEquals(SyncErrorCode.CONNECTION_REFUSED, (failed as SyncException).code)
        assertEquals("::1", failed.host)
    }

    @Test
    fun `already bracketed IPv6 literal is not double-bracketed`() = runBlocking {
        stubNetworkOk()
        val seenUrls = mutableListOf<String>()
        val ok = mockSmbFile(exists = true)
        every { fileFactory.create(any(), any()) } answers {
            seenUrls += firstArg<String>()
            ok
        }

        assertTrue(client.testConnection(smbSource(host = "[::1]", port = 1445), "/"))
        assertTrue(client.testConnection(smbSource(host = "[::1]", port = 445), "/"))

        assertEquals(listOf("smb://[::1]:1445/", "smb://[::1]/"), seenUrls)
    }

    @Test
    fun `out-of-range port fails fast with UNKNOWN without building a URL or creating a context`() = runBlocking {
        stubNetworkOk()
        val ok = mockSmbFile(exists = true)
        every { fileFactory.create(any(), any()) } returns ok

        for (badPort in listOf(-1, -5, 65536, 70000)) {
            val thrown = runCatching {
                client.connect(smbSource(host = "127.0.0.1", port = badPort), "/")
            }.exceptionOrNull()

            assertTrue("expected SyncException for port=$badPort, got $thrown", thrown is SyncException)
            val sync = thrown as SyncException
            assertEquals(SyncErrorCode.UNKNOWN, sync.code)
            assertEquals(SyncOperation.CONNECT, sync.operation)
            assertEquals("127.0.0.1", sync.host)
            assertNull(sync.message)
        }

        assertTrue("no CIFSContext should be created for invalid ports", createdContexts.isEmpty())
        verify(exactly = 0) { fileFactory.create(any(), any()) }
    }

    @Test
    fun `same host with different ports does not cross-match reconnect contexts or anchoredPrefix`() = runBlocking {
        stubNetworkOk()
        val seenPairs = mutableListOf<Pair<String, CIFSContext>>()
        val dir1445 = mockSmbFile()
        val dir2445 = mockSmbFile()
        val missing3445 = mockSmbFile(exists = false)
        every { fileFactory.create(any(), any()) } answers {
            val url = firstArg<String>()
            val ctx = secondArg<CIFSContext>()
            seenPairs += url to ctx
            when (url) {
                "smb://nas.local:1445/media/" -> dir1445
                "smb://nas.local:2445/media/" -> dir2445
                "smb://nas.local:3445/media/" -> missing3445
                else -> dir1445
            }
        }

        client.connect(smbSource(host = "nas.local", port = 1445), "/media")
        val ctx1445 = createdContexts[0]
        assertEquals("smb://nas.local:1445/media/", seenPairs.last().first)

        val wrongPortLeaf = mockSmbFile(isDir = false)
        every { wrongPortLeaf.name } returns "clip.mp4"
        every { wrongPortLeaf.url.toString() } returns "smb://nas.local:2445/media/clip.mp4"
        every { dir1445.listFiles() } returns arrayOf(wrongPortLeaf)
        val mismatch = runCatching { client.listFiles("media") }.exceptionOrNull()
        assertTrue("expected RemoteScanIncompleteException, got $mismatch", mismatch is RemoteScanIncompleteException)

        client.connect(smbSource(host = "nas.local", port = 2445), "/media")
        val ctx2445 = createdContexts[1]
        assertNotSame(ctx1445, ctx2445)
        assertEquals("smb://nas.local:2445/media/", seenPairs.last().first)

        val matchingLeaf = mockSmbFile(isDir = false)
        every { matchingLeaf.name } returns "clip.mp4"
        every { matchingLeaf.url.toString() } returns "smb://nas.local:2445/media/clip.mp4"
        every { dir2445.listFiles() } returns arrayOf(matchingLeaf)
        assertEquals(listOf("clip.mp4"), client.listFiles("media").map { it.path })

        val failedReconnect = runCatching {
            client.connect(smbSource(host = "nas.local", port = 3445), "/media")
        }.exceptionOrNull()
        assertEquals(SyncErrorCode.PATH_NOT_FOUND, (failedReconnect as SyncException).code)
        verify(exactly = 1) { createdContexts[2].close() }
        verify(exactly = 0) { ctx1445.close(); ctx2445.close() }
    }

    @Test
    fun `silent timeout wrapping ConnectionTimeoutException classifies as TIMEOUT`() = runBlocking {
        stubNetworkOk()
        val silentTimeout = SmbException(
            "Failed to connect to server",
            ConnectionTimeoutException("Connection timeout")
        )

        val shareDir = mockSmbFile()
        every { fileFactory.create("smb://127.0.0.1/media/", any()) } returns shareDir
        every { shareDir.exists() } throws silentTimeout
        val shareErr = runCatching { client.connect(smbSource(port = 445), "/media") }.exceptionOrNull()
        assertEquals(SyncErrorCode.TIMEOUT, (shareErr as SyncException).code)
        assertEquals(SyncOperation.CONNECT, shareErr.operation)

        val root = mockSmbFile()
        every { fileFactory.create("smb://127.0.0.1/", any()) } returns root
        every { root.connect() } throws silentTimeout
        val rootErr = runCatching { client.testConnection(smbSource(port = 445), "/") }.exceptionOrNull()
        assertEquals(SyncErrorCode.TIMEOUT, (rootErr as SyncException).code)
        assertEquals(SyncOperation.CONNECT, rootErr.operation)
        verify(exactly = 1) { createdContexts[1].close() }

        every { shareDir.exists() } returns true
        val dlFile = mockSmbFile(isDir = false)
        every { fileFactory.create("smb://127.0.0.1/media/clip.mp4", any()) } returns dlFile
        every { dlFile.inputStream } throws silentTimeout
        client.connect(smbSource(port = 445), "/media")
        val dlErr = runCatching { client.downloadTo("clip.mp4", ByteArrayOutputStream()) }.exceptionOrNull()
        assertEquals(SyncErrorCode.TIMEOUT, (dlErr as SyncException).code)
        assertEquals(SyncOperation.DOWNLOAD, dlErr.operation)
    }

    @Test
    fun `outermost explicit NT status is not overridden by inner ConnectionTimeoutException`() = runBlocking {
        stubNetworkOk()
        val shareDir = mockSmbFile()
        every { fileFactory.create("smb://127.0.0.1/media/", any()) } returns shareDir
        every { shareDir.exists() } throws SmbException(
            jcifs.smb.NtStatus.NT_STATUS_ACCESS_DENIED,
            ConnectionTimeoutException("Connection timeout")
        )

        val err = runCatching { client.connect(smbSource(port = 445), "/media") }.exceptionOrNull()

        assertTrue("expected SyncException, got $err", err is SyncException)
        assertEquals(SyncErrorCode.ACCESS_DENIED, (err as SyncException).code)
        assertEquals(SyncOperation.CONNECT, err.operation)
    }
    @Test
    fun `non-default root enumeration is blocked before creating a file`() = runBlocking {
        stubNetworkOk()
        val root = mockSmbFile()
        every { root.listFiles() } returns emptyArray()
        every { fileFactory.create(any(), any()) } returns root
        client.connect(smbSource(port = 1445), "/")
        val error = runCatching { client.listDirectories("/") }.exceptionOrNull() as? SyncException
        assertEquals(SyncErrorCode.UNKNOWN, error?.code)
        assertEquals(SyncOperation.BROWSE, error?.operation)
        verify(exactly = 1) { fileFactory.create("smb://127.0.0.1:1445/", any()) }
        verify(exactly = 0) { root.listFiles() }
    }

    @Test
    fun `embedded non-default port also blocks root enumeration`() = runBlocking {
        stubNetworkOk()
        val root = mockSmbFile()
        every { root.listFiles() } returns emptyArray()
        every { fileFactory.create(any(), any()) } returns root
        client.connect(smbSource(host = "127.0.0.1:1445", port = 445), "/")
        val error = runCatching { client.listDirectories("/") }.exceptionOrNull() as? SyncException
        assertEquals(SyncErrorCode.UNKNOWN, error?.code)
        assertEquals("127.0.0.1", error?.host)
        verify(exactly = 0) { root.listFiles() }
    }

    @Test
    fun `default root enumeration and non-default share browsing remain available`() = runBlocking {
        stubNetworkOk()
        val dir = mockSmbFile()
        every { dir.listFiles() } returns emptyArray()
        every { fileFactory.create(any(), any()) } returns dir
        for (port in listOf(0, 445)) {
            client.connect(smbSource(port = port), "/")
            assertTrue(client.listDirectories("/").isEmpty())
        }
        client.connect(smbSource(port = 1445), "/media")
        assertTrue(client.listDirectories("/media").isEmpty())
        verify(exactly = 2) { fileFactory.create("smb://127.0.0.1:1445/media/", any()) }
        verify(exactly = 3) { dir.listFiles() }
    }

    @Test
    fun `legacy embedded IPv4 ports resolve with embedded port precedence`() = runBlocking {
        stubNetworkOk()
        val file = mockSmbFile()
        val urls = mutableListOf<String>()
        every { fileFactory.create(any(), any()) } answers { urls += firstArg<String>(); file }
        for (port in listOf(0, 445, 2445)) client.connect(smbSource("127.0.0.1:1445", port), "/")
        client.connect(smbSource("127.0.0.1", 2445), "/")
        assertEquals(
            listOf("smb://127.0.0.1:1445/", "smb://127.0.0.1:1445/", "smb://127.0.0.1:1445/", "smb://127.0.0.1:2445/"),
            urls
        )
    }

    @Test
    fun `legacy embedded IPv6 ports resolve with embedded port precedence`() = runBlocking {
        stubNetworkOk()
        val file = mockSmbFile()
        val urls = mutableListOf<String>()
        every { fileFactory.create(any(), any()) } answers { urls += firstArg<String>(); file }
        for (port in listOf(0, 445, 2445)) client.connect(smbSource("[::1]:1445", port), "/")
        client.connect(smbSource("[::1]", 2445), "/")
        assertEquals(
            listOf("smb://[::1]:1445/", "smb://[::1]:1445/", "smb://[::1]:1445/", "smb://[::1]:2445/"),
            urls
        )
    }

    @Test
    fun `invalid port takes precedence over offline network`() = runBlocking {
        val cm = mockk<ConnectivityManager>()
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        every { cm.activeNetwork } returns null
        every { cm.getNetworkCapabilities(null) } returns null
        val invalid = runCatching { client.connect(smbSource(port = -1), "/") }.exceptionOrNull() as SyncException
        val valid = runCatching { client.connect(smbSource(port = 445), "/") }.exceptionOrNull() as SyncException
        assertEquals(SyncErrorCode.UNKNOWN, invalid.code)
        assertEquals(SyncOperation.CONNECT, invalid.operation)
        assertEquals(SyncErrorCode.NETWORK_UNAVAILABLE, valid.code)
        verify(exactly = 0) { fileFactory.create(any(), any()) }
        assertTrue(createdContexts.isEmpty())
    }

    @Test
    fun `malformed authorities fail before factories without exposing host`() = runBlocking {
        stubNetworkOk()
        val hosts = listOf(
            "127.0.0.1:1445/", "127.0.0.1/", "127.0.0.1:+1445",
            "127.0.0.1:1445/probe-share", "127.0.0.1:-1", "[::1]:+1445"
        )
        for (host in hosts) {
            val error = runCatching { client.connect(smbSource(host, 445), "/") }.exceptionOrNull() as? SyncException
            assertEquals(SyncErrorCode.UNKNOWN, error?.code)
            assertEquals(SyncOperation.CONNECT, error?.operation)
            assertNull(error?.host)
        }
        verify(exactly = 0) { fileFactory.create(any(), any()) }
        assertTrue(createdContexts.isEmpty())
    }

    @Test
    fun `embedded zero uses default and embedded port wins over field`() = runBlocking {
        stubNetworkOk()
        val file = mockSmbFile()
        val urls = mutableListOf<String>()
        every { fileFactory.create(any(), any()) } answers { urls += firstArg<String>(); file }
        client.connect(smbSource("127.0.0.1:0", 445), "/")
        client.connect(smbSource("127.0.0.1:1445", 2445), "/")
        assertEquals(listOf("smb://127.0.0.1/", "smb://127.0.0.1:1445/"), urls)
        val failure = runCatching { client.listDirectories("/") }.exceptionOrNull() as SyncException
        assertEquals(SyncErrorCode.UNKNOWN, failure.code)
        verify(exactly = 0) { file.listFiles() }
    }

    private suspend fun assertAmbiguousPathRejected(path: String) {
        stubNetworkOk()
        val connectErr = runCatching {
            client.connect(smbSource("smb.example", 1445), path)
        }.exceptionOrNull() as? SyncException
        assertEquals(SyncErrorCode.UNKNOWN, connectErr?.code)
        assertEquals(SyncOperation.CONNECT, connectErr?.operation)
        assertTrue(createdContexts.isEmpty())
        verify(exactly = 0) { fileFactory.create(any(), any()) }

        val file = mockSmbFile()
        every { fileFactory.create(any(), any()) } returns file
        client.connect(smbSource("smb.example", 1445), "/")
        val browse = runCatching { client.listDirectories(path) }.exceptionOrNull() as? SyncException
        assertEquals(SyncErrorCode.UNKNOWN, browse?.code)
        assertEquals(SyncOperation.BROWSE, browse?.operation)
        val batches = mutableListOf<List<cn.vectory.syncplayer.data.model.RemoteFile>>()
        val scanErr = runCatching { client.scanFiles(path) { batches += it } }.exceptionOrNull()
        assertTrue(
            "expected RemoteScanIncompleteException for $path, got $scanErr",
            scanErr is RemoteScanIncompleteException
        )
        assertTrue(batches.isEmpty())
        verify(exactly = 1) { fileFactory.create(any(), any()) }
        verify(exactly = 0) { file.listFiles() }
    }

    @Test
    fun `ambiguous SMB path dot segment fails before connect browse and scan`() = runBlocking {
        assertAmbiguousPathRejected("/./")
    }

    @Test
    fun `ambiguous SMB path parent traversal fails before connect browse and scan`() = runBlocking {
        assertAmbiguousPathRejected("/media/..")
    }

    @Test
    fun `ambiguous SMB path double slash fails before connect browse and scan`() = runBlocking {
        assertAmbiguousPathRejected("//")
    }

    @Test
    fun `ambiguous SMB path trailing slash fails before connect browse and scan`() = runBlocking {
        assertAmbiguousPathRejected("/media/")
    }

    @Test
    fun `jcifs locator and root guard use the same embedded port`() = runBlocking {
        stubNetworkOk()
        val file = mockSmbFile()
        every { fileFactory.create(any(), any()) } answers {
            val cifs = secondArg<CIFSContext>()
            every { cifs.urlHandler } returns jcifs.smb.Handler(cifs)
            val locator = SmbFile(firstArg<String>(), cifs).locator
            assertEquals(1445, locator.port)
            assertTrue(locator.isRoot)
            assertNull(locator.share)
            file
        }
        client.connect(smbSource("127.0.0.1:1445", 2445), "/")
        val failure = runCatching { client.listDirectories("/") }.exceptionOrNull() as SyncException
        assertEquals(SyncErrorCode.UNKNOWN, failure.code)
        verify(exactly = 0) { file.listFiles() }
    }

    @Test
    fun `embedded overflow and out of range ports fail before factories`() = runBlocking {
        stubNetworkOk()
        for (host in listOf("127.0.0.1:65536", "127.0.0.1:9999999999999999999999")) {
            val error = runCatching { client.connect(smbSource(host, 445), "/") }.exceptionOrNull() as SyncException
            assertEquals(SyncErrorCode.UNKNOWN, error.code)
            assertEquals(SyncOperation.CONNECT, error.operation)
        }
        verify(exactly = 0) { fileFactory.create(any(), any()) }
        assertTrue(createdContexts.isEmpty())
    }

}
