package cn.vectory.syncplayer.sync

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.model.ActiveDownload
import cn.vectory.syncplayer.data.model.SyncPhase
import cn.vectory.syncplayer.data.model.SyncProgress
import cn.vectory.syncplayer.ui.glass.GlassTokens
import cn.vectory.syncplayer.ui.glass.glassSurface
import cn.vectory.syncplayer.ui.util.formatFileSize
import cn.vectory.syncplayer.ui.theme.MotionTokens
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

/** Only this subtree observes the high-frequency snapshots. */
@Composable
internal fun RunningContent(
    progress: StateFlow<SyncProgress>,
    paddingValues: PaddingValues,
    stopping: Boolean = false,
) {
    val snapshot by progress.collectAsStateWithLifecycle()
    val state = when {
        stopping -> 0
        snapshot.phase == SyncPhase.DOWNLOADING || snapshot.phase == SyncPhase.DELETING -> 1
        else -> 2
    }
    Crossfade(
        targetState = state,
        animationSpec = tween(MotionTokens.FastMs, easing = MotionTokens.StandardEasing),
        label = "sync state",
    ) { current ->
        when (current) {
            0 -> SyncWaiting(paddingValues, R.string.sync_preview_stopping)
            1 -> SyncDashboard(snapshot, paddingValues)
            else -> SyncWaiting(paddingValues, R.string.sync_preview_preparing)
        }
    }
}

@Composable
internal fun SyncWaiting(padding: PaddingValues, label: Int) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Text(stringResource(label), style = MaterialTheme.typography.headlineSmall)
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

@Composable
private fun SyncDashboard(snapshot: SyncProgress, padding: PaddingValues) {
    val downloading = snapshot.phase == SyncPhase.DOWNLOADING
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding)
            .padding(horizontal = GlassTokens.gutter, vertical = GlassTokens.gap),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        ProgressOverview(snapshot, downloading)
        if (downloading) {
            if (snapshot.activeDownloads.isNotEmpty()) {
                Text(
                    stringResource(R.string.sync_preview_downloading, snapshot.activeDownloads.size),
                    style = MaterialTheme.typography.titleMedium,
                )
                snapshot.activeDownloads.forEach { download ->
                    androidx.compose.runtime.key(download.transferId) { DownloadRow(download) }
                }
            }
        } else {
            snapshot.activeDeletes.forEach { name ->
                Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProgressOverview(snapshot: SyncProgress, downloading: Boolean) {
    val bytes = downloading && snapshot.totalBytes > 0
    val fraction = when {
        bytes -> snapshot.transferredBytes.toDouble() / snapshot.totalBytes
        snapshot.totalFiles > 0 -> snapshot.completedFiles.toDouble() / snapshot.totalFiles
        else -> 0.0
    }.coerceIn(0.0, 1.0)
    val animatedFraction by animateFloatAsState(
        targetValue = fraction.toFloat(),
        animationSpec = tween(MotionTokens.StandardMs, easing = MotionTokens.StandardEasing),
        label = "sync progress",
    )
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth()
            .glassSurface(radius = GlassTokens.cardRadius, accent = colors.primary.copy(alpha = .08f))
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(
                        if (downloading) R.string.sync_transfer_progress else R.string.sync_preview_deleting
                    ),
                    style = MaterialTheme.typography.titleSmall,
                )
                if (bytes) {
                    Text(percent(fraction), style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold, color = colors.primary)
                }
            }
            if (bytes) {
                Text(transferSize(snapshot.transferredBytes, snapshot.totalBytes),
                    style = MaterialTheme.typography.bodyMedium)
            }
        }
        LinearProgressIndicator(
            progress = { animatedFraction },
            modifier = Modifier.fillMaxWidth().height(6.dp),
            gapSize = 0.dp, drawStopIndicator = {},
        )
        SummaryLine(
            stringResource(R.string.sync_preview_completed_files, snapshot.completedFiles, snapshot.totalFiles),
            stringResource(R.string.sync_preview_remaining, snapshot.totalFiles - snapshot.completedFiles),
        )
        if (downloading) {
            SummaryLine(
                stringResource(R.string.sync_transfer_rate, formatFileSize(snapshot.speedBytesPerSec)),
                stringResource(R.string.sync_transfer_eta, snapshot.etaFormatted()),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SummaryLine(start: String, end: String) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(start, style = MaterialTheme.typography.bodyMedium)
        Text(end, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun DownloadRow(download: ActiveDownload) {
    val animatedProgress by animateFloatAsState(
        targetValue = download.progress.coerceIn(0f, 1f),
        animationSpec = tween(MotionTokens.StandardMs, easing = MotionTokens.StandardEasing),
        label = "download progress",
    )
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(download.fileName, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(percent(download.progress.toDouble()), color = MaterialTheme.colorScheme.primary)
        }
        LinearProgressIndicator(progress = { animatedProgress }, modifier = Modifier.fillMaxWidth(),
            gapSize = 0.dp, drawStopIndicator = {})
        if (download.totalBytes > 0) {
            Text(transferSize(download.transferredBytes, download.totalBytes),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun transferSize(done: Long, total: Long) =
    stringResource(R.string.sync_transfer_size, formatFileSize(done), formatFileSize(total))

private fun percent(fraction: Double) = "%.0f%%".format(Locale.getDefault(), fraction * 100)
