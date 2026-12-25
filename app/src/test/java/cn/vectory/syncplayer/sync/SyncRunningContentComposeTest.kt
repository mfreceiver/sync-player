package cn.vectory.syncplayer.sync

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.data.model.ActiveDownload
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.data.model.SyncProgress
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 进度订阅位于 [RunningContent] 内部：向传入的 StateFlow 发新值，渲染出的百分比必须跟着变。
 * 断言的是由进度数值算出的百分比文本，不是用户文案。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class SyncRunningContentComposeTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun stoppingRetainsTheDashboardDuringTransitionOnly() {
        val state = androidx.compose.runtime.mutableStateOf<SyncPreviewState>(SyncPreviewState.Running(1L))
        val flow = MutableStateFlow(SyncProgress(
            phase = SyncPhase.DOWNLOADING, totalFiles = 1, totalBytes = 100, transferredBytes = 25,
        ))
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            PreviewTransition(state.value) { page ->
                RunningContent(flow, PaddingValues(), stopping = page is SyncPreviewState.Cancelling)
            }
        }
        composeRule.mainClock.advanceTimeBy(500)
        composeRule.runOnIdle { state.value = SyncPreviewState.Cancelling(1L) }
        val bars = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)
        repeat(4) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithText(percent(25, 100)).assertExists()
        assertEquals(2, composeRule.onAllNodes(bars).fetchSemanticsNodes().size)
        composeRule.mainClock.advanceTimeBy(500)
        assertEquals(
            ProgressBarRangeInfo.Indeterminate,
            composeRule.onNode(bars).fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo],
        )
        composeRule.onNodeWithText(percent(25, 100)).assertDoesNotExist()
    }

    @Test
    fun removingFirstOfTwoSameNameDownloadsKeepsSecondProgress() {
        val first = ActiveDownload("same", .9f, 90, 100, transferId = 1)
        val second = ActiveDownload("same", .1f, 10, 100, transferId = 2)
        val flow = MutableStateFlow(SyncProgress(
            phase = SyncPhase.DOWNLOADING, totalFiles = 2, activeDownloads = listOf(first, second),
        ))
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent { MaterialTheme { RunningContent(flow, PaddingValues()) } }
        composeRule.mainClock.advanceTimeBy(500)
        composeRule.runOnIdle { flow.value = flow.value.copy(activeDownloads = listOf(second)) }
        composeRule.mainClock.advanceTimeBy(64)
        composeRule.onNode(SemanticsMatcher.expectValue(
            SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo(.1f, 0f..1f)
        )).assertExists()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w360dp-h800dp-mdpi")
    fun progressStartsBelowHeaderAndCanScroll() {
        val progress = MutableStateFlow(
            SyncProgress(phase = SyncPhase.DOWNLOADING, totalFiles = 4, totalBytes = 100, transferredBytes = 25,
                activeDownloads = listOf(ActiveDownload("sample.mp4")))
        )
        composeRule.setContent {
            MaterialTheme { RunningContent(progress, PaddingValues(top = 80.dp, bottom = 72.dp)) }
        }
        val bounds = composeRule.onNodeWithText(percent(25, 100)).fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertTrue("progress bounds $bounds", bounds.top in 80f..200f)
        val first = composeRule.onNodeWithText("sample.mp4").fetchSemanticsNode().boundsInRoot
        org.junit.Assert.assertTrue("first file $first", first.top in 80f..320f)
        composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)).assertExists()
    }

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
    fun deletingPhaseRendersFileProgressWithoutByteProgress() {
        // 下载页运行的删除阶段只推进文件计数：进度卡按已完成文件数走进度条，不渲染字节百分比。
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
        val overallBar = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)
        assertEquals(
            ProgressBarRangeInfo(0.25f, 0f..1f),
            composeRule.onNode(overallBar).fetchSemanticsNode()
                .config.getOrNull(SemanticsProperties.ProgressBarRangeInfo)
        )
        composeRule.onNodeWithText(percent(transferred = 250L, total = 1_000L)).assertDoesNotExist()

        composeRule.runOnIdle {
            progress.value = progress.value.copy(completedFiles = 3)
        }
        assertEquals(
            ProgressBarRangeInfo(0.75f, 0f..1f),
            composeRule.onNode(overallBar).fetchSemanticsNode()
                .config.getOrNull(SemanticsProperties.ProgressBarRangeInfo)
        )
    }

    @Test
    fun deletingPhaseFallsBackToTheIndeterminateIndicatorWhileStopping() {
        // 停止中的删除阶段不再展示进度卡：与准备阶段一样显示不定进度，不渲染任何进度数字。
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
                    paddingValues = PaddingValues(0.dp),
                    stopping = true
                )
            }
        }
        assertEquals(
            ProgressBarRangeInfo.Indeterminate,
            composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
                .fetchSemanticsNode().config.getOrNull(SemanticsProperties.ProgressBarRangeInfo)
        )
        composeRule.onNodeWithText(percent(transferred = 250L, total = 1_000L)).assertDoesNotExist()
    }

    @Test
    fun stoppingDuringTheDownloadPhaseFallsBackToTheIndeterminateIndicator() {
        // 停止优先于阶段：下载阶段按下停止后同样显示不定进度，不再渲染停在旧值的进度卡。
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
                    paddingValues = PaddingValues(0.dp),
                    stopping = true
                )
            }
        }
        assertEquals(
            ProgressBarRangeInfo.Indeterminate,
            composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
                .fetchSemanticsNode().config.getOrNull(SemanticsProperties.ProgressBarRangeInfo)
        )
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
