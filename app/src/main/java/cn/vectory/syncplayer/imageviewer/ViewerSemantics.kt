@file:Suppress("MatchingDeclarationName")

package cn.vectory.syncplayer.imageviewer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import cn.vectory.syncplayer.R

/** Actions and content the image viewer exposes to accessibility services for the current window. */
internal data class ViewerSemanticsPolicy(
    val currentFileName: String?,
    val zoomInEnabled: Boolean,
    val zoomOutEnabled: Boolean,
    val previousEnabled: Boolean,
    val nextEnabled: Boolean,
)

internal fun resolveViewerSemanticsPolicy(window: ViewerWindow, scale: Float): ViewerSemanticsPolicy {
    val ready = window.current.isDisplayReady()
    val available = window.availability()
    return ViewerSemanticsPolicy(
        currentFileName = window.current.entity?.fileName,
        zoomInEnabled = ready && scale < ImageViewerZoom.MaxScale,
        zoomOutEnabled = ready && scale > ImageViewerZoom.MinScale,
        previousEnabled = available.previous,
        nextEnabled = available.next,
    )
}

private class ViewerSemanticsLabels(
    val zoomIn: String,
    val zoomOut: String,
    val previous: String,
    val next: String,
    val controls: String,
    val noImage: String,
)

@Composable
internal fun Modifier.viewerSemantics(
    window: ViewerWindow,
    controlsVisible: Boolean,
    scale: () -> Float,
    onToggle: () -> Unit,
    onZoomBy: (Float) -> Unit,
    onTurn: (PageDirection) -> Boolean,
): Modifier {
    val labels = ViewerSemanticsLabels(
        zoomIn = stringResource(R.string.image_viewer_zoom_in),
        zoomOut = stringResource(R.string.image_viewer_zoom_out),
        previous = stringResource(R.string.image_viewer_previous),
        next = stringResource(R.string.image_viewer_next),
        controls = stringResource(
            if (controlsVisible) R.string.image_viewer_hide_controls else R.string.image_viewer_show_controls
        ),
        noImage = stringResource(R.string.image_viewer_no_image),
    )
    val currentScale by rememberUpdatedState(scale)
    val zoomAvailability by remember(window.current.key) {
        derivedStateOf {
            val value = currentScale()
            (value < ImageViewerZoom.MaxScale) to (value > ImageViewerZoom.MinScale)
        }
    }
    val policy = resolveViewerSemanticsPolicy(window, ImageViewerZoom.MinScale).copy(
        zoomInEnabled = window.current.isDisplayReady() && zoomAvailability.first,
        zoomOutEnabled = window.current.isDisplayReady() && zoomAvailability.second,
    )
    return clearAndSetSemantics {
        contentDescription = policy.currentFileName ?: labels.noImage
        onClick(label = labels.controls) {
            onToggle()
            true
        }
        customActions = buildList {
            if (policy.zoomInEnabled) {
                add(CustomAccessibilityAction(labels.zoomIn) {
                    onZoomBy(ImageViewerZoom.AccessibilityFactor)
                    true
                })
            }
            if (policy.zoomOutEnabled) {
                add(CustomAccessibilityAction(labels.zoomOut) {
                    onZoomBy(1f / ImageViewerZoom.AccessibilityFactor)
                    true
                })
            }
            if (policy.previousEnabled) {
                add(CustomAccessibilityAction(labels.previous) { onTurn(PageDirection.Previous) })
            }
            if (policy.nextEnabled) {
                add(CustomAccessibilityAction(labels.next) { onTurn(PageDirection.Next) })
            }
        }
    }
}
