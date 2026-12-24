package cn.vectory.syncplayer.browser

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.model.BrowseItem
import cn.vectory.syncplayer.data.model.FolderStats
import kotlinx.coroutines.CancellationException

@Composable
internal fun SyncFolderActions(item: BrowseItem, actions: FolderContextMenuActions, onDismiss: () -> Unit) {
    var stats by remember { mutableStateOf<FolderStats?>(null) }
    LaunchedEffect(item.relativePath) {
        stats = actions.getRecursiveFolderStats(item.relativePath)
    }
    val summary = stats
    if (summary != null) {
        val style = MaterialTheme.typography.bodyMedium
        Text(stringResource(R.string.context_total_files, summary.totalFileCount), style = style)
        Text(stringResource(R.string.context_video_files, summary.totalVideoCount), style = style)
        if (summary.totalImageCount > 0) {
            Text(stringResource(R.string.context_image_files, summary.totalImageCount), style = style)
        }
        Text(stringResource(R.string.context_total_size, formatFileSize(summary.totalSize)), style = style)
    } else {
        CircularProgressIndicator(modifier = Modifier.size(24.dp))
    }
    Spacer(Modifier.height(16.dp))
    FlowRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = {
            actions.markFolderRead(item.relativePath, true)
            onDismiss()
        }) { Text(stringResource(R.string.context_mark_read)) }
        TextButton(onClick = {
            actions.markFolderRead(item.relativePath, false)
            onDismiss()
        }) { Text(stringResource(R.string.context_mark_unread)) }
        TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
    }
}

private enum class FolderPrepareFailure { ScopeChanged, Unavailable }

@Composable
internal fun FolderRemovalActions(
    item: BrowseItem,
    actions: FolderContextMenuActions,
    removal: RemovalScope,
    onDismiss: () -> Unit,
) {
    val standalone = removal.ownership == RemovalOwnership.Standalone
    var snapshot by remember(item.relativePath, actions, standalone) {
        mutableStateOf<FolderRemovalSnapshot?>(null)
    }
    var prepareFailure by remember(item.relativePath, actions, standalone) {
        mutableStateOf<FolderPrepareFailure?>(null)
    }
    var preparing by remember(item.relativePath, actions, standalone) { mutableStateOf(standalone) }
    var submitted by remember(item.relativePath, actions) { mutableStateOf(false) }
    LaunchedEffect(item.relativePath, actions, standalone) {
        if (standalone) {
            snapshot = try {
                actions.prepareFolderRemoval(item.relativePath)
            } catch (e: CancellationException) {
                throw e
            } catch (_: RemovalScopeChanged) {
                prepareFailure = FolderPrepareFailure.ScopeChanged
                null
            } catch (_: Exception) {
                prepareFailure = FolderPrepareFailure.Unavailable
                null
            }
            preparing = false
        }
    }
    val confirmed = snapshot
    val detail = removalDetail(removal, preparing, confirmed, prepareFailure)
    if (detail != null) Text(detail)
    Spacer(Modifier.height(16.dp))
    RemovalButtons(removal, confirmed, submitted, onDismiss) {
        if (!submitted) {
            submitted = true
            actions.deleteFolder(it)
            onDismiss()
        }
    }
}

@Composable
private fun removalDetail(
    removal: RemovalScope,
    preparing: Boolean,
    confirmed: FolderRemovalSnapshot?,
    prepareFailure: FolderPrepareFailure?,
): String? = when {
    removal.ownership == RemovalOwnership.Unknown || preparing ->
        stringResource(R.string.removal_verify_scope)
    confirmed != null && confirmed.fileCount == 0 ->
        stringResource(R.string.removal_folder_empty)
    confirmed != null ->
        stringResource(R.string.removal_folder_confirmation, confirmed.fileCount)
    prepareFailure == FolderPrepareFailure.ScopeChanged ->
        stringResource(R.string.removal_scope_changed)
    prepareFailure == FolderPrepareFailure.Unavailable ->
        stringResource(R.string.removal_prepare_failed)
    else -> null
}

@Composable
private fun RemovalButtons(
    removal: RemovalScope,
    confirmed: FolderRemovalSnapshot?,
    submitted: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (FolderRemovalSnapshot) -> Unit,
) {
    val standalone = removal.ownership == RemovalOwnership.Standalone
    FlowRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        if (removal.ownership != RemovalOwnership.Protected) {
            TextButton(
                enabled = standalone && confirmed != null && confirmed.fileCount > 0 && !submitted,
                modifier = Modifier.testTag(MANUAL_REMOVAL_ACTION_TAG),
                onClick = { confirmed?.let(onConfirm) }
            ) {
                Text(stringResource(R.string.common_delete))
            }
        }
    }
}
