package cn.vectory.syncplayer.sync

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.model.ActiveDownload
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.data.model.SyncProgress
import cn.vectory.syncplayer.ui.glass.GlassScaffold
import cn.vectory.syncplayer.ui.theme.SyncPlayerTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SyncDashboardTest {
    @get:Rule val rule = createComposeRule()

    @Test fun lastDownloadClearsFloatingStopButton() {
        var stops = 0
        val files = List(12) {
            ActiveDownload("Video ${it + 1}.mp4", (it + 1) / 15f, (it + 1) * 10000000L, 150000000)
        }
        val progress = MutableStateFlow(
            SyncProgress(
                phase = SyncPhase.DOWNLOADING, totalFiles = 64, completedFiles = 23,
                transferredBytes = 4200000000, totalBytes = 10000000000,
                speedBytesPerSec = 12600000, downloadStartTimeMs = System.currentTimeMillis() - 330000,
                activeDownloads = files,
            )
        )
        rule.setContent {
            SyncPlayerTheme(dynamicColor = false) {
                GlassScaffold(
                    topBar = { Text(stringResource(R.string.sync_preview_title), Modifier.padding(20.dp)) },
                    bottomBar = { SyncPreviewActions(SyncPreviewState.Running(1), {}, {}, { stops++ }, {}) },
                ) { RunningContent(progress, it) }
            }
        }
        val stop = rule.onNode(hasClickAction()).assertIsDisplayed()
        val before = stop.fetchSemanticsNode().boundsInRoot
        val last = rule.onNodeWithText(files.last().fileName).performScrollTo().assertIsDisplayed()
        rule.onNode(hasScrollAction()).performTouchInput { swipeUp() }
        rule.waitForIdle()
        assertTrue(last.fetchSemanticsNode().boundsInRoot.bottom <= before.top)
        assertEquals(before, stop.fetchSemanticsNode().boundsInRoot)
        stop.performClick()
        assertEquals(1, stops)
    }
}
