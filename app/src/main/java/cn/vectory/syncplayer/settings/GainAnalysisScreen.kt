package cn.vectory.syncplayer.settings

import cn.vectory.syncplayer.ui.glass.GlassScaffold
import cn.vectory.syncplayer.ui.glass.GlassBottomBar

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Equalizer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.ui.components.FullScreenError
import cn.vectory.syncplayer.ui.components.NavigatingBackTopBar
import cn.vectory.syncplayer.ui.components.rememberNavigatingBackState

@Composable
fun GainAnalysisScreen(
    onBack: () -> Unit,
    viewModel: GainAnalysisViewModel = hiltViewModel()
) {
    val discoveredFiles by viewModel.discoveredFiles.collectAsStateWithLifecycle()
    val isDiscovering by viewModel.isDiscovering.collectAsStateWithLifecycle()
    val isAnalyzing by viewModel.isAnalyzing.collectAsStateWithLifecycle()
    val isComplete by viewModel.isComplete.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val completedCount by viewModel.completedCount.collectAsStateWithLifecycle()
    val totalCount by viewModel.totalCount.collectAsStateWithLifecycle()
    val activeAnalysis by viewModel.activeAnalysis.collectAsStateWithLifecycle()
    val completedIds by viewModel.completedIds.collectAsStateWithLifecycle()
    val failedIds by viewModel.failedIds.collectAsStateWithLifecycle()
    val navigatingBack = rememberNavigatingBackState()

    val remainingFiles by remember(discoveredFiles, completedIds, failedIds) {
        derivedStateOf {
            discoveredFiles.filter { it.id !in completedIds && it.id !in failedIds }
        }
    }

    val failedFiles by remember(discoveredFiles, failedIds) {
        derivedStateOf {
            discoveredFiles.filter { it.id in failedIds }
        }
    }

    GlassScaffold(
        topBar = {
            NavigatingBackTopBar(
                title = { Text(stringResource(R.string.gain_title)) },
                state = navigatingBack,
                onBack = {
                    if (isAnalyzing) viewModel.cancelAnalysis()
                    onBack()
                }
            )
        },
        bottomBar = {
            GlassBottomBar {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = {
                            if (isAnalyzing) {
                                viewModel.cancelAnalysis()
                            } else {
                                onBack()
                            }
                        }) {
                            Text(if (isAnalyzing) stringResource(R.string.common_stop) else stringResource(R.string.common_cancel))
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            onClick = { viewModel.discover() },
                            enabled = !isDiscovering && !isAnalyzing
                        ) {
                            if (isDiscovering) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            } else {
                                Text(stringResource(R.string.gain_discover))
                            }
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            onClick = { viewModel.startAnalysis() },
                            enabled = discoveredFiles.isNotEmpty() && !isAnalyzing && !isDiscovering
                        ) {
                            if (isAnalyzing) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            } else {
                                Text(stringResource(R.string.gain_process))
                            }
                        }
                        Spacer(modifier = Modifier.width(16.dp))
                    }
                }
            }
        ) { paddingValues ->
            when {
                error != null && discoveredFiles.isEmpty() -> {
                    FullScreenError(
                        message = error!!,
                        onRetry = { viewModel.discover() },
                        modifier = Modifier.padding(paddingValues)
                    )
                }
                isComplete -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = paddingValues,
                    ) {
                        item {
                            SettingsGlassCard(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                colors = CardDefaults.cardColors(
                                    containerColor = if (failedFiles.isEmpty()) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.errorContainer
                                    }
                                )
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(16.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Icon(
                                        Icons.Default.CheckCircle,
                                        contentDescription = null,
                                        tint = if (failedFiles.isEmpty()) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.error
                                        },
                                        modifier = Modifier.size(48.dp)
                                    )
                                    Spacer(Modifier.height(8.dp))
                                    Text(
                                        text = stringResource(R.string.gain_complete),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                    if (failedFiles.isNotEmpty()) {
                                        Spacer(Modifier.height(8.dp))
                                        Text(
                                            text = stringResource(
                                                R.string.gain_failed_count,
                                                failedFiles.size
                                            ),
                                            color = MaterialTheme.colorScheme.error,
                                            fontWeight = FontWeight.Bold
                                        )
                                        Spacer(Modifier.height(8.dp))
                                        Button(
                                            onClick = { viewModel.retryFailed() },
                                            enabled = !isAnalyzing
                                        ) {
                                            Text(stringResource(R.string.gain_retry_failed))
                                        }
                                    }
                                }
                            }

                        }
                        if (failedFiles.isNotEmpty()) {
                            item { Text(
                                text = stringResource(R.string.gain_failed_files_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(horizontal = 16.dp)
                            ) }
                            items(failedFiles, key = { it.id }) { video ->
                                ListItem(
                                    colors = ListItemDefaults.colors(
                                        containerColor = androidx.compose.ui.graphics.Color.Transparent,
                                    ),
                                    headlineContent = {
                                        Text(
                                            text = stringResource(
                                                R.string.gain_failed_file,
                                                video.fileName
                                            ),
                                            color = MaterialTheme.colorScheme.error,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    },
                                    supportingContent = {
                                        Text(
                                            text = video.relativePath,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    },
                                    leadingContent = {
                                        Icon(
                                            Icons.Default.Equalizer,
                                            contentDescription = stringResource(
                                                R.string.gain_analysis
                                            ),
                                            tint = MaterialTheme.colorScheme.error
                                        )
                                    }
                                )
                            }
                        }
                    }
                }
                discoveredFiles.isEmpty() -> {
                    Box(
                        modifier = Modifier.fillMaxSize().padding(paddingValues),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            stringResource(R.string.gain_discover_hint),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                else -> {
                    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = paddingValues) {
                        item {
                        if (isAnalyzing) {
                            GainAnalysisProgressCard(
                                completedFiles = completedCount,
                                totalFiles = totalCount,
                                activeAnalysis = activeAnalysis
                            )
                        }
                        if (!isAnalyzing && !isDiscovering) {
                            SettingsGlassCard(
                                modifier = Modifier.fillMaxWidth().padding(16.dp)
                            ) {
                                Column(modifier = Modifier.padding(16.dp)) {
                                    Text(stringResource(R.string.gain_discovered_count, discoveredFiles.size))
                                }
                            }
                            if (failedFiles.isNotEmpty()) {
                                SettingsGlassCard(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp),
                                    colors = CardDefaults.cardColors(
                                        containerColor = MaterialTheme.colorScheme.errorContainer
                                    )
                                ) {
                                    Column(
                                        modifier = Modifier.padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Text(
                                            text = stringResource(
                                                R.string.gain_failed_count,
                                                failedFiles.size
                                            ),
                                            color = MaterialTheme.colorScheme.onErrorContainer,
                                            fontWeight = FontWeight.Bold
                                        )
                                        Button(onClick = { viewModel.retryFailed() }) {
                                            Text(stringResource(R.string.gain_retry_failed))
                                        }
                                    }
                                }
                                Spacer(Modifier.height(8.dp))
                            }
                        }
                    }
                    if (failedFiles.isNotEmpty() && !isAnalyzing) {
                        items(failedFiles, key = { "fail-${it.id}" }) { video ->
                            ListItem(
                                colors = ListItemDefaults.colors(
                                        containerColor = androidx.compose.ui.graphics.Color.Transparent,
                                    ),
                                headlineContent = {
                                    Text(
                                        text = stringResource(
                                            R.string.gain_failed_file,
                                            video.fileName
                                        ),
                                        color = MaterialTheme.colorScheme.error,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                supportingContent = {
                                    Text(
                                        text = video.relativePath,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                },
                                leadingContent = {
                                    Icon(
                                        Icons.Default.Equalizer,
                                        contentDescription = stringResource(R.string.gain_analysis),
                                        tint = MaterialTheme.colorScheme.error
                                    )
                                }
                            )
                        }
                    }
                    items(remainingFiles, key = { it.id }) { video ->
                        ListItem(
                            colors = ListItemDefaults.colors(
                                        containerColor = androidx.compose.ui.graphics.Color.Transparent,
                                    ),
                            headlineContent = {
                                Text(
                                    text = video.fileName,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            supportingContent = {
                                Text(
                                    text = video.relativePath,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall
                                )
                            },
                            leadingContent = {
                                Icon(
                                    Icons.Default.Equalizer,
                                    contentDescription = stringResource(R.string.gain_analysis),
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GainAnalysisProgressCard(
    completedFiles: Int,
    totalFiles: Int,
    activeAnalysis: List<String>
) {
    SettingsGlassCard(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val progress = if (totalFiles > 0) completedFiles.toFloat() / totalFiles else 0f
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth(),
                gapSize = 0.dp,
                drawStopIndicator = {}
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(stringResource(R.string.gain_completed_files, completedFiles, totalFiles), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                Text(stringResource(R.string.gain_remaining, totalFiles - completedFiles), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            if (activeAnalysis.isNotEmpty()) {
                HorizontalDivider()
                Text(stringResource(R.string.gain_analyzing, activeAnalysis.size), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                activeAnalysis.forEach { name ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(
                            text = name,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}
