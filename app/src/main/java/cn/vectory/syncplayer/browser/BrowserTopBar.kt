package cn.vectory.syncplayer.browser

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.R

@Composable
internal fun BrowserTopBar(
    folder: String,
    currentRelationId: Long?,
    filterActive: Boolean,
    onSettings: () -> Unit,
    onHome: () -> Unit,
    onTitleClick: () -> Unit,
    onSync: () -> Unit,
    onSearch: () -> Unit,
    onSortFilterClick: () -> Unit,
    sortFilterDropdown: @Composable () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (folder.isEmpty()) {
            IconButton(onClick = onSettings) {
                Icon(Icons.Default.Settings, stringResource(R.string.browser_settings))
            }
        } else {
            IconButton(onClick = onHome) {
                Icon(Icons.Default.Home, stringResource(R.string.browser_root_dir))
            }
        }
        Box(
            Modifier.weight(1f).heightIn(min = 48.dp).clickable(onClick = onTitleClick),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                text = folder.substringAfterLast('/').ifEmpty { stringResource(R.string.browser_app_title) },
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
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
            val activeState = stringResource(R.string.browser_active_filters)
            IconButton(
                onClick = onSortFilterClick,
                modifier = Modifier.semantics { if (filterActive) stateDescription = activeState },
            ) {
                BadgedBox(badge = {
                    if (filterActive) Badge(containerColor = MaterialTheme.colorScheme.primary)
                }) {
                    Icon(Icons.Default.FilterList, stringResource(R.string.browser_sort_filter))
                }
            }
            sortFilterDropdown()
        }
    }
}
