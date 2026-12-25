package cn.vectory.syncplayer.settings

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.R
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class SettingsInteractionTest {
    @get:Rule val compose = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun rebuildOnlyRunsOnConfirmation() {
        val vm = mockk<MetadataRebuildViewModel>(relaxed = true)
        val result = DiscoveryResult(listOf(mockk()), emptyList())
        every { vm.discoveryResult } returns MutableStateFlow(result)
        every { vm.isDiscovering } returns MutableStateFlow(false)
        every { vm.isRebuilding } returns MutableStateFlow(false)
        every { vm.isComplete } returns MutableStateFlow(false)
        every { vm.error } returns MutableStateFlow(null)
        every { vm.completedCount } returns MutableStateFlow(0)
        every { vm.totalCount } returns MutableStateFlow(0)
        every { vm.currentFile } returns MutableStateFlow(null)
        every { vm.cleanupSummary } returns MutableStateFlow(null)
        compose.setContent { MaterialTheme { MetadataRebuildScreen({}, vm) } }
        val process = context.getString(R.string.metadata_process)
        compose.onNodeWithText(process).performClick()
        compose.onNode(hasText(context.getString(R.string.common_cancel)) and hasAnyAncestor(isDialog())).performClick()
        verify(exactly = 0) { vm.startRebuild() }
        compose.onNodeWithText(process).performClick()
        compose.onNode(hasText(process) and hasAnyAncestor(isDialog())).performClick()
        verify(exactly = 1) { vm.startRebuild() }
    }

    @Test
    fun nextSkipsProtocolChipsAndDoneClearsFocus() {
        val vm = SyncSourceEditViewModel(mockk(relaxed = true), mockk(relaxed = true), SavedStateHandle())
        compose.setContent { MaterialTheme { SyncSourceEditScreen({}, {}, vm) } }
        val fields = compose.onAllNodes(hasSetTextAction())
        fields[0].performClick()
        for (index in 0..3) {
            fields[index].performImeAction()
            fields[index + 1].assertIsFocused()
        }
        fields[4].performImeAction()
        fields[4].assertIsNotFocused()
    }
}
