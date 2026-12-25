package cn.vectory.syncplayer.ui.glass

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

/** Each action samples the scaffold directly. Keep the space between actions clear. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GlassActions(content: @Composable () -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().windowInsetsPadding(
            WindowInsets.safeDrawing.union(WindowInsets.ime)
                .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
        ).padding(horizontal = GlassTokens.gutter, vertical = GlassTokens.gap),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        content()
    }
}

@Composable
internal fun GlassAction(
    label: Int,
    icon: ImageVector? = null,
    onClick: () -> Unit,
    danger: Boolean = false,
    secondary: Boolean = false,
    enabled: Boolean = true,
    busy: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val ink = when {
        !enabled -> colors.onSurface.copy(alpha = .38f)
        danger -> colors.error
        secondary -> colors.onSurface
        else -> colors.primary
    }
    val accent = if (secondary || !enabled) Color.Transparent else ink.copy(alpha = .08f)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) .95f else 1f, label = "glassActionPress")
    Row(
        modifier = Modifier.widthIn(min = if (icon == null) 84.dp else 120.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .glassSurface(GlassRole.Floating, GlassTokens.islandRadius, currentGlassSource(), accent)
            .clickable(enabled = enabled, role = Role.Button, interactionSource = interaction, onClick = onClick)
            .heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        if (busy) {
            CircularProgressIndicator(Modifier.size(18.dp), color = colors.primary, strokeWidth = 2.dp)
        } else if (icon != null) {
            Icon(icon, null, tint = ink, modifier = Modifier.size(22.dp))
        }
        Text(stringResource(label), color = ink, style = MaterialTheme.typography.titleMedium)
    }
}
