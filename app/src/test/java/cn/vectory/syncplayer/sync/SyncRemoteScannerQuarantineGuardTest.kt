package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncRelation
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.data.repository.SyncLogRepository
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.data.repository.SyncSourceRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.storage.MediaFinalProbe
import cn.vectory.syncplayer.storage.MediaProbeState
import cn.vectory.syncplayer.storage.StoragePaths
import cn.vectory.syncplayer.sync.sftp.SftpFileClient
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.RemoteResourceInfo
import net.schmizz.sshj.sftp.SFTPClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 方案 B（ADR-043）：扫描侧隔离区残留守卫的递归规则。
 *  - 根下空的 run / lane 子目录不算残留（正常运行留下的）；
 *  - 任意层级存在文件（含旧扁平布局的根级文件）→ SCAN_QUARANTINE_BLOCKED，且两列表为空（E8 不变）。
 */
class SyncRemoteScannerQuarantineGuardTest {

    private val videoRepository = mockk<VideoRepository>(relaxed = true)
    private val playbackRepository = mockk<PlaybackRepository>(relaxed = true)
    private val syncRelationRepository = mockk<SyncRelationRepository>(relaxed = true)
    private val syncSourceRepository = mockk<SyncSourceRepository>()
    private val syncLogRepository = mockk<SyncLogRepository>(relaxed = true)
    private val clientFactory = mockk<RemoteFileClientFactory>()
    private val client = mockk<RemoteFileClient>(relaxed = true)
    private val storagePaths = mockk<StoragePaths>()
    private val context = mockk<android.content.Context>(relaxed = true)

    private val relation = SyncRelation(
        id = 1L, name = "r", syncSourceId = 10L, remotePath = "/remote", localBasePath = "videos"
    )
    private val source = SyncSource(
        id = 10L, name = "s", protocol = SyncProtocol.SFTP, host = "h", port = 22,
        username = "u", password = "p"
    )

    private fun stubBasics() {
        coEvery { syncRelationRepository.getById(1L) } returns relation
        coEvery { syncSourceRepository.getById(10L) } returns source
        every { clientFactory.create(SyncProtocol.SFTP) } returns client
        every { storagePaths.toLocalRelativePath("videos", any()) } answers { secondArg() }
        every { storagePaths.toPathUnderBase(any(), any()) } answers { secondArg() }
    }

    /** 带真实主键的本地行（A7 probe 以 local.id 定位 final）。 */
    private fun localRow(p: String = "A.mp4", size: Long = 1L, mtime: Long? = 5_000L, id: Long = 42L) = VideoItemEntity(
        id = id,
        syncRelationId = 1L,
        relativePath = p,
        fileName = p.substringAfterLast('/'),
        fileSize = size,
        remoteModifiedTime = mtime
    )

    private fun scanner() = SyncRemoteScanner(
        syncRelationRepository, syncSourceRepository, videoRepository, playbackRepository,
        syncLogRepository, clientFactory, storagePaths, context, SyncProgressPublisher(),
        MediaFinalProbe { _, _ -> MediaProbeState.VALID }, null, null,
    )

    @Test
    fun `quarantine scan failure preserves code and both empty lists`() = runTest {
        stubBasics()
        coEvery { client.listFiles(any()) } throws RemoteScanQuarantineBlockedException()
        val result = scanner().dryRunLocked(1L)

        assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, result.error?.code)
        assertTrue(result.toDownload.isEmpty())
        assertTrue(result.toDelete.isEmpty())
    }

    private fun sftpEntry(name: String, isDir: Boolean, size: Long = 1L, mtimeSec: Long = 5L): RemoteResourceInfo {
        val attrs = mockk<FileAttributes> {
            every { type } returns if (isDir) FileMode.Type.DIRECTORY else FileMode.Type.REGULAR
            every { has(FileAttributes.Flag.SIZE) } returns true
            every { has(FileAttributes.Flag.ACMODTIME) } returns true
            every { this@mockk.size } returns size
            every { mtime } returns mtimeSec
        }
        return mockk {
            every { this@mockk.name } returns name
            every { isDirectory } returns isDir
            every { isRegularFile } returns !isDir
            every { attributes } returns attrs
        }
    }

    private fun stubRealSftpScanner(
        tempDir: File,
        entriesByDir: Map<String, List<RemoteResourceInfo>>,
    ) {
        stubBasics()
        val sftp = mockk<SFTPClient>(relaxed = true) {
            // ADR-052: the scan first re-checks that the scan root is a directory.
            every { stat(any()) } returns FileAttributes.Builder().withType(FileMode.Type.DIRECTORY).build()
            every { ls(any()) } answers {
                val dir = firstArg<String>().trimEnd('/')
                entriesByDir[dir].orEmpty()
            }
        }
        val ssh = mockk<SSHClient>(relaxed = true) {
            every { newSFTPClient() } returns sftp
        }
        val cm = mockk<android.net.ConnectivityManager>()
        val network = mockk<android.net.Network>()
        val caps = mockk<android.net.NetworkCapabilities>()
        val sftpContext = mockk<android.content.Context>(relaxed = true) {
            every { filesDir } returns tempDir
            every { getSystemService(android.content.Context.CONNECTIVITY_SERVICE) } returns cm
        }
        every { cm.activeNetwork } returns network
        every { cm.getNetworkCapabilities(network) } returns caps
        every { caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
        every { clientFactory.create(SyncProtocol.SFTP) } returns
            SftpFileClient(sftpContext, sshClientFactory = { ssh }, ioDispatcher = Dispatchers.Unconfined)
    }

    @Test
    fun `scanner allows empty quarantine run and lane subdirectories`() = runTest {
        val tempDir = Files.createTempDirectory("scanner-q-empty-").toFile()
        try {
            stubRealSftpScanner(
                tempDir,
                mapOf(
                    "/remote" to listOf(
                        sftpEntry(QUARANTINE_DIRECTORY, isDir = true),
                        sftpEntry("A.mp4", isDir = false),
                    ),
                    "/remote/$QUARANTINE_DIRECTORY" to listOf(sftpEntry("run-1", isDir = true)),
                    "/remote/$QUARANTINE_DIRECTORY/run-1" to listOf(
                        sftpEntry("lane-0", isDir = true),
                        sftpEntry("lane-1", isDir = true),
                    ),
                    "/remote/$QUARANTINE_DIRECTORY/run-1/lane-0" to emptyList(),
                    "/remote/$QUARANTINE_DIRECTORY/run-1/lane-1" to emptyList(),
                ),
            )
            coEvery { videoRepository.getBySyncRelationId(1L) } returns emptyList()

            val result = scanner().dryRunLocked(1L)

            assertNull(result.error)
            assertEquals(listOf("A.mp4"), result.toDownload.map { it.relativePath })
            assertTrue(result.toDelete.isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `scanner blocks when nested quarantine lane subdir contains a leftover file`() = runTest {
        val tempDir = Files.createTempDirectory("scanner-q-nested-").toFile()
        try {
            stubRealSftpScanner(
                tempDir,
                mapOf(
                    "/remote" to listOf(
                        sftpEntry(QUARANTINE_DIRECTORY, isDir = true),
                        sftpEntry("A.mp4", isDir = false),
                    ),
                    "/remote/$QUARANTINE_DIRECTORY" to listOf(sftpEntry("run-1", isDir = true)),
                    "/remote/$QUARANTINE_DIRECTORY/run-1" to listOf(sftpEntry("lane-2", isDir = true)),
                    "/remote/$QUARANTINE_DIRECTORY/run-1/lane-2" to listOf(
                        sftpEntry("leftover.mp4", isDir = false),
                    ),
                ),
            )
            coEvery { videoRepository.getBySyncRelationId(1L) } returns listOf(localRow("stale.mp4"))

            val result = scanner().dryRunLocked(1L)

            assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, result.error?.code)
            assertTrue(result.toDownload.isEmpty())
            assertTrue(result.toDelete.isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `scanner blocks when legacy flat quarantine file exists at root`() = runTest {
        val tempDir = Files.createTempDirectory("scanner-q-flat-").toFile()
        try {
            stubRealSftpScanner(
                tempDir,
                mapOf(
                    "/remote" to listOf(
                        sftpEntry(QUARANTINE_DIRECTORY, isDir = true),
                        sftpEntry("A.mp4", isDir = false),
                    ),
                    "/remote/$QUARANTINE_DIRECTORY" to listOf(
                        sftpEntry("legacy-flat-leftover.mp4", isDir = false),
                    ),
                ),
            )
            coEvery { videoRepository.getBySyncRelationId(1L) } returns listOf(localRow("stale.mp4"))

            val result = scanner().dryRunLocked(1L)

            assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, result.error?.code)
            assertTrue(result.toDownload.isEmpty())
            assertTrue(result.toDelete.isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `scanner fails closed when quarantine nesting exceeds the scan depth limit`() = runTest {
        val tempDir = Files.createTempDirectory("scanner-q-depth-").toFile()
        try {
            val entries = mutableMapOf<String, List<RemoteResourceInfo>>(
                "/remote" to listOf(
                    sftpEntry(QUARANTINE_DIRECTORY, isDir = true),
                    sftpEntry("A.mp4", isDir = false),
                ),
                "/remote/$QUARANTINE_DIRECTORY" to listOf(sftpEntry("d0", isDir = true)),
            )
            var dir = "/remote/$QUARANTINE_DIRECTORY"
            repeat(MAX_QUARANTINE_SCAN_DEPTH + 2) { level ->
                val child = "$dir/d$level"
                entries[dir] = listOf(sftpEntry("d$level", isDir = true))
                dir = child
            }
            // Fully empty tree: only the depth limit itself can block, so removing the limit
            // would make this test fail instead of silently still blocking on a leftover file.
            entries[dir] = emptyList()
            stubRealSftpScanner(tempDir, entries)
            coEvery { videoRepository.getBySyncRelationId(1L) } returns listOf(localRow("stale.mp4"))

            val result = scanner().dryRunLocked(1L)

            assertEquals(SyncErrorCode.SCAN_QUARANTINE_BLOCKED, result.error?.code)
            assertTrue(result.toDownload.isEmpty())
            assertTrue(result.toDelete.isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
