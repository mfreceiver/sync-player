package cn.vectory.syncplayer.ui.gesture

import org.junit.Assert.assertEquals
import org.junit.Test

class GestureEdgesTest {
    @Test fun edgesHandleBoundariesAndOverlap() {
        assertEquals(Edge.None, classifyEdge(0f, Float.NaN, 10f, 10f))
        assertEquals(Edge.None, classifyEdge(0f, 0f, 10f, 10f))
        assertEquals(Edge.Left, classifyEdge(10f, 100f, 10f, 10f))
        assertEquals(Edge.Right, classifyEdge(90f, 100f, 10f, 10f))
        assertEquals(Edge.None, classifyEdge(1f, 100f, -1f, -1f))
        assertEquals(Edge.Left, classifyEdge(50f, 100f, 80f, 80f))
        assertEquals(Edge.Right, classifyEdge(60f, 100f, 80f, 80f))
        assertEquals(Edge.None, classifyEdge(70f, 100f, Float.POSITIVE_INFINITY, 0f))
        assertEquals(Edge.None, classifyEdge(30f, 100f, 0f, Float.POSITIVE_INFINITY))
        assertEquals(Edge.None, classifyEdge(10f, 100f, Float.NaN, 10f))
        assertEquals(Edge.None, classifyEdge(90f, 100f, 10f, Float.NaN))
    }
}
