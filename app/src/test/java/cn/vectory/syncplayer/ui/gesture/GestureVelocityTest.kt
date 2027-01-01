package cn.vectory.syncplayer.ui.gesture

import org.junit.Assert.assertEquals
import org.junit.Test

class GestureVelocityTest {
    @Test fun finiteThresholdAndClamping() {
        assertEquals(VelocityPx(0f, -100f), filterVelocity(VelocityPx(10f, -200f), 10f, 100f))
        assertEquals(VelocityPx(0f, 0f), filterVelocity(VelocityPx(Float.NaN, Float.POSITIVE_INFINITY), 0f, 100f))
        assertEquals(VelocityPx(0f, 0f), filterVelocity(VelocityPx(2f, -2f), -1f, -1f))
    }
}
