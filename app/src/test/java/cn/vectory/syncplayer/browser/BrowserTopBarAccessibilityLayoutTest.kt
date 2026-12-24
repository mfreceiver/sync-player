package cn.vectory.syncplayer.browser

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import android.content.Context
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.ui.glass.GlassScaffold
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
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
class BrowserTopBarAccessibilityLayoutTest {
    @get:Rule val compose = createComposeRule()

    @Test fun scaffold320KeepsTitleAndSeparateTargets() = checkWidth(320)

    @Test fun scaffold280KeepsTitleAndSeparateTargets() = checkWidth(280)

    @Test
    @Config(qualifiers = "w411dp-h800dp-mdpi")
    fun home411KeepsActionsOnTitleRow() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(411.dp)) {
                    GlassScaffold(topBar = {
                        BrowserTopBar("", null, false, {}, {}, {}, {}, {}, {}, {})
                    }) { }
                }
            }
        }
        val navigation = compose.onNode(
            hasContentDescription(context.getString(R.string.browser_settings)) and hasClickAction(),
        ).fetchSemanticsNode().touchBoundsInRoot
        listOf(R.string.browser_search, R.string.browser_sort_filter).forEach {
            val action = compose.onNode(hasContentDescription(context.getString(it)) and hasClickAction())
                .fetchSemanticsNode().touchBoundsInRoot
            assertTrue(
                "action must share navigation row",
                action.top < navigation.bottom && action.bottom > navigation.top,
            )
        }
    }

    private fun checkWidth(width: Int) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var titleClicks = 0
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                MaterialTheme {
                    Box(Modifier.width(width.dp)) {
                        GlassScaffold(topBar = {
                            BrowserTopBar("Parent/Folder with a long title", 1, true, {}, {},
                                { titleClicks++ }, {}, {}, {}, {})
                        }) { }
                    }
                }
            }
        }
        compose.onNode(hasText("Parent")).assertDoesNotExist()
        compose.onNode(hasContentDescription(context.getString(R.string.browser_select_files))).assertDoesNotExist()
        val title = compose.onAllNodes(hasText("Folder with a long title") and hasClickAction())[0]
        val titleBounds = title.fetchSemanticsNode().boundsInRoot
        val min = with(compose.density) { 48.dp.toPx() }
        assertTrue("title width ${titleBounds.width}", titleBounds.width >= min)
        val targets = listOf(R.string.browser_root_dir, R.string.browser_sync,
            R.string.browser_search, R.string.browser_sort_filter).map {
            compose.onNode(hasContentDescription(context.getString(it)) and hasClickAction())
                .fetchSemanticsNode().touchBoundsInRoot
        }
        targets.forEach { assertTrue("single row", it.top == targets.first().top) }
        targets.forEach { assertTrue("target $it", it.width >= min && it.height >= min) }
        (targets + titleBounds).forEachIndexed { i, a ->
            (targets + titleBounds).drop(i + 1).forEach { b ->
                assertTrue(
                    "overlap $a $b",
                    a.right <= b.left || b.right <= a.left || a.bottom <= b.top || b.bottom <= a.top,
                )
            }
        }
        title.performClick()
        assertEquals(1, titleClicks)
    }
}
