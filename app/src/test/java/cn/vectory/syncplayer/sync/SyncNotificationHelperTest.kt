package cn.vectory.syncplayer.sync

import android.app.Notification
import android.app.NotificationManager
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.data.model.ActiveDownload
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.data.model.SyncProgress
import cn.vectory.syncplayer.di.SyncModule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class SyncNotificationHelperTest {
    @Test
    fun allSyncNotificationStatesExcludeIdentifiersAndNavigateByRelationId() {
        val context = RuntimeEnvironment.getApplication()
        val manager = shadowOf(context.getSystemService(NotificationManager::class.java))
        val contentIntentFactory = SyncModule.provideSyncContentIntentFactory()
        val progress = SyncProgress(
            completedFiles = 1,
            failedFiles = 1,
            totalFiles = 3,
            transferredBytes = 500,
            totalBytes = 1_000,
            currentFileName = "private-subfolder/private-filename.mp4",
            activeDownloads = listOf(ActiveDownload("private-active.mp4")),
            relationId = 42,
            relationName = "private-relation",
            localBasePath = "private-base-path",
        )
        val secrets = listOf(
            "private-subfolder", "private-filename.mp4", progress.activeDownloads.single().fileName,
            progress.relationName, progress.localBasePath,
        )
        SyncNotificationHelper.createNotificationChannel(context)

        for (phase in listOf(
            SyncPhase.SCANNING, SyncPhase.DOWNLOADING, SyncPhase.DELETING, SyncPhase.COMPLETED,
            SyncPhase.PARTIAL_FAILED, SyncPhase.FAILED, SyncPhase.CANCELLED,
        )) {
            val running = phase in setOf(SyncPhase.SCANNING, SyncPhase.DOWNLOADING, SyncPhase.DELETING)
            SyncNotificationHelper.updateNotification(
                context, progress.copy(phase = phase).forNotification(),
                contentIntentFactory.forRelation(context, progress.relationId),
            )
            val notification = checkNotNull(manager.getNotification(
                if (running) SyncNotificationHelper.NOTIFICATION_ID else SyncNotificationHelper.COMPLETE_NOTIFICATION_ID
            ))
            for (key in listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT)) {
                val text = checkNotNull(notification.extras.getCharSequence(key))
                assertFalse(secrets.any { it in text })
            }
            val intent = shadowOf(notification.contentIntent).savedIntent
            assertEquals(setOf("navigateTo", "notification_relation_id"), intent.extras?.keySet())
            assertEquals(progress.relationId, intent.getLongExtra("notification_relation_id", 0))
        }
    }
}
