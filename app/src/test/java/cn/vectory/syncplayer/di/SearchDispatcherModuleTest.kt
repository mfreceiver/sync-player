package cn.vectory.syncplayer.di

import cn.vectory.syncplayer.browser.DefaultDispatcher
import javax.inject.Qualifier
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SearchDispatcherModule] 的契约（不经 Hilt 运行时）：provider 挂在 [DefaultDispatcher] 限定符上、无参、
 * 返回 [CoroutineDispatcher]，且返回的是 `Dispatchers.Default`。限定符本身留在 browser 包（feature 包禁止 import di）。
 *
 * 限定符断言落在**精确的 provider 方法**上，并要求它是模块里唯一带该限定符的方法：只在模块级
 * 字符串表里找限定符的话，注解挪到同模块的其他声明后断言依然为真。为此限定符保留期是 RUNTIME，可直接反射。
 */
class SearchDispatcherModuleTest {

    @Test
    fun `provider is annotated with the DefaultDispatcher qualifier`() {
        val provider = SearchDispatcherModule::class.java.getDeclaredMethod("provideDefaultDispatcher")

        assertNotNull("provider 必须带 @DefaultDispatcher", provider.getAnnotation(DefaultDispatcher::class.java))
        assertEquals(
            "限定符只能挂在 provider 上：挂到同模块的其他声明会让注入点静默匹配到错误的绑定",
            listOf("provideDefaultDispatcher"),
            SearchDispatcherModule::class.java.declaredMethods
                .filter { it.getAnnotation(DefaultDispatcher::class.java) != null }
                .map { it.name },
        )
        assertEquals(CoroutineDispatcher::class.java, provider.returnType)
        assertEquals(0, provider.parameterCount)
    }

    @Test
    fun `provider returns the Default dispatcher`() {
        assertSame(
            "provider 必须返回 Dispatchers.Default",
            Dispatchers.Default,
            SearchDispatcherModule.provideDefaultDispatcher(),
        )
    }

    @Test
    fun `qualifier is a javax qualifier so Hilt can match it`() {
        val annotations = DefaultDispatcher::class.java.annotations

        assertTrue(annotations.any { it is Qualifier })
    }
}
