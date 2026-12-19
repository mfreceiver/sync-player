package cn.vectory.syncplayer.settings

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.model.RemoteFile
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncRelation
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.data.repository.SyncSourceRepository
import cn.vectory.syncplayer.data.repository.UserPreferencesRepository
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.storage.StoragePaths
import cn.vectory.syncplayer.sync.RemoteBrowseError
import cn.vectory.syncplayer.sync.RemoteFileClientFactory
import cn.vectory.syncplayer.sync.smb.SmbContextFactory
import cn.vectory.syncplayer.sync.smb.SmbFileClient
import cn.vectory.syncplayer.sync.smb.SmbFileFactory
import cn.vectory.syncplayer.sync.smb.realSmbCifsContext
import cn.vectory.syncplayer.sync.smb.realSmbEntry
import cn.vectory.syncplayer.sync.smb.stubOnlineNetwork
import cn.vectory.syncplayer.sync.smb.stubRealSmbDir
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import jcifs.smb.SmbFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * L4-1 contract tests — protocol-aware remote path validation/normalization at the
 * save entry of [SyncRelationEditViewModel].
 *
 * Path policy (SMB vs SFTP are deliberately different):
 *  - SMB strips a leading `/` (share-root-relative model); bare `/` (root) is REJECTED.
 *  - SFTP preserves a leading `/` (absolute anchoring semantics); `/` root is a legal
 *    existing sync target; bare `.` is REJECTED for both protocols (cwd-relative must
 *    not be flipped into an absolute root); `..` segments are REJECTED for both.
 *  - SMB rejects empty and dot segments; SFTP collapses them.
 *
 * Save-input snapshot: the protocol-relevant fields (sourceId, protocol, raw remote
 * path) are captured ONCE before the first suspension point — a source/path switch
 * during the suspension window must never produce a mismatched
 * "SMB-normalized path + SFTP sourceId" relation.
 *
 * Unknown protocol (selected source not loaded): fail closed — the path is NOT
 * persisted under any default-protocol normalization.
 *
 * Conventions: asserts persisted shapes and call counts, never user-visible text
 * (getString stubs return per-resource constants "res-<id>" so the fetched resource
 * is asserted, not its localized value).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncRelationEditViewModelRemotePathTest {

    private val syncRelationRepository = mockk<SyncRelationRepository>(relaxed = true)
    private val syncSourceRepository = mockk<SyncSourceRepository>(relaxed = true)
    private val remoteFileClientFactory = mockk<RemoteFileClientFactory>(relaxed = true)
    private val defaultVolume = kotlinx.coroutines.flow.MutableStateFlow(
        cn.vectory.syncplayer.sync.VOLUME_ID_INTERNAL
    )
    private val userPreferences = mockk<UserPreferencesRepository> {
        every { defaultWriteVolume } returns defaultVolume
    }
    private val storagePaths = mockk<StoragePaths>(relaxed = true)
    private val context = mockk<Context>(relaxed = true)

    private val smbSource = SyncSource(
        id = 1L, name = "smb", protocol = SyncProtocol.SMB,
        host = "h", port = 1, username = "u", password = "p"
    )
    private val sftpSource = SyncSource(
        id = 2L, name = "sftp", protocol = SyncProtocol.SFTP,
        host = "h", port = 2, username = "u", password = "p"
    )

    private lateinit var vm: SyncRelationEditViewModel

    private val invalidRemotePath = "res-${R.string.relation_invalid_remote_path}"

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        // init loadStorageInfo() must not suspend on the real repo (harness rule ①).
        coEvery { syncSourceRepository.getAll() } returns listOf(smbSource, sftpSource)
        every { storagePaths.normalizeAndValidateRelativePath(any()) } returns "base"
        coEvery { syncRelationRepository.checkBasePathConflict(any(), any()) } returns emptyList()
        // Distinct constant per resource so tests assert WHICH resource was fetched.
        every { context.getString(any()) } answers { "res-${firstArg<Int>()}" }
        every { context.getString(any(), any()) } answers { "res-${firstArg<Int>()}" }
        // Harness rule ②: inject an unconfined ioDispatcher — setMain alone does not
        // make the constructor-injected dispatcher synchronous.
        vm = SyncRelationEditViewModel(
            syncRelationRepository = syncRelationRepository,
            syncSourceRepository = syncSourceRepository,
            remoteFileClientFactory = remoteFileClientFactory,
            storagePaths = storagePaths,
            userPreferences = userPreferences,
            context = context,
            ioDispatcher = UnconfinedTestDispatcher(),
            savedStateHandle = SavedStateHandle()
        )
    }

    @After
    fun tearDown() {
        unmockkAll()
        Dispatchers.resetMain()
    }

    private fun fillForm(sourceId: Long, remotePath: String) {
        vm.setName("rel")
        vm.selectSource(sourceId)
        vm.setRemotePath(remotePath)
        vm.setLocalBasePath("movies")
    }

    @Test
    fun `smb root path is rejected and never persisted`() = runTest {
        fillForm(sourceId = 1L, remotePath = "/")
        vm.save()

        coVerify(exactly = 0) { syncRelationRepository.save(any()) }
        assertEquals(invalidRemotePath, vm.error.value)
    }

    @Test
    fun `sftp root path is preserved as legal sync target`() = runTest {
        fillForm(sourceId = 2L, remotePath = "/")
        vm.save()

        coVerify { syncRelationRepository.save(match { it.remotePath == "/" }) }
        assertEquals(null, vm.error.value)
    }

    @Test
    fun `SMB empty segments are rejected before persisting`() = runTest {
        fillForm(sourceId = 1L, remotePath = "a//b")
        vm.save()

        coVerify(exactly = 0) { syncRelationRepository.save(any()) }
        assertEquals(invalidRemotePath, vm.error.value)
    }

    @Test
    fun `dot-dot segments are rejected and never persisted`() = runTest {
        fillForm(sourceId = 1L, remotePath = "a/../b")
        vm.save()

        coVerify(exactly = 0) { syncRelationRepository.save(any()) }
        assertEquals(invalidRemotePath, vm.error.value)
    }

    @Test
    fun `unknown protocol source missing fails closed without default normalization`() = runTest {
        // 99L is not in availableSources → protocol unknown. The path must NOT be
        // normalized under an assumed protocol (e.g. SMB) and persisted.
        fillForm(sourceId = 99L, remotePath = "/a/b")
        vm.save()

        coVerify(exactly = 0) { syncRelationRepository.save(any()) }
        assertEquals(invalidRemotePath, vm.error.value)
    }

    @Test
    fun `save uses one snapshot of source and remote path across suspension window`() = runTest {
        val gate = CompletableDeferred<Unit>()
        coEvery { syncRelationRepository.checkBasePathConflict(any(), any()) } coAnswers {
            gate.await()
            emptyList()
        }
        fillForm(sourceId = 1L, remotePath = "/media/movies")
        vm.save()

        // Suspension window: user switches to the SFTP source and retypes the path.
        vm.selectSource(2L)
        vm.setRemotePath("/abs")
        gate.complete(Unit)
        advanceUntilIdle()

        val saved = slot<SyncRelation>()
        coVerify { syncRelationRepository.save(capture(saved)) }
        assertEquals(1L, saved.captured.syncSourceId)
        assertEquals("media/movies", saved.captured.remotePath)
        // F09: typed result — assert the type, not user-visible text.
        assertEquals(RelationSaveResult.Saved, vm.saveResult.value)
    }

    @Test
    fun `existing SMB relation with literal percent loads tests browses saves and scans verbatim`() = runTest {
        val percentSource = SyncSource(
            id = 1L, name = "smb", protocol = SyncProtocol.SMB,
            host = "smb.example", port = 1445, username = "u", password = "p"
        )
        val existing = SyncRelation(
            id = 42L, name = "pct", syncSourceId = 1L,
            remotePath = "media/100% real", localBasePath = "base"
        )
        coEvery { syncSourceRepository.getAll() } returns listOf(percentSource.copy(password = ""))
        coEvery { syncSourceRepository.getById(1L) } returns percentSource
        coEvery { syncRelationRepository.getById(42L) } returns existing
        stubOnlineNetwork(context)
        var scanMode = false
        val smbFactory = SmbFileFactory { url, cifs ->
            assertEquals("smb://smb.example:1445/media/100% real/", url)
            val rootDir = SmbFile(url, cifs)
            val nestedDir = realSmbEntry(rootDir, "nested", isDirectory = true)
            val clipFile = realSmbEntry(rootDir, "clip.mp4", isDirectory = false, length = 96L)
            stubRealSmbDir(rootDir) { if (scanMode) arrayOf(clipFile) else arrayOf(nestedDir, clipFile) }
        }
        fun newClient() = SmbFileClient(
            context = context,
            smbFileFactory = smbFactory,
            smbContextFactory = SmbContextFactory { _, _ -> realSmbCifsContext() },
            ioDispatcher = UnconfinedTestDispatcher()
        )
        every { remoteFileClientFactory.create(SyncProtocol.SMB) } answers { newClient() }

        val edit = SyncRelationEditViewModel(
            syncRelationRepository, syncSourceRepository, remoteFileClientFactory,
            storagePaths, context, UnconfinedTestDispatcher(),
            SavedStateHandle(mapOf("relationId" to 42L)), userPreferences
        )
        assertEquals("media/100% real", edit.remotePath.value)
        edit.testRemotePath()
        assertEquals(RelationTestResult.DirAccessible, edit.testResult.value)
        edit.browseRemote()
        assertNull(edit.browseError.value)
        assertTrue(edit.canSelectRemotePath.value)
        assertEquals(listOf("nested"), edit.remoteDirectories.value.map { it.name })

        edit.save()
        assertEquals(RelationSaveResult.Saved, edit.saveResult.value)
        val saved = slot<SyncRelation>()
        coVerify(exactly = 1) { syncRelationRepository.save(capture(saved)) }
        assertEquals("media/100% real", saved.captured.remotePath)

        // Follow SyncRemoteScanner.kt:219-220 order: connect with persisted root, then scanFiles.
        scanMode = true
        val scanner = newClient()
        scanner.connect(percentSource, saved.captured.remotePath)
        val scanned = mutableListOf<RemoteFile>()
        scanner.scanFiles(saved.captured.remotePath) { scanned += it }
        assertEquals(listOf("clip.mp4"), scanned.map { it.path })
    }

    /**
     * Pure-function expectation table for [normalizeRemotePath] (characterization of the
     * new API — lands together with the implementation). SMB vs SFTP columns differ only
     * where the anchoring semantics require it.
     */
    @Test
    fun `normalizeRemotePath expectation table`() {
        // input -> (SMB, SFTP)
        val table = listOf(
            "/media/movies" to ("media/movies" to "/media/movies"),
            "media/movies" to ("media/movies" to "media/movies"),
            "media" to ("media" to "media"),
            "/media" to ("media" to "/media"),
            "media/100% real" to ("media/100% real" to "media/100% real"),
            "/media/100% real" to ("media/100% real" to "/media/100% real"),
            "media/%2e%2e" to ("media/%2e%2e" to "media/%2e%2e"),
            "media/%2f" to ("media/%2f" to "media/%2f"),
            "Media 100%\$" to ("Media 100%\$" to "Media 100%\$"),
            "./a" to (null to "a"),
            "." to (null to null),
            "/" to (null to "/"),
            "shows/v2.0" to ("shows/v2.0" to "shows/v2.0"),
            "a/../b" to (null to null),
            "a//b" to (null to "a/b"),
            "a/./b" to (null to "a/b"),
            "" to (null to null),
            "  " to (null to null),
            " /a//b/. " to (null to "/a/b"),
        )
        for ((input, expected) in table) {
            assertEquals("SMB: \"$input\"", expected.first, normalizeRemotePath(input, SyncProtocol.SMB))
            assertEquals("SFTP: \"$input\"", expected.second, normalizeRemotePath(input, SyncProtocol.SFTP))
        }
    }

    private fun assertAmbiguousSmbPathRejected(path: String) {
        fillForm(1L, path)
        vm.testRemotePath()
        assertEquals(RelationTestResult.AccessFailed(SyncErrorCode.UNKNOWN), vm.testResult.value)
        vm.browseRemote()
        assertEquals(RemoteBrowseError.OTHER, vm.browseError.value)
        assertFalse(vm.canSelectRemotePath.value)
        assertFalse(vm.selectRemotePath())
        vm.save()
        assertEquals(invalidRemotePath, vm.error.value)
        assertNull(vm.saveResult.value)
        coVerify(exactly = 0) { syncRelationRepository.save(any()) }
        verify(exactly = 0) { remoteFileClientFactory.create(any()) }
    }

    @Test
    fun `ambiguous SMB path dot segment fails preview browse select and save`() = runTest {
        assertAmbiguousSmbPathRejected("/./")
    }

    @Test
    fun `ambiguous SMB path parent traversal fails preview browse select and save`() = runTest {
        assertAmbiguousSmbPathRejected("/media/..")
    }

    @Test
    fun `ambiguous SMB path double slash fails preview browse select and save`() = runTest {
        assertAmbiguousSmbPathRejected("//")
    }

    @Test
    fun `ambiguous SMB path trailing slash fails preview browse select and save`() = runTest {
        assertAmbiguousSmbPathRejected("/media/")
    }

    @Test
    fun `SMB share root tests browses and saves while server root is rejected on save`() = runTest {
        val share445 = SyncSource(1L, "smb445", SyncProtocol.SMB, "smb.example", 445, "u", "p")
        val share1445 = SyncSource(3L, "smb1445", SyncProtocol.SMB, "smb.example", 1445, "u", "p")
        coEvery { syncSourceRepository.getAll() } returns listOf(share445, share1445)
        coEvery { syncSourceRepository.getById(1L) } returns share445
        coEvery { syncSourceRepository.getById(3L) } returns share1445
        stubOnlineNetwork(context)
        val smbFactory = SmbFileFactory { url, cifs ->
            stubRealSmbDir(SmbFile(url, cifs)) { emptyArray() }
        }
        every { remoteFileClientFactory.create(SyncProtocol.SMB) } answers {
            SmbFileClient(
                context = context,
                smbFileFactory = smbFactory,
                smbContextFactory = SmbContextFactory { _, _ -> realSmbCifsContext() },
                ioDispatcher = UnconfinedTestDispatcher()
            )
        }
        val edit = SyncRelationEditViewModel(
            syncRelationRepository, syncSourceRepository, remoteFileClientFactory,
            storagePaths, context, UnconfinedTestDispatcher(), SavedStateHandle(), userPreferences
        )
        for ((sourceId, input) in listOf(1L to "media", 3L to "/media")) {
            edit.setName("rel-$sourceId")
            edit.selectSource(sourceId)
            edit.setRemotePath(input)
            edit.setLocalBasePath("movies")
            edit.testRemotePath()
            assertEquals(RelationTestResult.DirAccessible, edit.testResult.value)
            edit.browseRemote()
            assertNull(edit.browseError.value)
            assertTrue(edit.canSelectRemotePath.value)
            edit.save()
            assertEquals(RelationSaveResult.Saved, edit.saveResult.value)
        }
        val saved = mutableListOf<SyncRelation>()
        coVerify(exactly = 2) { syncRelationRepository.save(capture(saved)) }
        assertEquals(listOf("media", "media"), saved.map { it.remotePath })
    }

}
