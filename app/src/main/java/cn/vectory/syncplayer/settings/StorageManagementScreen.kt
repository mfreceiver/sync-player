package cn.vectory.syncplayer.settings

import cn.vectory.syncplayer.ui.glass.glassCanvas
import cn.vectory.syncplayer.ui.glass.GlassRole
import cn.vectory.syncplayer.ui.glass.glassSurface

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
import androidx.compose.ui.platform.testTag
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
        modifier = Modifier.glassCanvas(),
        containerColor = androidx.compose.ui.graphics.Color.Transparent,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp).glassSurface(GlassRole.Header),
                colors = androidx.compose.material3.TopAppBarDefaults.topAppBarColors(
                    containerColor = androidx.compose.ui.graphics.Color.Transparent,
                ),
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

            if (state.volumeListUnavailable) {
                Text(
                    stringResource(R.string.storage_capacity_unknown),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                        .testTag("storage_volume_list_unavailable"),
                )
            }

            state.volumes.forEach { volume ->
                val card = state.externalCandidates.find { it.volumeId == volume.volumeId }
                val usage = state.volumeUsage?.get(volume.volumeId)
                val usageKnown = state.volumeUsage != null
                Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            val labelResource = if (volume.isExternal) {
                                R.string.storage_volume_external
                            } else {
                                R.string.storage_volume_internal
                            }
                            Text(
                                card?.label ?: stringResource(labelResource),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            if (volume.isDefault) Text(stringResource(R.string.storage_volume_current_default))
                        }
                        val encryptionResource = if (volume.isExternal) {
                            R.string.storage_encrypted
                        } else {
                            R.string.storage_unencrypted
                        }
                        Text(stringResource(encryptionResource))
                        val total = volume.totalBytes
                        val free = volume.usableBytes
                        if (volume.isAvailable && total != null && free != null) {
                            if (total > 0 && free in 0..total) {
                                LinearProgressIndicator(
                                    progress = { (total - free).toFloat() / total.toFloat() },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Text(stringResource(R.string.storage_capacity, formatSize(free), formatSize(total)))
                            } else {
                                Text(stringResource(R.string.storage_capacity_unknown))
                            }
                        } else {
                            val capacityResource = if (volume.isAvailable) {
                                R.string.storage_capacity_unknown
                            } else {
                                R.string.storage_volume_unavailable
                            }
                            Text(stringResource(capacityResource))
                        }
                        Text(
                            stringResource(
                                R.string.storage_app_usage,
                                if (usageKnown) formatSize(usage?.totalBytes ?: 0L) else "—",
                                if (usageKnown) (usage?.fileCount ?: 0).toString() else "—",
                            )
                        )
                        if (!volume.isDefault && volume.isAvailable) {
                            TextButton(
                                onClick = { viewModel.setDefaultVolume(volume.volumeId) },
                                enabled = volumeOperationsEnabled,
                            ) {
                                Text(stringResource(R.string.storage_volume_set_default))
                            }
                        }
                    }
                }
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

            Text(
                stringResource(R.string.storage_danger_reset),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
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
            val externalVolumes = state.volumes.filter { it.isExternal }
            if (externalVolumes.isNotEmpty()) Text(
                stringResource(R.string.storage_danger_unregister),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            externalVolumes.forEach { volume ->
                val label = state.externalCandidates.find { it.volumeId == volume.volumeId }?.label
                    ?: stringResource(R.string.storage_volume_external)
                ListItem(headlineContent = { Text(label) }, trailingContent = {
                    TextButton(
                        onClick = { viewModel.requestUnregister(volume.volumeId) },
                        enabled = volumeOperationsEnabled,
                    ) {
                        Text(
                            stringResource(R.string.storage_volume_unregister),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                })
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
