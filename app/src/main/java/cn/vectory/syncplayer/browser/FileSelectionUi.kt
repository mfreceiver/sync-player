package cn.vectory.syncplayer.browser

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import cn.vectory.syncplayer.data.model.BrowseItem
import cn.vectory.syncplayer.ui.glass.GlassSource

internal class FileSelectionUi {
    var value by mutableStateOf(FileSelection<Long>())
    val bounds = mutableMapOf<Long, Rect>()
    var visible by mutableStateOf(emptyList<Long>())
    var active by mutableStateOf(false)
    var items by mutableStateOf(emptyList<BrowseItem>())

    fun clear() { value = FileSelection(); active = false }

    fun start(id: Long? = null) {
        active = true
        if (id != null) toggle(id)
    }

    fun toggle(id: Long) {
        if (id in visible) value = value.toggle(id)
    }

    /**
     * Selection bar. The batch ViewModel is resolved per screen from Hilt unless a host
     * supplies a factory through [LocalBatchViewModelFactory] (tests only).
     */
    @Composable
    fun Bar(snackbarHostState: SnackbarHostState, source: GlassSource? = null) {
        if (active) FileBatchBar(
            value.selected, visible, items, { value = FileSelection(it).retain(visible) },
            viewModel = LocalBatchViewModelFactory.current?.invoke() ?: hiltViewModel(),
            snackbarHostState = snackbarHostState, scopeKey = this, source = source,
            onExit = { clear() },
        )
    }
}

@Composable
internal fun rememberFileSelection(items: List<BrowseItem>, vararg keys: Any?): FileSelectionUi {
    val state = remember(*keys) { FileSelectionUi() }
    val ids = remember(items) { items.mapNotNull { if (it.isDirectory) null else it.videoItemId } }
    LaunchedEffect(state, items, ids) {
        state.items = items
        state.visible = ids
        state.value = state.value.retain(ids)
    }
    return state
}

internal val LocalFileSelection = staticCompositionLocalOf<FileSelectionUi?> { null }

/**
 * Test seam: when set, the selection bar takes its batch ViewModel from here instead of the
 * screen-scoped Hilt one (which needs a Hilt host). Production code never provides it.
 */
internal val LocalBatchViewModelFactory = staticCompositionLocalOf<(() -> FileBatchViewModel?)?> { null }

/** Drag from a checkbox to extend a range. The rest of the surface remains scrollable. */
@Composable
private fun RangeHandle(state: FileSelectionUi, id: Long, modifier: Modifier) {
    var origin by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    Checkbox(
        checked = id in state.value.selected,
        onCheckedChange = { state.toggle(id) },
        modifier = modifier.onGloballyPositioned { origin = it.positionInRoot() }
            .pointerInput(state, id, state.visible) {
                var before = state.value
                var lastEnd: Long? = null
                detectDragGestures(
                    onDragStart = { before = state.value; lastEnd = null },
                    onDragCancel = { state.value = before.retain(state.visible) },
                ) { change, _ ->
                    change.consume()
                    val point = origin + change.position
                    val end = state.bounds.entries.firstOrNull { point in it.value }?.key
                    if (end != null && end != lastEnd) {
                        lastEnd = end
                        state.value = before.selectRange(state.visible, id, end, id !in before.selected)
                    }
                }
            },
    )
}

private val SelectedOutlineWidth = 1.5.dp
private val SelectedOutlineRadius = 12.dp

/**
 * [content] must apply the third lambda argument (a selection-aware semantics modifier) on its
 * own clickable node so accessibility services announce the row and its selected state together.
 */
@Composable
internal fun SelectableFile(
    item: BrowseItem,
    onMenu: () -> Unit,
    grid: Boolean = false,
    enabled: Boolean = true,
    state: FileSelectionUi? = LocalFileSelection.current,
    content: @Composable (onLongPress: () -> Unit, selecting: Boolean, modifier: Modifier) -> Unit,
) {
    val id = item.videoItemId
    if (state == null || id == null || !enabled) {
        content(onMenu, false, Modifier)
        return
    }
    DisposableEffect(state, id) { onDispose { state.bounds.remove(id) } }
    val selected = id in state.value.selected
    val outline = MaterialTheme.colorScheme.primary
    val surface = if (!selected) Modifier
    // Drawn over the unchanged layout: selecting a row never shifts its neighbours.
    else Modifier.background(MaterialTheme.colorScheme.secondaryContainer).drawWithContent {
        drawContent()
        val stroke = SelectedOutlineWidth.toPx()
        val inset = stroke / 2
        drawRoundRect(
            color = outline,
            topLeft = Offset(inset, inset),
            size = Size(size.width - stroke, size.height - stroke),
            cornerRadius = CornerRadius(SelectedOutlineRadius.toPx()),
            style = Stroke(width = stroke),
        )
    }
    val selectionSemantics = if (state.active) Modifier.semantics { this.selected = selected } else Modifier
    Box(surface.onGloballyPositioned { state.bounds[id] = it.boundsInRoot() }) {
        Box(if (grid || !state.active) Modifier else Modifier.padding(end = 48.dp)) {
            content({ if (state.active) state.toggle(id) else onMenu() }, state.active, selectionSemantics)
        }
        val handle = if (grid) {
            Modifier.align(Alignment.TopEnd)
                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f), CircleShape)
        } else Modifier.align(Alignment.CenterEnd)
        if (state.active) {
            RangeHandle(state, id, handle)

        }
    }
}
