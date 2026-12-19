package cn.vectory.syncplayer.storage

import cn.vectory.syncplayer.crypto.CryptoScheme
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException

class MediaFileStoreTest {

    private lateinit var rootDir: File
    private lateinit var storagePaths: StoragePaths
    private lateinit var store: MediaFileStore

    @Before
    fun setup() {
        rootDir = File(System.getProperty("java.io.tmpdir"), "media-store-test-${System.nanoTime()}")
        rootDir.mkdirs()
        val context = mockk<android.content.Context>()
        every { context.filesDir } returns File(rootDir, "files")
        storagePaths = StoragePaths(context)
        store = MediaFileStore(storagePaths, Dispatchers.Unconfined)
    }

    @After
    fun cleanup() {
        rootDir.walkBottomUp().forEach {
            it.setReadable(true, false)
            it.setWritable(true, false)
            it.setExecutable(true, false)
        }
        rootDir.deleteRecursively()
    }

    @Test
    fun `checkExistence returns EXISTS when media file exists on disk`() = runTest {
        val id = 42L
        val file = store.mediaFile(id)
        file.parentFile?.mkdirs()
        file.writeBytes(byteArrayOf(1, 2, 3))

        val result = store.checkExistence(id)

        assertEquals(MediaExistence.EXISTS, result)
        assertTrue(store.existsStrict(id))
    }

    @Test
    fun `checkExistence returns NOT_FOUND when media file is missing`() = runTest {
        val id = 99L

        val result = store.checkExistence(id)

        assertEquals(MediaExistence.NOT_FOUND, result)
        assertFalse(store.existsStrict(id))
    }

    @Test
    fun `checkThumbExistence returns EXISTS when thumb file exists on disk`() = runTest {
        val id = 42L
        val thumb = store.thumbFile(id)
        thumb.parentFile?.mkdirs()
        thumb.writeBytes(byteArrayOf(4, 5, 6))

        val result = store.checkThumbExistence(id)

        assertEquals(MediaExistence.EXISTS, result)
        assertTrue(store.thumbExistsStrict(id))
    }

    @Test
    fun `checkThumbExistence returns NOT_FOUND when thumb file is missing`() = runTest {
        val id = 99L

        val result = store.checkThumbExistence(id)

        assertEquals(MediaExistence.NOT_FOUND, result)
        assertFalse(store.thumbExistsStrict(id))
    }

    // ---- by-id 缩略图写入：大小上限 + tmp→rename（与按 ref 重载共用同一段实现）----

    private fun tmpThumb(id: Long): File = File(store.thumbFile(id).path + MediaPaths.TMP_SUFFIX)

    @Test
    fun `writeThumb by id lands at thumbFile with no tmp residue`() = runTest {
        val bytes = ByteArray(4096) { (it % 251).toByte() }

        store.writeThumb(42L, bytes)

        assertArrayEquals(bytes, store.thumbFile(42L).readBytes())
        assertFalse("tmp must be renamed away", tmpThumb(42L).exists())
        assertEquals(MediaExistence.EXISTS, store.checkThumbExistence(42L))
    }

    @Test
    fun `writeThumb by id replaces an existing thumbnail with no tmp residue`() = runTest {
        store.writeThumb(42L, byteArrayOf(1, 2, 3))
        val bytes = ByteArray(2048) { 9 }

        store.writeThumb(42L, bytes)

        assertArrayEquals(bytes, store.thumbFile(42L).readBytes())
        assertFalse(tmpThumb(42L).exists())
    }

    @Test
    fun `writeThumb by id failure leaves the existing thumbnail untouched`() = runTest {
        val original = byteArrayOf(5, 6, 7)
        store.writeThumb(42L, original)
        // 占住 tmp 路径（目录不能当文件打开）⇒ 写入阶段必然失败，与运行用户无关。
        assertTrue(tmpThumb(42L).mkdirs())

        try {
            store.writeThumb(42L, byteArrayOf(8, 8, 8, 8))
            fail("writeThumb must throw when the tmp file cannot be opened")
        } catch (e: IOException) {
            // 打开的是 tmp 路径：final 在整段写成功之前不被触碰
            assertTrue("unexpected failure: $e", e.message.orEmpty().contains(tmpThumb(42L).path))
        }

        assertArrayEquals(original, store.thumbFile(42L).readBytes())
    }

    @Test
    fun `writeThumb by id rejects an oversize payload before touching disk`() = runTest {
        try {
            store.writeThumb(42L, ByteArray(CryptoScheme.THUMB_MAX_PLAIN + 1))
            fail("writeThumb must reject a payload above THUMB_MAX_PLAIN")
        } catch (e: IllegalArgumentException) {
            // 与按 ref 重载同一条规则、同一个文案（CryptoScheme.THUMB_MAX_PLAIN）
            assertEquals("thumb too large", e.message)
        }

        assertEquals(MediaExistence.NOT_FOUND, store.checkThumbExistence(42L))
        assertFalse(tmpThumb(42L).exists())
    }

    @Test
    fun `writeThumb by id throws and removes the tmp file when the final rename does not happen`() = runTest {
        // 占住 final 路径：同目录 rename（文件 → 非空目录）必然失败、与运行用户无关，
        // tmp 留在原地。
        val final = store.thumbFile(42L)
        assertTrue(final.mkdirs())
        File(final, "occupied").writeBytes(byteArrayOf(1))

        val thrown = try {
            store.writeThumb(42L, byteArrayOf(8, 8, 8, 8))
            null
        } catch (e: Throwable) {
            e
        }

        assertTrue(
            "rename did not happen: must throw IOException (thrown=$thrown, tmp left=${tmpThumb(42L).exists()})",
            thrown is IOException
        )
        val text = "${thrown?.message} $thrown"
        assertFalse("the failure must not carry a path: $text", text.contains(rootDir.path))
        assertFalse("the failure must not carry a path: $text", text.contains(MediaPaths.thumbRelPath(42L)))
        // 既有 final 原样；无 tmp 残留
        assertArrayEquals(byteArrayOf(1), File(final, "occupied").readBytes())
        assertFalse("tmp must be removed after the failed rename", tmpThumb(42L).exists())
    }

    @Test
    fun `checkExistence returns IO_ERROR when attributeReader throws AccessDeniedException`() = runTest {
        val id = 101L
        store.attributeReader = { throw AccessDeniedException(it.path, null, "Permission denied") }

        val result = store.checkExistence(id)

        assertTrue("Expected IO_ERROR, got $result", result is MediaExistence.IO_ERROR)
        assertEquals("AccessDeniedException", (result as MediaExistence.IO_ERROR).reason)
    }

    @Test
    fun `checkExistence returns IO_ERROR when attributeReader throws FileSystemException`() = runTest {
        val id = 102L
        store.attributeReader = { throw FileSystemException(it.path, null, "Mount failure") }

        val result = store.checkExistence(id)

        assertTrue("Expected IO_ERROR, got $result", result is MediaExistence.IO_ERROR)
        assertEquals("FileSystemException", (result as MediaExistence.IO_ERROR).reason)
    }

    @Test
    fun `existsStrict throws IOException when attributeReader encounters access or mount errors`() = runTest {
        val id = 103L
        store.attributeReader = { throw AccessDeniedException(it.path, null, "Permission denied") }

        try {
            store.existsStrict(id)
            fail("existsStrict must throw on AccessDeniedException")
        } catch (e: AccessDeniedException) {
            // Success
        }
    }

    @Test
    fun `checkExistence propagates CancellationException immediately`() = runTest {
        val id = 104L
        store.attributeReader = { throw CancellationException("cancel probe") }

        try {
            store.checkExistence(id)
            fail("checkExistence must rethrow CancellationException")
        } catch (e: CancellationException) {
            assertEquals("cancel probe", e.message)
        }
    }

    @Test
    fun `real filesystem permission denied reports IO_ERROR instead of NOT_FOUND`() = runTest {
        val id = 105L
        val file = store.mediaFile(id)
        val parent = file.parentFile!!
        parent.mkdirs()
        file.writeBytes(byteArrayOf(1, 2, 3))

        // Strip read/execute permissions from the parent directory
        val unexecutable = parent.setExecutable(false, false)
        val unreadable = parent.setReadable(false, false)

        if (unexecutable && unreadable) {
            // chmod 在 root（CI 容器默认用户）下返回成功，但 CAP_DAC_OVERRIDE 绕过 DAC 检查，
            // 永不产生 EACCES —— 权限模型在该环境下不可强制，EACCES 路径无法复现。
            // assumeTrue → 测试计为 skipped 而非 failed；EACCES→IO_ERROR 的映射逻辑
            // 已由上方 attributeReader 注入式测试覆盖。
            assumeTrue(
                "EACCES not enforceable (running as root/privileged); skipping real-FS probe",
                !parent.canRead()
            )
            try {
                val result = store.checkExistence(id)
                assertTrue(
                    "Permission denied must produce IO_ERROR, never NOT_FOUND (got $result)",
                    result is MediaExistence.IO_ERROR
                )
            } finally {
                parent.setReadable(true, false)
                parent.setExecutable(true, false)
            }
        }
    }
}
