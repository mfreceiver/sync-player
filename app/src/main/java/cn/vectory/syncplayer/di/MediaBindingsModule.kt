package cn.vectory.syncplayer.di

import cn.vectory.syncplayer.sync.AndroidExifDateReader
import cn.vectory.syncplayer.sync.BitmapDecoder
import cn.vectory.syncplayer.sync.BitmapFactoryDecoder
import cn.vectory.syncplayer.sync.ExifDateReader
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** Hilt 绑定：图像尺寸探测与 EXIF 拍摄时间读取端口。 */
@Module
@InstallIn(SingletonComponent::class)
interface MediaBindingsModule {
    @Binds
    @Singleton
    fun bindBitmapDecoder(impl: BitmapFactoryDecoder): BitmapDecoder

    @Binds
    @Singleton
    fun bindExifDateReader(impl: AndroidExifDateReader): ExifDateReader
}
