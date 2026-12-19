package cn.vectory.syncplayer.sync.sftp

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.sync.RemoteDeleteAttempt
import cn.vectory.syncplayer.sync.RemoteDownloadVersion
import cn.vectory.syncplayer.sync.RemotePresence
import cn.vectory.syncplayer.sync.RemoteScanQuarantineBlockedException
import cn.vectory.syncplayer.sync.quarantineLaneRelativeDir
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.RemoteResourceInfo
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class SftpFileClientQuarantineSessionTest {

    private val context = mockk<Context>(relaxed = true)
    private val sshClient = mockk<SSHClient>(relaxed = true)
    private val sftpClient = mockk<SFTPClient>(relaxed = true)
    private val client = SftpFileClient(context, sshClientFactory = { sshClient })
    private val source = SyncSource(
        name = "s",
        protocol = SyncProtocol.SFTP,
        host = "host",
        port = 22,
        username = "u",
        password = "p",
    )
    private var tempDir: File? = null

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("sftp-quarantine-session-").toFile()
        every { context.filesDir } returns tempDir
        val cm = mockk<ConnectivityManager>()
        val network = mockk<android.net.Network>()
        val caps = mockk<NetworkCapabilities>()
        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        every { cm.activeNetwork } returns network
        every { cm.getNetworkCapabilities(network) } returns caps
        every { caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
        every { sshClient.newSFTPClient() } returns sftpClient
        runBlocking { client.connect(source, "/") }
    }

    @After
    fun tearDown() {
        tempDir?.deleteRecursively()
        tempDir = null
    }

    private fun regularAttrs(size: Long = 10L, mtimeSec: Long = 2L): FileAttributes = mockk {
        every { type } returns FileMode.Type.REGULAR
        every { has(FileAttributes.Flag.SIZE) } returns true
        every { has(FileAttributes.Flag.ACMODTIME) } returns true
        every { this@mockk.size } returns size
        every { mtime } returns mtimeSec
    }

    private fun dirAttrs(): FileAttributes = mockk {
        every { type } returns FileMode.Type.DIRECTORY
    }

    private fun resourceInfo(
        name: String,
        isDir: Boolean,
        size: Long = 10L,
        mtimeSec: Long = 2L,
    ): RemoteResourceInfo = mockk {
        every { this@mockk.name } returns name
        every { isDirectory } returns isDir
        every { isRegularFile } returns !isDir
        every { attributes } returns if (isDir) dirAttrs() else regularAttrs(size, mtimeSec)
    }

    @Test
    fun `verifyDeleteQuarantineClean is read-only and performs zero mutations when dir is missing`() = runBlocking {
        every { sftpClient.lstat("/.sync-player-quarantine") } throws
            SFTPException(Response.StatusCode.NO_SUCH_FILE, "missing")

        client.verifyDeleteQuarantineClean()

        verify(exactly = 0) { sftpClient.mkdir(any()) }
        verify(exactly = 0) { sftpClient.rename(any(), any()) }
        verify(exactly = 0) { sftpClient.rm(any()) }
    }

    @Test
    fun `verifyDeleteQuarantineClean allows empty nested subdirs and blocks nested or flat files`() = runBlocking {
        every { sftpClient.lstat("/.sync-player-quarantine") } returns dirAttrs()
        every { sftpClient.ls("/.sync-player-quarantine") } returns listOf(resourceInfo("run-old", isDir = true))
        every { sftpClient.ls("/.sync-player-quarantine/run-old") } returns listOf(resourceInfo("lane-0", isDir = true))
        every { sftpClient.ls("/.sync-player-quarantine/run-old/lane-0") } returns emptyList()

        client.verifyDeleteQuarantineClean()
        verify(exactly = 0) { sftpClient.mkdir(any()) }
        verify(exactly = 0) { sftpClient.rename(any(), any()) }
        verify(exactly = 0) { sftpClient.rm(any()) }

        // File inside nested lane subdir blocks.
        every { sftpClient.ls("/.sync-player-quarantine/run-old/lane-0") } returns
            listOf(resourceInfo("leftover", isDir = false))
        val nestedErr = runCatching { client.verifyDeleteQuarantineClean() }.exceptionOrNull() as SyncException
        assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, nestedErr.code)

        // Legacy flat file directly under quarantine root blocks.
        every { sftpClient.ls("/.sync-player-quarantine") } returns listOf(resourceInfo("flat-leftover", isDir = false))
        val flatErr = runCatching { client.verifyDeleteQuarantineClean() }.exceptionOrNull() as SyncException
        assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, flatErr.code)
    }

    @Test
    fun `lane-scoped quarantineAndDelete checks own lane subdir on every file without touching root`() = runBlocking {
        val runId = "run-123"
        val lane0Rel = quarantineLaneRelativeDir(runId, 0)
        val lane0Path = "/$lane0Rel"
        val existingDirs = mutableSetOf<String>()
        every { sftpClient.lstat(any()) } answers {
            val path = firstArg<String>()
            when {
                path in existingDirs -> dirAttrs()
                path.startsWith("/.sync-player-quarantine") && !path.contains("scan-") ->
                    throw SFTPException(Response.StatusCode.NO_SUCH_FILE, "missing")
                else -> regularAttrs()
            }
        }
        every { sftpClient.mkdir(any()) } answers { existingDirs.add(firstArg()) }
        every { sftpClient.ls(lane0Path) } returns emptyList()

        client.ensureDeleteQuarantineLanes(runId, listOf(0, 1))
        client.verifyDeleteQuarantineLaneEmpty(runId, 0)

        val isolatedPaths = mutableListOf<String>()
        val targetSlot = slot<String>()
        every { sftpClient.rename(any(), capture(targetSlot)) } answers {
            isolatedPaths.add(targetSlot.captured)
        }

        val attempt = RemoteDeleteAttempt()
        val version = RemoteDownloadVersion(10L, 2_000L)
        withContext(attempt) {
            client.quarantineAndDelete("a.mp4", version, "scan", quarantineLaneDir = lane0Rel) { true }
            client.quarantineAndDelete("b.mp4", version, "scan", quarantineLaneDir = lane0Rel) { true }
            client.quarantineAndDelete("c.mp4", version, "scan", quarantineLaneDir = lane0Rel) { true }
        }

        verify(exactly = 1) { sftpClient.mkdir("/.sync-player-quarantine") }
        verify(exactly = 1) { sftpClient.mkdir("/.sync-player-quarantine/$runId") }
        verify(exactly = 1) { sftpClient.mkdir("/.sync-player-quarantine/$runId/lane-0") }
        verify(exactly = 1) { sftpClient.mkdir("/.sync-player-quarantine/$runId/lane-1") }
        // 1 verifyDeleteQuarantineLaneEmpty + 3 per-file lane checks (no session skip), 0 root ls.
        verify(exactly = 4) { sftpClient.ls(lane0Path) }
        verify(exactly = 0) { sftpClient.ls("/.sync-player-quarantine") }
        verify(exactly = 3) { sftpClient.rename(any(), any()) }
        verify(exactly = 3) { sftpClient.rm(any()) }
        assertTrue(isolatedPaths.all { it.startsWith("$lane0Path/scan-") })
        assertTrue(attempt.preStatNanos >= 0L && attempt.renameNanos >= 0L)
    }

    @Test
    fun `external file planted in lane subdir after Stage A blocks subsequent rename`() = runBlocking {
        val runId = "run-mid-batch"
        val lane0Rel = quarantineLaneRelativeDir(runId, 0)
        val lane0Path = "/$lane0Rel"
        val laneEntries = mutableListOf<RemoteResourceInfo>()
        every { sftpClient.lstat(any()) } answers {
            val path = firstArg<String>()
            if (path.startsWith("/.sync-player-quarantine") && !path.contains("scan-")) dirAttrs() else regularAttrs()
        }
        every { sftpClient.ls(lane0Path) } answers { laneEntries.toList() }

        val version = RemoteDownloadVersion(10L, 2_000L)
        client.quarantineAndDelete("a.mp4", version, "scan", quarantineLaneDir = lane0Rel) { true }
        // External client plants an unknown file in lane-0 before b.mp4 is processed.
        laneEntries.add(resourceInfo("foreign-file.tmp", isDir = false))

        val err = runCatching {
            client.quarantineAndDelete("b.mp4", version, "scan", quarantineLaneDir = lane0Rel) { true }
        }.exceptionOrNull() as SyncException

        assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, err.code)
        verify(exactly = 1) { sftpClient.rename("/a.mp4", any()) }
        verify(exactly = 0) { sftpClient.rename("/b.mp4", any()) }
        verify(exactly = 1) { sftpClient.rm(any()) }
    }

    @Test
    fun `two SFTP clients sharing missing quarantine dir read missing concurrently without mkdir race`() =
        runBlocking {
            val dirs = ConcurrentHashMap.newKeySet<String>()
            val files = ConcurrentHashMap.newKeySet<String>().apply {
                add("/a.mp4")
                add("/b.mp4")
            }
            val mutations = Collections.synchronizedList(mutableListOf<String>())
            val bothSawMissing = CompletableDeferred<Unit>()
            val missingReads = AtomicInteger(0)

            fun fakeSftp(label: String): SFTPClient = mockk(relaxed = true) {
                every { lstat(any()) } answers {
                    val path = firstArg<String>()
                    when {
                        path in dirs -> dirAttrs()
                        path in files -> regularAttrs()
                        path == "/.sync-player-quarantine" -> {
                            if (missingReads.incrementAndGet() >= 2) bothSawMissing.complete(Unit)
                            runBlocking { withTimeout(5_000L) { bothSawMissing.await() } }
                            throw SFTPException(Response.StatusCode.NO_SUCH_FILE, "missing")
                        }
                        else -> throw SFTPException(Response.StatusCode.NO_SUCH_FILE, "missing")
                    }
                }
                every { mkdir(any()) } answers {
                    val path = firstArg<String>()
                    mutations.add("$label:mkdir:$path")
                    if (!dirs.add(path)) {
                        throw SFTPException(Response.StatusCode.FAILURE, "already exists")
                    }
                }
                every { ls(any()) } answers {
                    val dir = firstArg<String>().trimEnd('/')
                    val prefix = "$dir/"
                    val directDirs = dirs.filter { dirPath ->
                        dirPath.startsWith(prefix) && '/' !in dirPath.removePrefix(prefix)
                    }.map { dirPath -> resourceInfo(dirPath.removePrefix(prefix), isDir = true) }
                    val directFiles = files.filter { filePath ->
                        filePath.startsWith(prefix) && '/' !in filePath.removePrefix(prefix)
                    }.map { filePath -> resourceInfo(filePath.removePrefix(prefix), isDir = false) }
                    directDirs + directFiles
                }
                every { rename(any(), any()) } answers {
                    val src = firstArg<String>()
                    val dst = secondArg<String>()
                    mutations.add("$label:rename:$src->$dst")
                    files.remove(src)
                    files.add(dst)
                }
                every { rm(any()) } answers {
                    val path = firstArg<String>()
                    mutations.add("$label:rm:$path")
                    files.remove(path)
                }
            }

            val ssh0 = mockk<SSHClient>(relaxed = true) { every { newSFTPClient() } returns fakeSftp("lane0") }
            val ssh1 = mockk<SSHClient>(relaxed = true) { every { newSFTPClient() } returns fakeSftp("lane1") }
            val client0 = SftpFileClient(context, sshClientFactory = { ssh0 })
            val client1 = SftpFileClient(context, sshClientFactory = { ssh1 })
            client0.connect(source, "/")
            client1.connect(source, "/")

            // Stage A: both clients concurrently observe missing quarantine root; zero remote mutations occur.
            withTimeout(5_000L) {
                listOf(
                    async(Dispatchers.IO) { client0.verifyDeleteQuarantineClean() },
                    async(Dispatchers.IO) { client1.verifyDeleteQuarantineClean() },
                ).awaitAll()
            }
            assertEquals(2, missingReads.get())
            assertTrue("Stage A must not mutate remote: $mutations", mutations.isEmpty())

            // Post-Stage A: lane 0 sequentially creates runId/lane-{0,1}, then both lanes verify & delete.
            val runId = "run-mkdir-race"
            client0.ensureDeleteQuarantineLanes(runId, listOf(0, 1))
            withTimeout(5_000L) {
                listOf(
                    async(Dispatchers.IO) { client0.verifyDeleteQuarantineLaneEmpty(runId, 0) },
                    async(Dispatchers.IO) { client1.verifyDeleteQuarantineLaneEmpty(runId, 1) },
                ).awaitAll()
                listOf(
                    async(Dispatchers.IO) {
                        client0.quarantineAndDelete(
                            "a.mp4",
                            RemoteDownloadVersion(10L, 2_000L),
                            "scan",
                            quarantineLaneDir = quarantineLaneRelativeDir(runId, 0),
                        ) { true }
                    },
                    async(Dispatchers.IO) {
                        client1.quarantineAndDelete(
                            "b.mp4",
                            RemoteDownloadVersion(10L, 2_000L),
                            "scan",
                            quarantineLaneDir = quarantineLaneRelativeDir(runId, 1),
                        ) { true }
                    },
                ).awaitAll()
            }

            assertFalse("/a.mp4" in files)
            assertFalse("/b.mp4" in files)
            assertTrue(files.isEmpty())
            assertTrue(mutations.none { it.startsWith("lane1:mkdir:") })
        }

    @Test
    fun `listFiles and probePresence allow empty nested quarantine subdirs and block nested or flat files`() =
        runBlocking {
            every { sftpClient.ls("/") } returns listOf(
                resourceInfo(".sync-player-quarantine", isDir = true),
                resourceInfo("movie.mp4", isDir = false),
            )
            every { sftpClient.stat("/") } returns dirAttrs()
            every { sftpClient.lstat("/.sync-player-quarantine") } returns dirAttrs()
            every { sftpClient.lstat("/gone.mp4") } throws SFTPException(Response.StatusCode.NO_SUCH_FILE, "missing")
            every { sftpClient.ls("/.sync-player-quarantine") } returns listOf(resourceInfo("run-1", isDir = true))
            every { sftpClient.ls("/.sync-player-quarantine/run-1") } returns
                listOf(resourceInfo("lane-0", isDir = true))
            every { sftpClient.ls("/.sync-player-quarantine/run-1/lane-0") } returns emptyList()

            val scanned = client.listFiles("/")
            assertEquals(listOf("movie.mp4"), scanned.map { it.path })
            assertEquals(RemotePresence.ProvenAbsent, client.probePresence("gone.mp4"))

            // Nested file inside lane subdir blocks both listFiles and probePresence.
            every { sftpClient.ls("/.sync-player-quarantine/run-1/lane-0") } returns
                listOf(resourceInfo("nested-leftover", isDir = false))
            val nestedScanErr = runCatching { client.listFiles("/") }.exceptionOrNull()
            assertTrue(nestedScanErr is RemoteScanQuarantineBlockedException)
            assertEquals(
                RemotePresence.Unknown(SyncErrorCode.SCAN_QUARANTINE_BLOCKED),
                client.probePresence("gone.mp4"),
            )

            // Legacy flat file directly under quarantine root blocks both listFiles and probePresence.
            every { sftpClient.ls("/.sync-player-quarantine") } returns
                listOf(resourceInfo("legacy-flat-leftover", isDir = false))
            val flatScanErr = runCatching { client.listFiles("/") }.exceptionOrNull()
            assertTrue(flatScanErr is RemoteScanQuarantineBlockedException)
            assertEquals(
                RemotePresence.Unknown(SyncErrorCode.SCAN_QUARANTINE_BLOCKED),
                client.probePresence("gone.mp4"),
            )
        }

    @Test
    fun `standalone quarantineAndDelete without lane subdir checks root per file`() = runBlocking {
        every { sftpClient.lstat("/.sync-player-quarantine") } returns dirAttrs()
        every { sftpClient.ls("/.sync-player-quarantine") } returns emptyList()
        every { sftpClient.lstat(match { it != "/.sync-player-quarantine" }) } returns regularAttrs()

        val version = RemoteDownloadVersion(10L, 2_000L)
        client.quarantineAndDelete("a.mp4", version, "scan") { true }
        client.quarantineAndDelete("b.mp4", version, "scan") { true }

        verify(exactly = 2) { sftpClient.ls("/.sync-player-quarantine") }
        verify(exactly = 2) { sftpClient.rm(any()) }
    }
}
