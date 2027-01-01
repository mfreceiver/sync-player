package cn.vectory.syncplayer.ui.gesture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AxisResolverTest {
    @Test fun diagonalWaitsThenUsesTiePreference() {
        val policy = GesturePolicy(10f, 20f, 40, 300, null, horizontalOnTie = false)
        val resolver = AxisResolver(policy)
        assertNull(resolver.resolve(PointPx(8f, 8f)))
        assertEquals(Axis.Vertical, resolver.resolve(PointPx(15f, 15f)))
        assertEquals(Axis.Horizontal, resolver.resolve(PointPx(20f, 2f)))
        assertEquals(Axis.Vertical, resolver.resolve(PointPx(2f, 20f)))
        assertNull(resolver.resolve(PointPx(10f, 0f)))
    }
}
