package cn.vectory.syncplayer.browser

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import cn.vectory.syncplayer.data.model.BrowseItem
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.ui.util.SharePreparation
import cn.vectory.syncplayer.ui.glass.GlassAlertDialog
import cn.vectory.syncplayer.ui.glass.GlassRole
import cn.vectory.syncplayer.ui.glass.GlassSource
import cn.vectory.syncplayer.ui.glass.glassSurface
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

internal sealed interface FileBatchAction {
    data class Rate(val stars: Int) : FileBatchAction
    data object Trash : FileBatchAction
    data object Restore : FileBatchAction
}

internal data class FileBatchOutcome(val succeeded: Set<Long>, val failed: Set<Long>)
internal data class FileBatchState(
    val busy: Boolean = false,
    val outcome: FileBatchOutcome? = null,
    val owner: Any? = null,
)

@HiltViewModel
internal class FileBatchViewModel @Inject constructor(
    private val fileOps: FileOperationsUseCase,
    private val relations: SyncRelationRepository,
) : ViewModel() {
    private val mutableState = MutableStateFlow(FileBatchState())
    internal val state = mutableState.asStateFlow()

    internal fun execute(ids: Set<Long>, action: FileBatchAction, owner: Any? = null) {
        if (ids.isEmpty() || mutableState.value.busy) return
        val targets = ids.toSet()
        mutableState.value = FileBatchState(busy = true, owner = owner)
        viewModelScope.launch {
            try {
                val result = when (action) {
                    is FileBatchAction.Rate -> fileOps.setBatchStar(targets, action.stars)
                    FileBatchAction.Trash -> fileOps.setBatchTrashed(targets, relations.getAllWithSource(), true)
                    FileBatchAction.Restore -> fileOps.setBatchTrashed(targets, relations.getAllWithSource(), false)
                }
                mutableState.value = FileBatchState(
                    outcome = FileBatchOutcome(result.succeeded, result.failed), owner = owner,
                )
            } catch (e: CancellationException) {
                mutableState.value = FileBatchState()
                throw e
            } catch (_: Exception) {
                mutableState.value = FileBatchState(outcome = FileBatchOutcome(emptySet(), targets), owner = owner)
            }
        }
    }

    internal suspend fun buildShareIntent(ids: List<Long>) = fileOps.buildShareIntent(ids)

    internal fun dismissOutcome() {
        if (!mutableState.value.busy) mutableState.value = FileBatchState()
    }
}

private data class PendingFileBatch(val action: FileBatchAction, val ids: Set<Long>, val selection: Set<Long>)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FileBatchBar(
    selected: Set<Long>,
    visible: List<Long>,
    items: List<BrowseItem>,
    onSelectionChange: (Set<Long>) -> Unit,
    viewModel: FileBatchViewModel = hiltViewModel(),
    scopeKey: Any = Unit,
    snackbarHostState: androidx.compose.material3.SnackbarHostState,
    source: GlassSource? = null,
    onExit: () -> Unit = { onSelectionChange(emptySet()) },
) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sharePreparation = remember(scopeKey) { SharePreparation() }
    val shareFailed = stringResource(R.string.context_share_failed)
    val selectedItems = items.filter { it.videoItemId?.let { id -> id in selected } == true }
    var pending by remember(scopeKey) { mutableStateOf<PendingFileBatch?>(null) }
    val owner = remember(scopeKey, selected.isEmpty()) { Any() }
    val outcome = state.outcome
    LaunchedEffect(outcome) {
        if (outcome != null) {
            if (state.owner === owner) onSelectionChange(selected - outcome.succeeded)
            if (outcome.failed.isEmpty()) viewModel.dismissOutcome()
        }
    }
    val enabled = !state.busy && !sharePreparation.busy && outcome == null && pending == null
    Column(modifier = Modifier.fillMaxWidth().windowInsetsPadding(
        WindowInsets.safeDrawing.union(WindowInsets.ime).only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
    ).padding(horizontal = 12.dp, vertical = 4.dp)
        .glassSurface(GlassRole.Floating, 30.dp, source)) {
        // Fixed row: the count and the exit never wrap or scroll off-screen.
        BatchBarHeader(selectedCount = selected.size, enabled = enabled, onExit = onExit)
        // Actions wrap instead of scrolling, and share/trash come first so a narrow
        // width or a large font never hides the primary action off-screen.
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            if (selected.isNotEmpty()) {
                TextButton(enabled = enabled, onClick = {
                    val ids = visible.filter { it in selected }
                    sharePreparation.start(scope, onFailure = {
                        scope.launch { snackbarHostState.showSnackbar(shareFailed) }
                    }) {
                        val intent = viewModel.buildShareIntent(ids)
                        coroutineContext.ensureActive()
                        launchMediaShare(context, intent)
                    }
                }) { Text(stringResource(R.string.context_share)) }
                BatchTrashButtons(selectedItems, selected, enabled) { pending = it }
            }
            BatchSelectionButtons(selected, visible, enabled, onSelectionChange)
            if (sharePreparation.busy) {
                Text(stringResource(R.string.share_preparing), modifier = Modifier.padding(8.dp))
                TextButton(onClick = sharePreparation::cancel) { Text(stringResource(R.string.common_cancel)) }
            }
            if (state.busy) CircularProgressIndicator(modifier = Modifier.padding(8.dp))
        }
    }
    BatchDialogs(pending, selected, outcome, viewModel::dismissOutcome) { request ->
        pending = null
        if (request != null) viewModel.execute(request.ids, request.action, owner)
    }
}

/**
 * Count plus the explicit 「完成」 exit of selection mode. Kept on one unwrapped row and
 * ordered before the action chips, so the way out of multi-select stays reachable even when
 * the actions below wrap onto several lines.
 */
@Composable
private fun BatchBarHeader(
    selectedCount: Int,
    enabled: Boolean,
    onExit: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.file_batch_selected, selectedCount),
            modifier = Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 12.dp),
            style = MaterialTheme.typography.labelLarge,
        )
        TextButton(enabled = enabled, onClick = onExit) {
            Text(stringResource(R.string.browser_selection_done))
        }
    }
}

@Composable
private fun BatchSelectionButtons(
    selected: Set<Long>,
    visible: List<Long>,
    enabled: Boolean,
    onSelectionChange: (Set<Long>) -> Unit,
) {
    TextButton(enabled = enabled && visible.isNotEmpty(), onClick = {
        onSelectionChange(FileSelection(selected).selectAll(visible).selected)
    }) { Text(stringResource(R.string.file_batch_select_all)) }
    TextButton(enabled = enabled && visible.isNotEmpty(), onClick = {
        onSelectionChange(FileSelection(selected).invert(visible).selected)
    }) { Text(stringResource(R.string.file_batch_invert)) }
    TextButton(enabled = enabled, onClick = { onSelectionChange(emptySet()) }) {
        Text(stringResource(R.string.file_batch_clear))
    }
}

@Composable
private fun BatchTrashButtons(
    items: List<BrowseItem>,
    selected: Set<Long>,
    enabled: Boolean,
    onRequest: (PendingFileBatch) -> Unit,
) {
    val trashIds = items.filter { !it.isTrashed }.mapNotNull { it.videoItemId }.toSet()
    val restoreIds = items.filter { it.isTrashed }.mapNotNull { it.videoItemId }.toSet()
    if (trashIds.isNotEmpty()) TextButton(enabled = enabled, onClick = {
        onRequest(PendingFileBatch(FileBatchAction.Trash, trashIds, selected.toSet()))
    }) { Text(stringResource(R.string.file_batch_trash)) }
    if (restoreIds.isNotEmpty()) TextButton(enabled = enabled, onClick = {
        onRequest(PendingFileBatch(FileBatchAction.Restore, restoreIds, selected.toSet()))
    }) { Text(stringResource(R.string.file_batch_restore)) }
}

@Composable
private fun BatchDialogs(
    pending: PendingFileBatch?,
    selected: Set<Long>,
    outcome: FileBatchOutcome?,
    dismissOutcome: () -> Unit,
    resolve: (PendingFileBatch?) -> Unit,
) {
    LaunchedEffect(selected) {
        if (pending != null && pending.selection != selected) resolve(null)
    }
    pending?.takeIf { it.selection == selected }?.let { request ->
        val description = when (val action = request.action) {
            is FileBatchAction.Rate ->
                stringResource(R.string.file_batch_confirm_rating, request.ids.size, action.stars)
            FileBatchAction.Trash -> stringResource(R.string.file_batch_confirm_trash, request.ids.size)
            FileBatchAction.Restore -> stringResource(R.string.file_batch_confirm_restore, request.ids.size)
        }
        GlassAlertDialog(
            onDismissRequest = { resolve(null) },
            title = { Text(stringResource(R.string.file_batch_confirm_title)) },
            text = { Text(description) },
            confirmButton = { TextButton(onClick = {
                resolve(request)
            }) { Text(stringResource(R.string.file_batch_confirm)) } },
            dismissButton = { TextButton(onClick = { resolve(null) }) {
                Text(stringResource(R.string.file_batch_cancel))
            } },
        )
    }
    if (outcome != null && outcome.failed.isNotEmpty()) {
        GlassAlertDialog(
            onDismissRequest = dismissOutcome,
            title = { Text(stringResource(R.string.file_batch_failure_title)) },
            text = { Text(stringResource(R.string.file_batch_failure, outcome.failed.size)) },
            confirmButton = { TextButton(onClick = dismissOutcome) {
                Text(stringResource(R.string.file_batch_confirm))
            } },
        )
    }
}
