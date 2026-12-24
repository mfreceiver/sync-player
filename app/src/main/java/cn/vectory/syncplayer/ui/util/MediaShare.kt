package cn.vectory.syncplayer.ui.util

import android.app.Activity
import android.content.Context
import android.content.Intent
import cn.vectory.syncplayer.R
import kotlinx.coroutines.CancellationException

fun launchMediaShare(context: Context, intent: Intent?): Boolean {
    if (intent == null) return false
    return try {
        val chooser = Intent.createChooser(intent, context.getString(R.string.context_share_file))
        if (context !is Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }
}
