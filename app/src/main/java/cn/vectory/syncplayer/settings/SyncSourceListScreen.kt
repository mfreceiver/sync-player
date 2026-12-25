package cn.vectory.syncplayer.settings

import cn.vectory.syncplayer.ui.glass.GlassRole
import cn.vectory.syncplayer.ui.glass.GlassTokens
import cn.vectory.syncplayer.ui.glass.glassSurface
import cn.vectory.syncplayer.ui.glass.GlassScaffold

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.vectory.syncplayer.R
import cn.vectory.syncplayer.ui.components.NavigatingBackTopBar
import cn.vectory.syncplayer.ui.components.rememberNavigatingBackState

@Composable
fun SyncSourceListScreen(
    onNavigateBack: () -> Unit,
    onNavigateToEdit: (sourceId: Long) -> Unit,
    onNavigateToCreate: () -> Unit,
    viewModel: SyncSourceListViewModel = hiltViewModel()
) {
    val sources by viewModel.sources.collectAsStateWithLifecycle()
    val navigatingBack = rememberNavigatingBackState()

    GlassScaffold(
        topBar = {
            NavigatingBackTopBar(
                title = { Text(stringResource(R.string.source_list_title)) },
                state = navigatingBack,
                onBack = onNavigateBack
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = onNavigateToCreate) {
                Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.source_add))
            }
        }
    ) { padding ->
        if (sources.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(stringResource(R.string.source_empty))
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = settingsContentPadding(padding, LocalLayoutDirection.current, extraBottom = 88.dp)
            ) {
                items(sources, key = { it.id }) { source ->
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        headlineContent = { Text(source.name) },
                        supportingContent = { Text("${source.protocol.name} · ${source.host}:${source.port}") },
                        leadingContent = {
                            Icon(
                                imageVector = Icons.Default.Cloud,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                        },
                        trailingContent = {
                            IconButton(onClick = { onNavigateToEdit(source.id) }) {
                                Icon(
                                    imageVector = Icons.Default.Edit,
                                    contentDescription = stringResource(R.string.source_edit_label),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        },
                        modifier = Modifier.animateItem()
                            .padding(horizontal = GlassTokens.gutter, vertical = GlassTokens.gap / 2)
                            .glassSurface(GlassRole.Card, GlassTokens.cardRadius)
                            .clickable { onNavigateToEdit(source.id) }
                    )
                }
            }
        }
    }
}
