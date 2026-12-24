package cn.vectory.syncplayer.ui.glass

import cn.vectory.syncplayer.ui.theme.GlassSettings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GlassSettingsTest {
    @Test
    fun transparencyPreferencePersistsAcrossInstances() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("appearance", Context.MODE_PRIVATE).edit().clear().commit()
        val settings = GlassSettings(context)
        assertFalse(settings.reduceTransparency)
        settings.reduceTransparency = true
        assertTrue(GlassSettings(context).reduceTransparency)
        settings.reduceTransparency = false
        assertFalse(GlassSettings(context).reduceTransparency)
    }
}
