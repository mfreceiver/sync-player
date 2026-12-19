package cn.vectory.syncplayer.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.domain.sync.SyncErrorCode
import cn.vectory.syncplayer.sync.formatSize
import cn.vectory.syncplayer.sync.syncErrorResources

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StorageManagementScreen(
    viewModel: StorageManagementViewModel = hiltViewModel(),
    onNavigateBack: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var showResetDialog by remember { mutableStateOf(false) }
    var showRegisterDialog by rememberSaveable { mutableStateOf(false) }
    var shownErrorSeq by rememberSaveable { mutableLongStateOf(0L) }
    val snackbarHostState = remember { SnackbarHostState() }
    val volumeOperationsEnabled = state.volumeOperationsEnabled

    state.volumeOperationError?.let { error ->
        val message = stringResource(volumeOperationErrorResource(error))
        LaunchedEffect(error.seq) {
            if (error.seq != shownErrorSeq) {
                shownErrorSeq = error.seq
                snackbarHostState.showSnackbar(message)
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.storage_title)) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.common_back))
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            // 外部 SD v2：默认存储位置——切换只影响新文件（existing 行写回自身卷）；
            // 不显示卷 id/UUID/路径，只显示内部/外部标签与可用性/剩余空间。
            Text(
                stringResource(R.string.storage_default_volume_section),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp)
            )

            state.volumes.forEach { volume ->
                val card = state.externalCandidates.find { it.volumeId == volume.volumeId }
                ListItem(
                    headlineContent = {
                        Text(
                            card?.label ?: stringResource(
                                if (volume.isExternal) R.string.storage_volume_external
                                else R.string.storage_volume_internal
                            )
                        )
                    },
                    supportingContent = {
                        val label = buildString {
                            if (!volume.isAvailable) {
                                append(stringResource(R.string.storage_volume_unavailable))
                            } else {
                                volume.usableBytes?.let {
                                    append(stringResource(R.string.storage_volume_free_space, formatSize(it)))
                                }
                            }
                        }
                        if (label.isNotBlank()) Text(label)
                    },
                    trailingContent = {
                        Row {
                            if (volume.isDefault) {
                                Text(
                                    stringResource(R.string.storage_volume_current_default),
                                    style = MaterialTheme.typography.labelMedium
                                )
                            } else if (volume.isAvailable) {
                                TextButton(
                                    onClick = { viewModel.setDefaultVolume(volume.volumeId) },
                                    enabled = volumeOperationsEnabled
                                ) {
                                    Text(stringResource(R.string.storage_volume_set_default))
                                }
                            }
                            if (volume.isExternal) {
                                TextButton(
                                    onClick = { viewModel.requestUnregister(volume.volumeId) },
                                    enabled = volumeOperationsEnabled,
                                ) {
                                    Text(stringResource(R.string.storage_volume_unregister))
                                }
                            }
                        }
                    }
                )
            }

            OutlinedButton(
                onClick = {
                    viewModel.refresh()
                    showRegisterDialog = true
                },
                enabled = volumeOperationsEnabled,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            ) {
                Text(stringResource(R.string.storage_volume_register))
            }

            // Storage usage & reset
            Text(
                stringResource(R.string.storage_usage_section),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp)
            )

            ListItem(
                headlineContent = {
                    Text(stringResource(R.string.storage_usable_space, state.usableSpaceLabel))
                }
            )

            ListItem(
                headlineContent = {
                    Text(stringResource(R.string.storage_file_count, state.mediaFileCount))
                }
            )

            if (state.isResetting) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                )
                Text(
                    stringResource(R.string.storage_reset_in_progress),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
            }

            Button(
                onClick = { showResetDialog = true },
                enabled = state.canReset && volumeOperationsEnabled,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Text(stringResource(R.string.storage_reset))
            }

            state.resetWarning?.let { warning ->
                Text(
                    warning,
                    color = if (state.isResetting) MaterialTheme.colorScheme.onSurfaceVariant
                           else MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
            }
        }
    }

    if (showRegisterDialog) {
        AlertDialog(
            onDismissRequest = { showRegisterDialog = false },
            title = { Text(stringResource(R.string.storage_volume_register)) },
            text = {
                if (state.externalCandidates.isEmpty() && state.isRefreshing) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                } else if (state.externalCandidates.isEmpty()) {
                    Text(stringResource(R.string.storage_volume_no_candidates))
                } else {
                    LazyColumn(Modifier.heightIn(max = 320.dp)) {
                        items(state.externalCandidates, key = { it.volumeId }) { card ->
                            ListItem(
                                headlineContent = { Text(card.label) },
                                trailingContent = if (card.isRegistered) {
                                    { Text(stringResource(R.string.storage_volume_registered)) }
                                } else null,
                                modifier = Modifier.clickable(
                                    enabled = volumeOperationsEnabled && !card.isRegistered,
                                    onClick = {
                                        showRegisterDialog = false
                                        viewModel.registerVolume(card.volumeId)
                                    },
                                ),
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showRegisterDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    state.volumes.find { it.volumeId == state.pendingUnregisterVolumeId && it.isExternal }?.let { volume ->
        val label = state.externalCandidates.find { it.volumeId == volume.volumeId }?.label
            ?: stringResource(R.string.storage_volume_external)
        AlertDialog(
            onDismissRequest = viewModel::dismissUnregister,
            title = { Text(stringResource(R.string.storage_volume_unregister_title, label)) },
            text = { Text(stringResource(R.string.storage_volume_unregister_body)) },
            confirmButton = {
                TextButton(
                    onClick = { viewModel.confirmUnregister(volume.volumeId) },
                    enabled = volumeOperationsEnabled,
                ) {
                    Text(stringResource(R.string.storage_volume_unregister))
                }
            },
            dismissButton = {
                TextButton(onClick = viewModel::dismissUnregister) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    // Reset confirmation dialog
    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            icon = {
                Icon(
                    Icons.Default.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                )
            },
            title = { Text(stringResource(R.string.storage_reset_warning_title)) },
            text = {
                Text(stringResource(R.string.storage_reset_warning_body))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetDialog = false
                        viewModel.resetStorage()
                    },
                    enabled = state.canReset && volumeOperationsEnabled,
                ) {
                    Text(
                        stringResource(R.string.storage_reset),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

internal fun volumeOperationErrorResource(error: VolumeOperationError): Int = when (val code = error.code) {
    null, SyncErrorCode.UNKNOWN -> when (error.operation) {
        VolumeOperation.SET_DEFAULT -> R.string.storage_set_default_failed
        VolumeOperation.REGISTER -> R.string.storage_register_failed
        VolumeOperation.UNREGISTER -> R.string.storage_unregister_failed
    }
    SyncErrorCode.DATABASE_ERROR -> R.string.sync_error_database_error
    else -> syncErrorResources(code).previewIssue
}
