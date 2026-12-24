package cn.vectory.syncplayer.sync

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import cn.vectory.syncplayer.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import cn.vectory.syncplayer.NoOpTestApp

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class, qualifiers = "w320dp-h800dp-mdpi")
class SyncPreviewActionsLayoutTest {
    @get:Rule val compose = createComposeRule()

    @Test fun readyActionsFitAt320() = checkWidth(320)

    @Test fun readyActionsFitAt280() = checkWidth(280)

    private fun checkWidth(width: Int) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var scans = 0
        var executions = 0
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                MaterialTheme {
                    Box(Modifier.width(width.dp)) {
                        SyncPreviewActions(SyncPreviewState.Ready(42, PlanSummary(1, 10, 2, 20, permanentCount = 1)),
                            {}, { scans++ }, {}, { executions++ })
                    }
                }
            }
        }
        val scan = compose.onNode(hasText(context.getString(R.string.sync_preview_rescan)) and hasClickAction())
        val execute = compose.onNode(
            hasText(context.getString(R.string.sync_preview_confirm_all)) and hasClickAction()
        )
        val a = scan.fetchSemanticsNode().boundsInRoot
        val b = execute.fetchSemanticsNode().boundsInRoot
        val min = with(compose.density) { 48.dp.toPx() }
        val max = with(compose.density) { width.dp.toPx() }
        listOf(a, b).forEach {
            assertTrue("action bounds $it", it.width >= min && it.height >= min && it.left >= 0 && it.right <= max)
        }
        assertTrue("overlap $a $b", a.right <= b.left || b.right <= a.left || a.bottom <= b.top || b.bottom <= a.top)
        listOf(R.string.sync_preview_rescan, R.string.sync_preview_confirm_all).forEach { id ->
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNode(hasText(context.getString(id)), useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertTrue("text clipped: $id", layouts.isNotEmpty() && layouts.all { layout ->
                !layout.didOverflowHeight && (0 until layout.lineCount).all {
                    layout.getLineRight(it) <= layout.size.width + 1f
                }
            })
        }
        scan.performClick()
        execute.performClick()
        assertEquals(1, scans)
        assertEquals(1, executions)
    }
}
