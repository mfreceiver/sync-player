package cn.vectory.syncplayer.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import cn.vectory.syncplayer.ui.glass.GlassTokens
import cn.vectory.syncplayer.ui.glass.GlassRole
import cn.vectory.syncplayer.ui.glass.glassSurface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * 详情卡片容器：玻璃材质的容器 + 统一内边距，内容由调用方通过 slot 提供。
 * 本组件不认识任何业务类型，文案由各页面自己拼装后放入。
 *
 * 放在各页面 Scaffold 内容区内（TopAppBar 之下），不得再叠加 statusBarsPadding ——
 * 双倍状态栏间距缺陷见 neon P2-3。
 */
@Composable
fun DetailCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        modifier.fillMaxWidth().glassSurface(GlassRole.Card, GlassTokens.cardRadius)
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        content()
    }
}
