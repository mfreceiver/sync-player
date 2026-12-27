package cn.vectory.syncplayer.ui.glass

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity

private val LocalScaffoldGlassSource = staticCompositionLocalOf<GlassSource?> { null }

/** The chrome samples only the full-screen content layer, never another glass surface. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GlassScaffold(
    modifier: Modifier = Modifier,
    topBar: @Composable () -> Unit,
    bottomBar: @Composable () -> Unit = {},
    snackbarHost: @Composable () -> Unit = {},
    floatingActionButton: @Composable () -> Unit = {},
    headerScroll: GlassHeaderScroll? = null,
    content: @Composable (PaddingValues) -> Unit,
) {
    val source = rememberGlassSource()
    val topInsets = WindowInsets.statusBarsIgnoringVisibility.union(WindowInsets.displayCutout)
        .union(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
    val shadowMargin = with(LocalDensity.current) { 12.dp.toPx() }
    val hidden by remember(headerScroll) {
        derivedStateOf {
            headerScroll != null && headerScroll.offset < 0f && -headerScroll.offset >= headerScroll.travel
        }
    }
    CompositionLocalProvider(LocalScaffoldGlassSource provides source) {
        Scaffold(
            modifier = modifier,
            containerColor = Color.Transparent,
            contentWindowInsets = WindowInsets.safeDrawing.union(WindowInsets.ime),
            floatingActionButton = floatingActionButton,
            snackbarHost = snackbarHost,
            bottomBar = bottomBar,
            topBar = {
                Box(Modifier.fillMaxWidth()) {
                    val tint = MaterialTheme.colorScheme.background
                    Spacer(Modifier.fillMaxWidth().windowInsetsTopHeight(topInsets)
                        .background(Brush.verticalGradient(listOf(tint.copy(alpha = .85f), tint.copy(alpha = .28f)))))
                    Column(Modifier.fillMaxWidth()
                        .onSizeChanged { headerScroll?.travel = it.height + shadowMargin }
                        .graphicsLayer { translationY = headerScroll?.offset ?: 0f }
                        .then(
                            if (hidden) {
                                Modifier.focusProperties { canFocus = false }
                            } else {
                                Modifier
                            }
                        )
                        .windowInsetsPadding(topInsets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                        .padding(horizontal = GlassTokens.gutter, vertical = GlassTokens.gap)
                        .glassSurface(GlassRole.Floating, GlassTokens.islandRadius, source)) { topBar() }
                }
            },
        ) { padding ->
            Box(Modifier.fillMaxSize().glassSource(source).glassCanvas()) { content(padding) }
        }
    }
}

/** Bottom chrome owns its safe area outside the glass silhouette. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GlassBottomBar(content: @Composable RowScope.() -> Unit) {
    val source = LocalScaffoldGlassSource.current
    Box(Modifier.fillMaxWidth().windowInsetsPadding(
        WindowInsets.safeDrawing.union(WindowInsets.ime).only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
    ).padding(horizontal = GlassTokens.gutter, vertical = GlassTokens.gap)
        .glassSurface(GlassRole.Floating, GlassTokens.islandRadius, source)) {
        BottomAppBar(containerColor = Color.Transparent, windowInsets = WindowInsets(0), content = content)
    }
}

@Composable
fun currentGlassSource(): GlassSource? = LocalScaffoldGlassSource.current
