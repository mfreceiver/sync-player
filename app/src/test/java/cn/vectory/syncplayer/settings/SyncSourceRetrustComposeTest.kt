package cn.vectory.syncplayer.settings

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.model.SyncProtocol
import cn.vectory.syncplayer.data.model.SyncSource
import cn.vectory.syncplayer.data.repository.HostFingerprint
import cn.vectory.syncplayer.data.repository.HostFingerprintForgetResult
import cn.vectory.syncplayer.data.repository.SyncSourceRepository
import cn.vectory.syncplayer.sync.RemoteFileClientFactory
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class SyncSourceRetrustComposeTest {
    @get:Rule val composeRule = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val repository = mockk<SyncSourceRepository>(relaxed = true)
    private val factory = mockk<RemoteFileClientFactory>(relaxed = true)

    @After fun tearDown() = unmockkAll()

    @Test
    fun cancelAndChangedRecordRequireAnotherConfirmation() {
        val a = HostFingerprint("host", 22, "ssh-ed25519", "fingerprint-a", 1L)
        val b = a.copy(sha256Fingerprint = "fingerprint-b", acceptedAtEpochMs = 2L)
        val current = MutableStateFlow<HostFingerprint?>(a)
        coEvery { repository.getById(7L) } returns
            SyncSource(7L, "nas", SyncProtocol.SFTP, "host", 22, "user", "password")
        every { repository.observeHostFingerprint("host", 22) } returns current
        coEvery { repository.forgetHostFingerprint(a) } coAnswers {
            current.value = b
            HostFingerprintForgetResult.REPLACED
        }
        coEvery { repository.forgetHostFingerprint(b) } coAnswers {
            current.value = null
            HostFingerprintForgetResult.CLEARED
        }
        val viewModel = SyncSourceEditViewModel(repository, factory, SavedStateHandle(mapOf("sourceId" to 7L)))
        composeRule.setContent {
            MaterialTheme {
                SyncSourceEditScreen(onNavigateBack = {}, onNavigateToSourceList = {}, viewModel = viewModel)
            }
        }
        composeRule.waitUntil { viewModel.hostFingerprint.value == a }
        composeRule.onNodeWithText(context.getString(R.string.source_retrust_action)).performClick()
        composeRule.onNodeWithText(context.getString(R.string.common_cancel)).performClick()
        composeRule.runOnIdle {
            coVerify(exactly = 0) { repository.forgetHostFingerprint(any()) }
            assertEquals(a, current.value)
        }
        composeRule.onNodeWithText(context.getString(R.string.source_retrust_action)).performClick()
        composeRule.onNodeWithText(context.getString(R.string.source_retrust_confirm)).performClick()
        composeRule.waitUntil { viewModel.retrustResult.value == HostKeyRetrustResult.Changed }
        composeRule.onNodeWithText(context.getString(R.string.source_retrust_changed)).assertExists()
        composeRule.runOnIdle {
            coVerify(exactly = 1) { repository.forgetHostFingerprint(a) }
            assertEquals(b, current.value)
        }
        composeRule.onNodeWithText(context.getString(R.string.source_retrust_action)).performClick()
        composeRule.onNodeWithText(context.getString(R.string.source_retrust_confirm)).performClick()
        composeRule.waitUntil { viewModel.retrustResult.value == HostKeyRetrustResult.Cleared }
        composeRule.onNodeWithText(context.getString(R.string.source_retrust_changed)).assertDoesNotExist()
        composeRule.runOnIdle { coVerify(exactly = 1) { repository.forgetHostFingerprint(b) } }
    }

    @Test
    fun alreadyRemovedRecordHidesCardWithoutReconfirmPrompt() {
        val a = HostFingerprint("host", 22, "ssh-ed25519", "fingerprint-a", 1L)
        val current = MutableStateFlow<HostFingerprint?>(a)
        coEvery { repository.getById(7L) } returns
            SyncSource(7L, "nas", SyncProtocol.SFTP, "host", 22, "user", "password")
        every { repository.observeHostFingerprint("host", 22) } returns current
        coEvery { repository.forgetHostFingerprint(a) } coAnswers {
            current.value = null
            HostFingerprintForgetResult.ALREADY_REMOVED
        }
        val viewModel = SyncSourceEditViewModel(repository, factory, SavedStateHandle(mapOf("sourceId" to 7L)))
        composeRule.setContent {
            MaterialTheme {
                SyncSourceEditScreen(onNavigateBack = {}, onNavigateToSourceList = {}, viewModel = viewModel)
            }
        }
        composeRule.waitUntil { viewModel.hostFingerprint.value == a }
        composeRule.onNodeWithText(context.getString(R.string.source_retrust_action)).performClick()
        composeRule.onNodeWithText(context.getString(R.string.source_retrust_confirm)).performClick()
        composeRule.waitUntil { viewModel.retrustResult.value == HostKeyRetrustResult.AlreadyRemoved }
        composeRule.waitForIdle()

        composeRule.onNodeWithText(context.getString(R.string.source_retrust_action)).assertDoesNotExist()
        composeRule.onNodeWithText(context.getString(R.string.source_retrust_changed)).assertDoesNotExist()
        composeRule.runOnIdle { coVerify(exactly = 1) { repository.forgetHostFingerprint(a) } }
    }

    @Test
    fun switchingProtocolToSmbAndRemovingReplacementClearReconfirmPrompt() {
        val a = HostFingerprint("host", 22, "ssh-ed25519", "fingerprint-a", 1L)
        val b = a.copy(sha256Fingerprint = "fingerprint-b", acceptedAtEpochMs = 2L)
        val current = MutableStateFlow<HostFingerprint?>(a)
        coEvery { repository.getById(7L) } returns
            SyncSource(7L, "nas", SyncProtocol.SFTP, "host", 22, "user", "password")
        every { repository.observeHostFingerprint("host", 22) } returns current
        coEvery { repository.forgetHostFingerprint(a) } coAnswers {
            current.value = b
            HostFingerprintForgetResult.REPLACED
        }
        val viewModel = SyncSourceEditViewModel(repository, factory, SavedStateHandle(mapOf("sourceId" to 7L)))
        composeRule.setContent {
            MaterialTheme {
                SyncSourceEditScreen(onNavigateBack = {}, onNavigateToSourceList = {}, viewModel = viewModel)
            }
        }
        composeRule.waitUntil { viewModel.hostFingerprint.value == a }
        composeRule.onNodeWithText(context.getString(R.string.source_retrust_action)).performClick()
        composeRule.onNodeWithText(context.getString(R.string.source_retrust_confirm)).performClick()
        composeRule.waitUntil { viewModel.retrustResult.value == HostKeyRetrustResult.Changed }
        composeRule.onNodeWithText(context.getString(R.string.source_retrust_changed)).assertExists()

        // If replacement disappears while staying on the same endpoint, prompt disappears too.
        composeRule.runOnIdle { current.value = null }
        composeRule.waitUntil { viewModel.hostFingerprint.value == null }
        composeRule.onNodeWithText(context.getString(R.string.source_retrust_changed)).assertDoesNotExist()

        // Re-establish replacement and switch protocol to SMB -> clears retrustResult and prompt.
        composeRule.runOnIdle { current.value = a }
        composeRule.waitUntil { viewModel.hostFingerprint.value == a }
        composeRule.onNodeWithText(context.getString(R.string.source_retrust_action)).performClick()
        composeRule.onNodeWithText(context.getString(R.string.source_retrust_confirm)).performClick()
        composeRule.waitUntil { viewModel.retrustResult.value == HostKeyRetrustResult.Changed }
        composeRule.onNodeWithText(context.getString(R.string.source_retrust_changed)).assertExists()

        composeRule.onNodeWithText("SMB").performScrollTo().assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.runOnIdle { assertNull(viewModel.retrustResult.value) }
        composeRule.onNodeWithText(context.getString(R.string.source_retrust_changed)).assertDoesNotExist()
    }
}
