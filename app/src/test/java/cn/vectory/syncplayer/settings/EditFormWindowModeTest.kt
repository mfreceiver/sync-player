package cn.vectory.syncplayer.settings

import android.content.ComponentName
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import cn.vectory.syncplayer.MainActivity
import cn.vectory.syncplayer.NoOpTestApp
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = NoOpTestApp::class)
class EditFormWindowModeTest {
    @Test
    @Suppress("DEPRECATION")
    fun activityUsesResizeForEdgeToEdgeImeInsets() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val info = context.packageManager.getActivityInfo(ComponentName(context, MainActivity::class.java), 0)
        assertEquals(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
            info.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST,
        )
    }
}
