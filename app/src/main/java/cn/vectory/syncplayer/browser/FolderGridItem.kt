package cn.vectory.syncplayer.browser

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.provider.MediaUris
import cn.vectory.syncplayer.ui.components.FolderIcon
import cn.vectory.syncplayer.ui.glass.GlassTokens
import cn.vectory.syncplayer.ui.glass.GlassRole
import cn.vectory.syncplayer.ui.glass.glassSurface
import coil.compose.AsyncImage
import coil.request.ImageRequest

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FolderGridItem(
    folderName: String,
    isSyncBaseDir: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
    videoItemIds: List<Long> = emptyList(),
    gridDensity: Int = 2,
    /** U2-6: descendant file count matching the current filter; 0 hides the "(N)" suffix. */
    descendantCount: Int = 0
) {
    Column(
        modifier = modifier
            .glassSurface(GlassRole.Card, GlassTokens.cardRadius)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            )
            .semantics { contentDescription = folderName }
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(4f / 3f)
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)),
            contentAlignment = Alignment.Center
        ) {
            if (videoItemIds.isNotEmpty()) {
                ThumbnailGrid(
                    videoItemIds = videoItemIds,
                    gridSize = gridDensity
                )
            } else {
                FolderIcon(
                    isSyncBaseDir = isSyncBaseDir,
                    modifier = Modifier.size(40.dp)
                )
            }
        }

        // U2-6: "(N)" descendant count next to the folder name — pure numeric suffix, no string
        // resource. Styling is owned by [folderNameLabel] so the GRID and LIST forms cannot
        // drift. A single AnnotatedString keeps the one-line ellipsis behavior intact.
        Text(
            text = folderNameLabel(folderName, descendantCount),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp)
        )
    }
}

/**
 * U2b: shared folder-name label for the GRID ([FolderGridItem]) and LIST
 * ([cn.vectory.syncplayer.browser.BrowserContent] FolderItem) forms. Appends the pure-numeric
 * descendant-count suffix " (N)" — smaller type (labelSmall) + secondary color
 * (onSurfaceVariant) so it reads as metadata next to the name; [descendantCount] == 0 hides
 * the suffix entirely. Single source of truth: the two forms cannot drift.
 */
@Composable
internal fun folderNameLabel(folderName: String, descendantCount: Int): AnnotatedString {
    if (descendantCount <= 0) return AnnotatedString(folderName)
    return buildAnnotatedString {
        append(folderName)
        withStyle(
            SpanStyle(
                fontSize = MaterialTheme.typography.labelSmall.fontSize,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        ) {
            append(" (${descendantCount})")
        }
    }
}

@Composable
private fun ThumbnailGrid(
    videoItemIds: List<Long>,
    gridSize: Int
) {
    val context = LocalContext.current
    val items = videoItemIds.take(gridSize * gridSize)
    if (items.isEmpty()) return

    val gap = 1.dp
    Column(
        modifier = Modifier.fillMaxSize()
    ) {
        items.chunked(gridSize).forEach { row ->
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                // U2-4b: render only the actual ids of this row — the old `0 until gridSize`
                // loop padded the last row with empty cells, which showed as gray tiles
                // whenever id count % gridSize != 0 (e.g. a single trailing gray square).
                for (id in row) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxSize()
                            .padding(gap)
                    ) {
                        AsyncImage(
                            model = ImageRequest.Builder(context)
                                .data(MediaUris.thumbUri(id))
                                .size(160)
                                .build(),
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop
                        )
                    }
                }
            }
        }
    }
}
