package cn.vectory.syncplayer.di

import cn.vectory.syncplayer.browser.UndoDeleteUseCase
import cn.vectory.syncplayer.playback.actions.PlaybackUndo
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Hilt 绑定：查看方（Player / ImageViewer）只依赖 [PlaybackUndo] 契约；
 * 实现仍是 browser 中唯一的 [UndoDeleteUseCase] 单例（全进程唯一 undo 历史 + 待提交硬删除债务）。
 */
@Module
@InstallIn(SingletonComponent::class)
interface PlaybackUndoModule {

    @Binds
    @Singleton
    fun bindPlaybackUndo(impl: UndoDeleteUseCase): PlaybackUndo
}
