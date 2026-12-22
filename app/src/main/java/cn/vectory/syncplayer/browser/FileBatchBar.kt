package cn.vectory.syncplayer.browser

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.data.repository.SyncRelationRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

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

    internal fun dismissOutcome() {
        if (!mutableState.value.busy) mutableState.value = FileBatchState()
    }
}

private data class PendingFileBatch(val action: FileBatchAction, val ids: Set<Long>)

@Composable
internal fun FileBatchBar(
    selected: Set<Long>,
    visible: List<Long>,
    onSelectionChange: (Set<Long>) -> Unit,
    viewModel: FileBatchViewModel = hiltViewModel(),
    scopeKey: Any = Unit,
) {
    val state by viewModel.state.collectAsState()
    var pending by remember(scopeKey) { mutableStateOf<PendingFileBatch?>(null) }
    val owner = remember(scopeKey, selected.isEmpty()) { Any() }
    val outcome = state.outcome
    LaunchedEffect(outcome) {
        if (outcome != null) {
            if (state.owner === owner) onSelectionChange(selected - outcome.succeeded)
            if (outcome.failed.isEmpty()) viewModel.dismissOutcome()
        }
    }
    val enabled = !state.busy && outcome == null && pending == null
    if (selected.isNotEmpty()) Column(modifier = Modifier.fillMaxWidth().navigationBarsPadding()) {
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = stringResource(R.string.file_batch_selected, selected.size),
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
                style = MaterialTheme.typography.labelLarge,
            )
            TextButton(enabled = enabled && visible.isNotEmpty(), onClick = {
                onSelectionChange(FileSelection(selected).selectAll(visible).selected)
            }) { Text(stringResource(R.string.file_batch_select_all)) }
            TextButton(enabled = enabled && visible.isNotEmpty(), onClick = {
                onSelectionChange(FileSelection(selected).invert(visible).selected)
            }) { Text(stringResource(R.string.file_batch_invert)) }
            TextButton(enabled = enabled, onClick = { onSelectionChange(emptySet()) }) {
                Text(stringResource(R.string.file_batch_clear))
            }
            BatchRatingMenu(enabled) { stars ->
                pending = PendingFileBatch(FileBatchAction.Rate(stars), selected.toSet())
            }
            TextButton(enabled = enabled, onClick = {
                pending = PendingFileBatch(FileBatchAction.Trash, selected.toSet())
            }) { Text(stringResource(R.string.file_batch_trash)) }
            TextButton(enabled = enabled, onClick = {
                pending = PendingFileBatch(FileBatchAction.Restore, selected.toSet())
            }) { Text(stringResource(R.string.file_batch_restore)) }
            if (state.busy) CircularProgressIndicator(modifier = Modifier.padding(8.dp))
        }
    }
    BatchDialogs(pending, selected, outcome, viewModel::dismissOutcome) { request ->
        pending = null
        if (request != null) viewModel.execute(request.ids, request.action, owner)
    }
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
        if (pending != null && pending.ids != selected) resolve(null)
    }
    pending?.takeIf { it.ids == selected }?.let { request ->
        val description = when (val action = request.action) {
            is FileBatchAction.Rate ->
                stringResource(R.string.file_batch_confirm_rating, request.ids.size, action.stars)
            FileBatchAction.Trash -> stringResource(R.string.file_batch_confirm_trash, request.ids.size)
            FileBatchAction.Restore -> stringResource(R.string.file_batch_confirm_restore, request.ids.size)
        }
        AlertDialog(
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
        AlertDialog(
            onDismissRequest = dismissOutcome,
            title = { Text(stringResource(R.string.file_batch_failure_title)) },
            text = { Text(stringResource(R.string.file_batch_failure, outcome.failed.size)) },
            confirmButton = { TextButton(onClick = dismissOutcome) {
                Text(stringResource(R.string.file_batch_confirm))
            } },
        )
    }
}


@Composable
private fun BatchRatingMenu(enabled: Boolean, onRate: (Int) -> Unit) {
    var ratingsExpanded by remember { mutableStateOf(false) }
    androidx.compose.foundation.layout.Box {
        TextButton(enabled = enabled, onClick = { ratingsExpanded = true }) {
            Text(stringResource(R.string.file_batch_rating))
        }
        DropdownMenu(expanded = ratingsExpanded, onDismissRequest = { ratingsExpanded = false }) {
            for (stars in 0..5) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.file_batch_stars, stars)) },
                    onClick = {
                        ratingsExpanded = false
                        onRate(stars)
                    },
                )
            }
        }
    }
}
