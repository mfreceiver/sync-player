package cn.vectory.syncplayer.di

import cn.vectory.syncplayer.browser.UndoDeleteUseCase
import cn.vectory.syncplayer.playback.actions.PlaybackUndo
import dagger.Binds
import dagger.Module
import io.mockk.mockk
import java.io.DataInputStream
import javax.inject.Singleton
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Hilt 图在 JVM 单测里不会启动（项目没有 @HiltAndroidTest），因此绑定模块按结构校验：
 * 实现类满足契约、模块的安装位置、以及唯一一条 @Binds 的签名与作用域。
 * 全进程必须只有一个 undo 实例（第二个实例会让另一查看方绕过待提交的硬删除）。
 */
class PlaybackUndoBindingTest {

    @Test
    fun `UndoDeleteUseCase built from mocked repositories is a PlaybackUndo`() {
        val useCase = UndoDeleteUseCase(
            fileOps = mockk(),
            playbackRepository = mockk(),
            videoRepository = mockk(),
            context = mockk(relaxed = true)
        )

        assertTrue(PlaybackUndo::class.java.isInstance(useCase))
    }

    @Test
    fun `module is a Hilt module installed in the singleton component`() {
        val module = PlaybackUndoModule::class.java

        assertTrue(module.isAnnotationPresent(Module::class.java))
        val constants = classFileUtf8Constants(module)
        assertTrue("Ldagger/hilt/InstallIn;" in constants)
        assertTrue("Ldagger/hilt/components/SingletonComponent;" in constants)
    }

    @Test
    fun `module declares exactly one singleton Binds method from UndoDeleteUseCase to PlaybackUndo`() {
        val module = PlaybackUndoModule::class.java

        val bindsMethods = module.declaredMethods.filter { it.isAnnotationPresent(Binds::class.java) }

        assertEquals(1, bindsMethods.size)
        val binds = bindsMethods.single()
        assertEquals(PlaybackUndo::class.java, binds.returnType)
        assertEquals(listOf(UndoDeleteUseCase::class.java), binds.parameterTypes.toList())
        assertTrue(binds.isAnnotationPresent(Singleton::class.java))
    }

    /**
     * `@InstallIn` 是 CLASS retention（运行期反射不可见），只能读 class 文件常量池里的
     * UTF-8 常量：注解类型描述符与作为 value 的组件类描述符都以 UTF-8 常量出现。
     */
    private fun classFileUtf8Constants(type: Class<*>): Set<String> {
        val stream = requireNotNull(type.getResourceAsStream("${type.simpleName}.class"))
        return stream.use { raw ->
            val input = DataInputStream(raw)
            input.readInt() // magic 0xCAFEBABE
            input.readUnsignedShort() // minor version
            input.readUnsignedShort() // major version
            val count = input.readUnsignedShort()
            val constants = mutableSetOf<String>()
            var index = 1
            while (index < count) {
                val tag = input.readUnsignedByte()
                val width = CONST_WIDTH[tag] ?: error("unexpected constant pool tag $tag in ${type.name}")
                if (tag == CONST_UTF8) {
                    constants += input.readUTF()
                } else {
                    input.skipBytes(width)
                }
                index += width / 8 + 1 // 8-byte constants occupy two pool slots
            }
            constants
        }
    }

    private companion object {
        const val CONST_UTF8 = 1
        const val CONST_INT = 3
        const val CONST_FLOAT = 4
        const val CONST_LONG = 5
        const val CONST_DOUBLE = 6
        const val CONST_CLASS = 7
        const val CONST_STRING = 8
        const val CONST_FIELDREF = 9
        const val CONST_METHODREF = 10
        const val CONST_INTERFACE_METHODREF = 11
        const val CONST_NAME_AND_TYPE = 12
        const val CONST_METHOD_HANDLE = 15
        const val CONST_METHOD_TYPE = 16
        const val CONST_DYNAMIC = 17
        const val CONST_INVOKE_DYNAMIC = 18
        const val CONST_MODULE = 19
        const val CONST_PACKAGE = 20

        /** Byte width of each constant's payload after its 1-byte tag (UTF-8 carries its own length prefix). */
        val CONST_WIDTH = mapOf(
            CONST_UTF8 to 0,
            CONST_INT to 4,
            CONST_FLOAT to 4,
            CONST_LONG to 8,
            CONST_DOUBLE to 8,
            CONST_CLASS to 2,
            CONST_STRING to 2,
            CONST_FIELDREF to 4,
            CONST_METHODREF to 4,
            CONST_INTERFACE_METHODREF to 4,
            CONST_NAME_AND_TYPE to 4,
            CONST_METHOD_HANDLE to 3,
            CONST_METHOD_TYPE to 2,
            CONST_DYNAMIC to 4,
            CONST_INVOKE_DYNAMIC to 4,
            CONST_MODULE to 2,
            CONST_PACKAGE to 2
        )
    }
}
