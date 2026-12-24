package cn.vectory.syncplayer.browser

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.dp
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

    @Composable
    fun Bar(snackbarHostState: androidx.compose.material3.SnackbarHostState, source: GlassSource? = null) {
        if (active) FileBatchBar(
            value.selected, visible, items, { value = FileSelection(it).retain(visible) },
            snackbarHostState = snackbarHostState, scopeKey = this, source = source,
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

@Composable
internal fun SelectableFile(
    item: BrowseItem,
    onMenu: () -> Unit,
    grid: Boolean = false,
    enabled: Boolean = true,
    state: FileSelectionUi? = LocalFileSelection.current,
    content: @Composable (onLongPress: () -> Unit, selecting: Boolean) -> Unit,
) {
    val id = item.videoItemId
    if (state == null || id == null || !enabled) {
        content(onMenu, false)
        return
    }
    DisposableEffect(state, id) { onDispose { state.bounds.remove(id) } }
    val surface = if (id in state.value.selected) Modifier.background(MaterialTheme.colorScheme.secondaryContainer)
        else Modifier
    Box(surface.onGloballyPositioned { state.bounds[id] = it.boundsInRoot() }) {
        Box(if (grid || !state.active) Modifier else Modifier.padding(end = 48.dp)) {
            content({ if (state.active) state.toggle(id) else onMenu() }, state.active)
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
