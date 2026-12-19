package cn.vectory.syncplayer

import cn.vectory.syncplayer.sync.SyncStoragePort
import java.lang.reflect.ParameterizedType
import javax.inject.Provider
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncPlayerAppInjectionTest {
    @Test
    fun startupInjectsVolumeRestorationWithoutMediaResetDependencies() {
        val fields = SyncPlayerApp::class.java.declaredFields.associateBy { it.name }
        val type = fields.getValue("syncStoragePort").genericType as ParameterizedType
        assertEquals(Provider::class.java, type.rawType)
        assertEquals(SyncStoragePort::class.java, type.actualTypeArguments.single())
        assertEquals(0, fields.keys.count { it == "syncEngine" || it == "mediaFileStore" })
    }
}
