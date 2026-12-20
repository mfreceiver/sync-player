package cn.vectory.syncplayer.sync

import android.graphics.Bitmap
import android.graphics.Color
import androidx.exifinterface.media.ExifInterface
import cn.vectory.syncplayer.NoOpTestApp
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * [BitmapFactoryDecoder] 的 EXIF 方向转正（Robolectric NATIVE 图形：真实 BitmapFactory / Matrix）。
 * 源图 2×2（行优先）R G / B Y——四个不同颜色，8 种方向两两可区分；
 * 期望值按 EXIF Orientation 定义逐项推导（与 Coil / Glide 的映射一致）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BitmapFactoryDecoderTest {

    private val sut = BitmapFactoryDecoder()

    @Test
    fun `applies all eight exif orientations`() {
        val png = sourcePng()
        val expected = mapOf(
            ExifInterface.ORIENTATION_NORMAL to "R G B Y",
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL to "G R Y B",
            ExifInterface.ORIENTATION_ROTATE_180 to "Y B G R",
            ExifInterface.ORIENTATION_FLIP_VERTICAL to "B Y R G",
            ExifInterface.ORIENTATION_TRANSPOSE to "R B G Y",
            ExifInterface.ORIENTATION_ROTATE_90 to "B R Y G",
            ExifInterface.ORIENTATION_TRANSVERSE to "Y G B R",
            ExifInterface.ORIENTATION_ROTATE_270 to "G Y R B",
        )

        expected.forEach { (orientation, pixels) ->
            val decoded = sut.decodeSampled(ByteArrayInputStream(png), 1, orientation)
            assertEquals("orientation=$orientation", pixels, rowMajor(decoded!!))
        }
    }

    /** 未定义 / 未知方向不变换：像素与 NORMAL 一致。 */
    @Test
    fun `unknown orientation leaves pixels untouched`() {
        val png = sourcePng()

        val decoded = sut.decodeSampled(ByteArrayInputStream(png), 1, 0)

        assertEquals("R G B Y", rowMajor(decoded!!))
    }

    /** 先按存储轴降采样、再转正：4×8 源 × sampleSize 2 × 方向 90 ⇒ 4×2（显示宽高）。 */
    @Test
    fun `sampled thumbnail keeps display dimensions after rotation`() {
        val png = solidPng(width = 4, height = 8)

        val decoded = sut.decodeSampled(ByteArrayInputStream(png), 2, ExifInterface.ORIENTATION_ROTATE_90)

        assertEquals(4, decoded!!.width)
        assertEquals(2, decoded.height)
    }

    /** 损坏数据返回 null（与 BitmapFactory 语义一致）。 */
    @Test
    fun `undecodable data returns null`() {
        assertNull(sut.decodeSampled(ByteArrayInputStream(ByteArray(0)), 1, ExifInterface.ORIENTATION_ROTATE_90))
    }

    /** 源图 2×2（行优先）：R G / B Y。 */
    private fun sourcePng(): ByteArray {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        bitmap.setPixel(0, 0, RED)
        bitmap.setPixel(1, 0, GREEN)
        bitmap.setPixel(0, 1, BLUE)
        bitmap.setPixel(1, 1, YELLOW)
        return png(bitmap)
    }

    private fun solidPng(width: Int, height: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(RED)
        return png(bitmap)
    }

    private fun png(bitmap: Bitmap): ByteArray =
        ByteArrayOutputStream().apply { bitmap.compress(Bitmap.CompressFormat.PNG, 100, this) }.toByteArray()

    /** 行优先像素串（像素间以空格分隔），非四色之一记 `?`。 */
    private fun rowMajor(bitmap: Bitmap): String = (0 until bitmap.height).joinToString(" ") { y ->
        (0 until bitmap.width).joinToString(" ") { x ->
            when (bitmap.getPixel(x, y)) {
                RED -> "R"
                GREEN -> "G"
                BLUE -> "B"
                YELLOW -> "Y"
                else -> "?"
            }
        }
    }

    private companion object {
        val RED = Color.rgb(255, 0, 0)
        val GREEN = Color.rgb(0, 255, 0)
        val BLUE = Color.rgb(0, 0, 255)
        val YELLOW = Color.rgb(255, 255, 0)
    }
}
