package cn.vectory.syncplayer.ui.theme

import android.content.Context
import androidx.core.content.edit
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf

@Stable
class GlassSettings(context: Context) {
    private val preferences = context.getSharedPreferences("appearance", Context.MODE_PRIVATE)
    private var reduced by mutableStateOf(preferences.getBoolean("reduceTransparency", false))
    var reduceTransparency: Boolean
        get() = reduced
        set(value) {
            reduced = value
            preferences.edit { putBoolean("reduceTransparency", value) }
        }
}

val LocalGlassSettings = staticCompositionLocalOf<GlassSettings?> { null }
