package cn.vectory.syncplayer.settings

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.model.RemoteFile
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import cn.vectory.syncplayer.data.repository.SyncSourceRepository
import cn.vectory.syncplayer.data.repository.UserPreferencesRepository
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.domain.sync.SyncException
import cn.vectory.syncplayer.domain.sync.SyncOperation
import cn.vectory.syncplayer.storage.StoragePaths
import cn.vectory.syncplayer.sync.RemoteFileClient
import cn.vectory.syncplayer.sync.RemoteFileClientFactory
import cn.vectory.syncplayer.sync.VOLUME_ID_INTERNAL
import io.mockk.coVerify
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 浏览对话框的失败态文案（冒烟缺陷 S1）：主机密钥变更被拒时，对话框里显示的必须是与
 * [SyncErrorCode.HOST_KEY_MISMATCH] 对应的资源，而不是通用的「浏览远程目录失败」。
 *
 * 冒烟证据（`p1-f-browse-mismatch.txt`）是 UI dump 里对话框内的文本：snackbar 叠在对话框
 * 遮罩之下，不构成用户可见的提示，所以这里只查对话框子树。节点定位用资源值；断言对象是
 * 「对话框里出现了哪个资源」，不断言措辞。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class SyncRelationEditBrowseFailureComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val syncRelationRepository = mockk<SyncRelationRepository>(relaxed = true)
    private val syncSourceRepository = mockk<SyncSourceRepository>(relaxed = true)
    private val remoteFileClientFactory = mockk<RemoteFileClientFactory>()
    private val userPreferences = mockk<UserPreferencesRepository> {
        every { defaultWriteVolume } returns MutableStateFlow(VOLUME_ID_INTERNAL)
    }
    private val storagePaths = mockk<StoragePaths>(relaxed = true)
    private val client = mockk<RemoteFileClient>(relaxed = true)
    private val source = SyncSource(
        id = 1L, name = "nas", protocol = SyncProtocol.SFTP,
        host = "h", port = 22, username = "u", password = "p"
    )

    @Before
    fun setUp() {
        coEvery { syncSourceRepository.getAll() } returns listOf(source)
        coEvery { syncSourceRepository.getById(1L) } returns source
        every { storagePaths.normalizeAndValidateRelativePath(any()) } returns "base"
        every { remoteFileClientFactory.create(SyncProtocol.SFTP) } returns client
        // 被阻止的连接：SftpFileClient 在握手被拒时抛出的结构化错误。
        coEvery { client.connect(any(), any()) } throws
            SyncException(SyncErrorCode.HOST_KEY_MISMATCH, SyncOperation.CONNECT)
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    /** 对话框子树里是否出现给定文本（不含叠在遮罩下的 snackbar）。 */
    private fun dialogShows(text: String): Boolean {
        val dialog = composeRule.onNode(isDialog()).fetchSemanticsNode()
        fun shows(node: SemanticsNode): Boolean =
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true ||
                node.children.any(::shows)
        return shows(dialog)
    }

    private fun showRelationForm(onBack: () -> Unit = {}): SyncRelationEditViewModel {
        val viewModel = SyncRelationEditViewModel(
            syncRelationRepository = syncRelationRepository,
            syncSourceRepository = syncSourceRepository,
            remoteFileClientFactory = remoteFileClientFactory,
            storagePaths = storagePaths,
            userPreferences = userPreferences,
            context = context,
            ioDispatcher = UnconfinedTestDispatcher(),
            savedStateHandle = SavedStateHandle()
        )
        composeRule.setContent {
            MaterialTheme {
                SyncRelationEditScreen(viewModel = viewModel, onNavigateBack = onBack)
            }
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            viewModel.selectSource(source.id)
            viewModel.setRemotePath("/player")
        }
        composeRule.waitForIdle()
        return viewModel
    }

    @Test
    fun browseDialogExplainsARejectedHostKeyInsteadOfTheGenericFailure() {
        val viewModel = showRelationForm()
        composeRule.onNodeWithContentDescription(context.getString(R.string.relation_browse)).performClick()
        composeRule.waitUntil { !viewModel.isBrowsing.value }
        composeRule.waitForIdle()

        assertTrue(dialogShows(context.getString(R.string.sync_error_host_key_mismatch)))
        assertTrue(!dialogShows(context.getString(R.string.relation_remote_browse_failed)))
    }

    @Test
    fun browseDialogKeepsTheGenericFailureForAnUnclassifiedError() {
        // 对照组：码没有专属文案时，对话框仍显示通用的浏览失败资源。
        coEvery { client.connect(any(), any()) } throws
            SyncException(SyncErrorCode.UNKNOWN, SyncOperation.CONNECT)
        val viewModel = showRelationForm()
        composeRule.onNodeWithContentDescription(context.getString(R.string.relation_browse)).performClick()
        composeRule.waitUntil { !viewModel.isBrowsing.value }
        composeRule.waitForIdle()

        assertTrue(dialogShows(context.getString(R.string.relation_remote_browse_failed)))
        assertTrue(!dialogShows(context.getString(R.string.sync_error_host_key_mismatch)))
    }

    @Test
    fun discardDialogCancelKeepsFormAndConfirmNavigatesOnce() {
        var navigations = 0
        val viewModel = showRelationForm { navigations++ }
        composeRule.runOnIdle { viewModel.setName("edited") }
        composeRule.onNodeWithContentDescription(context.getString(R.string.common_back)).performClick()
        composeRule.onNodeWithText(context.getString(R.string.relation_discard_cancel)).performClick()
        composeRule.runOnIdle {
            assertEquals("edited", viewModel.name.value)
            assertEquals(0, navigations)
        }
        composeRule.onNodeWithContentDescription(context.getString(R.string.common_back)).performClick()
        composeRule.onNodeWithText(context.getString(R.string.relation_discard_confirm)).performClick()
        composeRule.runOnIdle {
            assertEquals(1, navigations)
            coVerify(exactly = 0) { syncRelationRepository.save(any()) }
        }
    }

    @Test
    fun sourceSelectorDisablesMenuAnchorWhileSaving() {
        val dropdownRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.DropdownList)
        val noRole = SemanticsMatcher.keyNotDefined(SemanticsProperties.Role)
        val conflictGate = CompletableDeferred<Unit>()
        coEvery { syncRelationRepository.checkBasePathConflict(any(), any()) } coAnswers {
            conflictGate.await()
            emptyList()
        }
        val viewModel = showRelationForm()
        composeRule.onNodeWithText(source.name)
            .assertIsEnabled()
            .assert(dropdownRole)

        composeRule.runOnIdle {
            viewModel.setName("rel")
            viewModel.setLocalBasePath("base")
            viewModel.save()
        }
        composeRule.waitUntil { viewModel.isSaving.value }
        composeRule.waitForIdle()
        try {
            composeRule.onNodeWithText(source.name)
                .assertIsNotEnabled()
                .assert(noRole)
            composeRule.onNodeWithText(source.name).performClick()
            composeRule.onNodeWithText("${source.name} (${source.protocol.name})").assertDoesNotExist()
        } finally {
            conflictGate.complete(Unit)
            composeRule.waitUntil { !viewModel.isSaving.value }
        }
        composeRule.onNodeWithText(source.name)
            .assertIsEnabled()
            .assert(dropdownRole)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun <T> CompletableDeferred<T>.lateResult(): T = suspendCoroutine { continuation ->
        invokeOnCompletion { failure ->
            if (failure == null) continuation.resume(getCompleted())
            else continuation.resumeWithException(failure)
        }
    }

    private fun browseJobOf(viewModel: SyncRelationEditViewModel): Job? =
        SyncRelationEditViewModel::class.java.getDeclaredField("browseJob")
            .apply { isAccessible = true }
            .get(viewModel) as Job?

    @Test
    fun browseDialogCancelWhileBrowsingCancelsJobAndDropsLateResult() {
        val connectGate = CompletableDeferred<Unit>()
        coEvery { client.connect(any(), any()) } coAnswers { connectGate.lateResult() }
        coEvery { client.listDirectories(any()) } returns listOf(RemoteFile("/player/late", "late", true))
        val viewModel = showRelationForm()
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.onNodeWithContentDescription(context.getString(R.string.relation_browse)).performClick()
            composeRule.mainClock.advanceTimeByFrame()
            assertTrue(viewModel.isBrowsing.value)

            composeRule.onNodeWithText(context.getString(R.string.common_cancel)).performClick()
            composeRule.mainClock.autoAdvance = true
            composeRule.waitForIdle()

            composeRule.onNode(isDialog()).assertDoesNotExist()
            assertTrue(browseJobOf(viewModel)?.isCancelled == true)
            assertFalse(viewModel.isBrowsing.value)

            connectGate.complete(Unit)
            composeRule.waitForIdle()

            composeRule.onNode(isDialog()).assertDoesNotExist()
            composeRule.runOnIdle {
                assertFalse(viewModel.isBrowsing.value)
                assertTrue(viewModel.remoteDirectories.value.isEmpty())
                assertNull(viewModel.browseError.value)
            }
        } finally {
            connectGate.complete(Unit)
            composeRule.mainClock.autoAdvance = true
        }
    }

}
