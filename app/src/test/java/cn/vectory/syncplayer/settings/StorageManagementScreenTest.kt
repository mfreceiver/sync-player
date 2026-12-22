package cn.vectory.syncplayer.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.sync.SyncVolumeInfo
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class StorageManagementScreenTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun cardsRenderEachVolumeCapacityAndUnknownWhenListingFails() {
        val state = MutableStateFlow(
            StorageState(volumes = listOf(
                SyncVolumeInfo("internal", false, true, usableBytes = 200, totalBytes = 1000),
                SyncVolumeInfo("external:test", true, true, usableBytes = 50, totalBytes = 500),
                SyncVolumeInfo("external:offline", true, false),
            ))
        )
        val vm = mockk<StorageManagementViewModel>(relaxed = true)
        every { vm.state } returns state
        composeRule.setContent { MaterialTheme { StorageManagementScreen(vm) {} } }

        fun progress(value: Float) = SemanticsMatcher.expectValue(
            SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo(value, 0f..1f)
        )
        composeRule.onAllNodes(progress(0.8f)).assertCountEquals(1)
        composeRule.onAllNodes(progress(0.9f)).assertCountEquals(1)
        composeRule.onNodeWithTag("storage_volume_list_unavailable").assertDoesNotExist()

        composeRule.runOnIdle { state.value = StorageState(volumeListUnavailable = true) }
        composeRule.onNodeWithTag("storage_volume_list_unavailable").assertExists()
        composeRule.onAllNodes(progress(0.8f)).assertCountEquals(0)
        composeRule.onAllNodes(progress(0.9f)).assertCountEquals(0)
    }
}
