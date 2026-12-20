package cn.vectory.syncplayer.sync

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.data.model.SyncProgress
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Locale
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 进度订阅位于 [RunningContent] 内部：向传入的 StateFlow 发新值，渲染出的百分比必须跟着变。
 * 断言的是由进度数值算出的百分比文本，不是用户文案。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class SyncRunningContentComposeTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun runningContentRendersProgressValuesEmittedByTheFlow() {
        val progress = MutableStateFlow(
            SyncProgress(
                phase = SyncPhase.DOWNLOADING,
                totalFiles = 4, completedFiles = 1, totalBytes = 1_000L, transferredBytes = 250L,
            )
        )

        composeRule.setContent {
            MaterialTheme {
                RunningContent(
                    progress = progress,
                    paddingValues = PaddingValues(0.dp)
                )
            }
        }
        composeRule.onNodeWithText(percent(transferred = 250L, total = 1_000L)).assertIsDisplayed()

        composeRule.runOnIdle {
            progress.value = progress.value.copy(completedFiles = 3, transferredBytes = 800L)
        }
        composeRule.onNodeWithText(percent(transferred = 250L, total = 1_000L)).assertDoesNotExist()
        composeRule.onNodeWithText(percent(transferred = 800L, total = 1_000L)).assertIsDisplayed()
    }

    @Test
    fun runningContentOutsideTheDownloadPhaseDoesNotRenderProgressNumbers() {
        // 合并运行先删后传：删除阶段没有可信的文件/字节进度，不渲染百分比。
        val progress = MutableStateFlow(
            SyncProgress(
                phase = SyncPhase.DELETING,
                totalFiles = 4, completedFiles = 1, totalBytes = 1_000L, transferredBytes = 250L,
            )
        )

        composeRule.setContent {
            MaterialTheme {
                RunningContent(
                    progress = progress,
                    paddingValues = PaddingValues(0.dp)
                )
            }
        }
        composeRule.onNodeWithText(percent(transferred = 250L, total = 1_000L)).assertDoesNotExist()
    }

    @Test
    fun runningContentSwitchesToProgressNumbersOnceTheDownloadPhaseStarts() {
        val progress = MutableStateFlow(SyncProgress(phase = SyncPhase.DELETING))

        composeRule.setContent {
            MaterialTheme {
                RunningContent(
                    progress = progress,
                    paddingValues = PaddingValues(0.dp)
                )
            }
        }
        composeRule.onNodeWithText(percent(transferred = 250L, total = 1_000L)).assertDoesNotExist()

        composeRule.runOnIdle {
            progress.value = SyncProgress(
                phase = SyncPhase.DOWNLOADING, totalFiles = 4, completedFiles = 1,
                totalBytes = 1_000L, transferredBytes = 250L,
            )
        }
        composeRule.onNodeWithText(percent(transferred = 250L, total = 1_000L)).assertIsDisplayed()
    }

    /** 与生产代码同一算式（同为默认 locale），避免把用户文案或 locale 写死进断言。 */
    private fun percent(transferred: Long, total: Long): String =
        String.format(Locale.getDefault(), "%.0f%%", transferred.toDouble() / total * 100)
}
