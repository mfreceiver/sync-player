package cn.vectory.syncplayer.browser

import android.content.Context
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The onboarding card stays usable in landscape or with a large font. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class FirstRunOnboardingCardTest {
    @get:Rule val composeRule = createComposeRule()
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun show(viewportHeight: Int, fontScale: Float, onPreview: (Long) -> Unit = {}) {
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                MaterialTheme {
                    FirstRunOnboardingCard(
                        FirstRunState.NEEDS_SYNC, 3L,
                        onNavigateToCreateSource = {},
                        onNavigateToCreateRelation = {},
                        onNavigateToSyncPreview = onPreview,
                        onDismiss = {},
                        modifier = Modifier.fillMaxWidth().height(viewportHeight.dp),
                    )
                }
            }
        }
    }

    @Test fun shortViewportScrollsToTheActions() {
        var previewed: Long? = null
        show(viewportHeight = 180, fontScale = 2f, onPreview = { previewed = it })

        composeRule.onNode(hasScrollAction()).assertExists()
        val cta = composeRule.onNodeWithText(context.getString(R.string.onboarding_action_sync_now))
        cta.performScrollTo().assertIsDisplayed()
        cta.performClick()

        composeRule.runOnIdle { assertEquals(3L, previewed) }
    }

    @Test fun roomyViewportShowsTheActionsWithoutScrolling() {
        var previewed: Long? = null
        show(viewportHeight = 600, fontScale = 1f, onPreview = { previewed = it })

        composeRule.onNodeWithText(context.getString(R.string.onboarding_action_sync_now))
            .assertIsDisplayed()
            .performClick()
        composeRule.runOnIdle { assertEquals(3L, previewed) }
    }
}
