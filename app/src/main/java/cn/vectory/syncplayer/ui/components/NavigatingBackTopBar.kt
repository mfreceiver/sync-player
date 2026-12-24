package cn.vectory.syncplayer.ui.components

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import cn.vectory.syncplayer.ui.glass.GlassRole
import cn.vectory.syncplayer.ui.glass.glassSurface
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import cn.vectory.syncplayer.R

/**
 * 带一次性返回守卫的 [TopAppBar]：标题由调用方提供；返回图标至多触发一次 [onBack]，
 * 触发后图标置灰。守卫状态来自 [rememberNavigatingBackState]。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NavigatingBackTopBar(
    title: @Composable () -> Unit,
    state: NavigatingBackState,
    onBack: () -> Unit,
) {
    TopAppBar(
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp).glassSurface(GlassRole.Header),
        colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
        title = title,
        navigationIcon = {
            IconButton(
                onClick = { state.navigateBack(onBack) },
                enabled = !state.isNavigatingBack
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.common_back)
                )
            }
        }
    )
}
