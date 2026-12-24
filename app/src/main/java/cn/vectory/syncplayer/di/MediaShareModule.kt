package cn.vectory.syncplayer.di

import cn.vectory.syncplayer.browser.FileOperationsUseCase
import android.content.Intent
import javax.inject.Inject
import cn.vectory.syncplayer.ui.util.MediaShareBuilder
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
interface MediaShareModule {
    @Binds
    fun bindMediaShareBuilder(implementation: MediaShareAdapter): MediaShareBuilder
}

class MediaShareAdapter @Inject constructor(private val fileOperations: FileOperationsUseCase) : MediaShareBuilder {
    override suspend fun buildShareIntent(videoItemId: Long): Intent? = fileOperations.buildShareIntent(videoItemId)
}
