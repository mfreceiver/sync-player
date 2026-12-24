package cn.vectory.syncplayer.ui.util

import android.content.Intent

interface MediaShareBuilder {
    suspend fun buildShareIntent(videoItemId: Long): Intent?
}
