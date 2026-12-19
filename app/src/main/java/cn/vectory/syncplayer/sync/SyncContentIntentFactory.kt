package cn.vectory.syncplayer.sync

import android.app.PendingIntent
import android.content.Context

/** Action of the launch intent behind a sync notification. */
const val ACTION_NAVIGATE_SYNC = "cn.vectory.syncplayer.NAVIGATE_SYNC"

/** Relation id extra of the launch intent; read by the activity that handles the navigation. */
const val EXTRA_SYNC_RELATION_ID = "notification_relation_id"

/**
 * Builds the content PendingIntent a sync notification opens. The sync layer only names the contract — the
 * activity to launch and the navigation extras are decided by the binding in `di/SyncModule.kt`.
 */
fun interface SyncContentIntentFactory {
    fun forRelation(context: Context, relationId: Long): PendingIntent
}
