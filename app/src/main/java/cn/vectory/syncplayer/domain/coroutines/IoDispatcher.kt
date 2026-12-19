package cn.vectory.syncplayer.domain.coroutines

import javax.inject.Qualifier

/**
 * Qualifier 标记 IO dispatcher，用于 Hilt 注入。
 * 生产环境提供 [kotlinx.coroutines.Dispatchers.IO]，测试提供 [kotlinx.coroutines.test.StandardTestDispatcher]。
 */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class IoDispatcher
