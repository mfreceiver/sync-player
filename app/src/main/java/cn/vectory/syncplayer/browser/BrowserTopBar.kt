package cn.vectory.syncplayer.browser

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.R

/**
 * The browser top bar: navigation icon (settings at root / home in folder),
 * current folder title (opens the directory tree), and the action icons
 * (sync, search, sort/filter). The advanced-filter active state tints the
 * sort/filter icon and shows a background pill behind it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BrowserTopBar(
    folder: String,
    currentRelationId: Long?,
    starFilterActive: Boolean,
    onSelect: () -> Unit,
    onSettings: () -> Unit,
    onHome: () -> Unit,
    onTitleClick: () -> Unit,
    onPathClick: (String) -> Unit,
    onSync: () -> Unit,
    onSearch: () -> Unit,
    onSortFilterClick: () -> Unit,
    sortFilterDropdown: @Composable () -> Unit
) {
    BoxWithConstraints {
        val actionCount = if (currentRelationId == null) 3 else 4
        val titleWidth = 96.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        val compact = maxWidth < 72.dp + 48.dp * actionCount + titleWidth + 16.dp
        Column {
            val actionButtons: @Composable () -> Unit = {
                IconButton(onClick = onSelect) {
                    Icon(Icons.Default.Checklist, stringResource(R.string.browser_select_files))
                }
                if (currentRelationId != null) {
                    IconButton(onClick = onSync) {
                        Icon(Icons.Default.Sync, stringResource(R.string.browser_sync))
                    }
                }
                IconButton(onClick = onSearch) {
                    Icon(Icons.Default.Search, stringResource(R.string.browser_search))
                }
                Box {
                    if (starFilterActive) {
                        Box(Modifier.matchParentSize().background(
                            MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(8.dp)
                        ))
                    }
                    IconButton(onClick = onSortFilterClick) {
                        Icon(
                            Icons.Default.FilterList, stringResource(R.string.browser_sort_filter),
                            tint = if (starFilterActive) MaterialTheme.colorScheme.onSecondaryContainer
                            else MaterialTheme.colorScheme.onSurface
                        )
                    }
                    sortFilterDropdown()
                }
            }
            TopAppBar(
                windowInsets = WindowInsets(0),
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                navigationIcon = {
                    if (folder.isEmpty()) {
                        IconButton(onClick = onSettings) {
                            Icon(
                                imageVector = Icons.Default.Settings,
                                contentDescription = stringResource(R.string.browser_settings)
                            )
                        }
                    } else {
                        IconButton(onClick = onHome) {
                            Icon(
                                imageVector = Icons.Default.Home,
                                contentDescription = stringResource(R.string.browser_root_dir)
                            )
                        }
                    }
                },
                title = {
                    val displayPath = folder.substringAfterLast('/')
                    val title = if (displayPath.isNotEmpty()) displayPath
                        else stringResource(R.string.browser_app_title)
                    Text(
                        text = title,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clickable { onTitleClick() }
                    )
                },
                actions = { if (!compact) actionButtons() }
            )
            if (compact) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { actionButtons() }
            }
            if (folder.isNotEmpty()) {
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
                    Text(stringResource(R.string.browser_root_dir), modifier = Modifier.clickable { onPathClick("") })
                    val parts = folder.split('/').filter { it.isNotEmpty() }
                    parts.forEachIndexed { index, part ->
                        Text(" / ")
                        val path = parts.take(index + 1).joinToString("/")
                        Text(part, modifier = Modifier.clickable { onPathClick(path) }, maxLines = 1)
                    }
                }
            }
        }
    }
}
