package cn.vectory.syncplayer.browser

import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import cn.vectory.syncplayer.NoOpTestApp
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class FileBatchFeedbackTest {
    @get:Rule val composeRule = createComposeRule()

    @Test fun previousFailureIsVisibleWithoutMutatingNewSelection() {
        val vm = mockk<FileBatchViewModel>(relaxed = true)
        val result = FileBatchOutcome(setOf(1L), setOf(2L))
        every { vm.state } returns MutableStateFlow(FileBatchState(outcome = result, owner = Any()))
        var changes = 0
        composeRule.setContent {
            FileBatchBar(
                setOf(1L), listOf(1L), emptyList(), { changes++ }, vm,
                snackbarHostState = androidx.compose.material3.SnackbarHostState(),
            )
        }
        composeRule.onNode(isDialog()).assertExists()
        assertEquals(0, changes)
    }
}
