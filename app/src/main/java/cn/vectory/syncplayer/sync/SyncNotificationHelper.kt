package cn.vectory.syncplayer.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import androidx.core.app.NotificationCompat
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.data.model.SyncProgress
import cn.vectory.syncplayer.ui.util.formatDuration
import cn.vectory.syncplayer.ui.util.formatFileSize

internal data class SyncNotificationProgress(
    val phase: SyncPhase,
    val completedFiles: Int,
    val failedFiles: Int,
    val totalFiles: Int,
    val activeDownloads: Int,
    val percent: Int,
    val etaSeconds: Long,
    val transferredBytes: Long,
)

internal fun SyncProgress.forNotification() = SyncNotificationProgress(
    phase, completedFiles, failedFiles, totalFiles, activeDownloads.size,
    downloadPercent, etaSeconds, transferredBytes,
)

/**
 * 同步通知的构建与更新。内容 PendingIntent 由调用方传入（[SyncService] 经 di 绑定的
 * [SyncContentIntentFactory] 取得）：本文件决定文案、通知 id 与渠道，不认识任何 Activity。
 */
object SyncNotificationHelper {

    private const val CHANNEL_ID = "sync_channel"
    const val NOTIFICATION_ID = 1001
    const val COMPLETE_NOTIFICATION_ID = 1002

    fun createNotificationChannel(context: Context) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.sync_notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.sync_notif_channel_desc)
            setShowBadge(false)
        }
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
    }

    internal fun createOngoingNotification(
        context: Context,
        progress: SyncNotificationProgress,
        contentIntent: PendingIntent,
    ): Notification {
        val title = when (progress.phase) {
            SyncPhase.SCANNING -> context.getString(R.string.sync_notif_private_scanning)
            SyncPhase.DOWNLOADING -> context.getString(R.string.sync_notif_private_downloading, progress.percent)
            SyncPhase.DELETING -> context.getString(R.string.sync_notif_private_deleting)
            else -> context.getString(R.string.sync_notif_private_syncing)
        }

        val content = buildString {
            if (progress.activeDownloads > 1) {
                append(context.getString(R.string.sync_notif_downloading_n, progress.activeDownloads))
                append("  ")
            }
            append(context.getString(R.string.sync_notif_progress, progress.completedFiles, progress.totalFiles))
            if (progress.etaSeconds >= 0) {
                val duration = formatDuration(progress.etaSeconds.coerceAtMost(Long.MAX_VALUE / 1000) * 1000)
                append(context.getString(R.string.sync_notif_eta, duration))
            }
        }

        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(true)
            .setProgress(100, progress.percent, false)
            .setContentIntent(contentIntent)
            .build()
    }

    private fun createCompleteNotification(
        context: Context,
        progress: SyncNotificationProgress,
        contentIntent: PendingIntent,
    ): Notification {
        val content = buildString {
            append(context.getString(R.string.sync_notif_complete_files, progress.completedFiles))
            if (progress.transferredBytes > 0) {
                append("  ${formatFileSize(progress.transferredBytes)}")
            }
        }

        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setContentTitle(context.getString(R.string.sync_notif_private_complete))
            .setContentText(content)
            .setAutoCancel(true)
            .setOngoing(false)
            .setContentIntent(contentIntent)
            .build()
    }

    internal fun updateNotification(
        context: Context,
        progress: SyncNotificationProgress,
        contentIntent: PendingIntent,
    ) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        when (progress.phase) {
            SyncPhase.COMPLETED -> {
                manager.notify(COMPLETE_NOTIFICATION_ID, createCompleteNotification(context, progress, contentIntent))
                manager.cancel(NOTIFICATION_ID)
            }
            SyncPhase.PARTIAL_FAILED, SyncPhase.FAILED, SyncPhase.CANCELLED -> {
                manager.notify(COMPLETE_NOTIFICATION_ID, createFailureNotification(context, progress, contentIntent))
                manager.cancel(NOTIFICATION_ID)
            }
            else -> manager.notify(NOTIFICATION_ID, createOngoingNotification(context, progress, contentIntent))
        }
    }

    private fun createFailureNotification(
        context: Context,
        progress: SyncNotificationProgress,
        contentIntent: PendingIntent,
    ): Notification {
        val title = when (progress.phase) {
            SyncPhase.PARTIAL_FAILED -> R.string.sync_notif_private_partial
            SyncPhase.CANCELLED -> R.string.sync_notif_private_cancelled
            else -> R.string.sync_notif_private_failed
        }
        val content = if (progress.phase == SyncPhase.PARTIAL_FAILED) {
            context.getString(
                R.string.sync_notif_partial_content,
                progress.completedFiles, progress.failedFiles, progress.totalFiles
            )
        } else {
            context.getString(R.string.sync_notif_summary_content, progress.completedFiles, progress.totalFiles)
        }

        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(context.getString(title))
            .setContentText(content)
            .setAutoCancel(true)
            .setOngoing(false)
            .setContentIntent(contentIntent)
            .build()
    }
}
