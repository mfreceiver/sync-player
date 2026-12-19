package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.storage.DatasetIdSource
import cn.vectory.syncplayer.storage.StorageRef
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * A1 列所有权：[VideoMetadataExtractor] 经 [VideoRepository.updateVideoMetadata] 按列提交，
 * 绝不整行 upsert（不覆盖 star/audioGainDb、不复活被删行）。
 *
 * null 语义（rev-gpt 补充验收）：提取失败 ⇒ 早退不触 DB（既有列值保留）；
 * 提取成功但字段缺失 ⇒ 显式 null 提交（清除陈旧值）。
 *
 * JVM 环境限制：android.jar stub（isReturnDefaultValues）下 MediaMetadataRetriever 全部
 * 返回 null ⇒ 「成功但字段缺失」即本 harness 的可观测形态；提取失败路径以 mockkObject
 * 注入（MediaUris 抛异常）——注入点在生产受保护区内（uri 构造位于 try 内，A1-04），
 * 结果经显式接收 extractAndSave 返回值取得，不依赖 shadow。
 */
class VideoMetadataExtractorTest {

    /** P1-11：datasetId 源桩（构造签名用）。 */
    private val TestDatasetIdSource = DatasetIdSource { "ds-test" }

    private val videoRepository = mockk<VideoRepository>(relaxed = true)
    /** Stage 7c：缩略图写入经端口——extractor 的直接协作者就是 [SyncStoragePort]。 */
    private val storagePort = mockk<SyncStoragePort>(relaxed = true)
    private val context = mockk<android.content.Context>(relaxed = true)

    @Before
    fun setUp() {
        // core-ktx 1.19.1 起 toUri() 对 Uri.parse 结果加非空断言——returnDefaultValues
        // 环境下 stub 返回 null 会抛 NPE 提前退出提取。stub 掉 parse 返回宽松 mock，
        // 与真机「Uri.parse 恒非 null」语义对齐（URI 在本测试中不透明，仅透传 mock）。
        mockkStatic(Uri::class)
        every { Uri.parse(any()) } returns mockk(relaxed = true)
    }

    @After
    fun tearDown() {
        unmockkStatic(Uri::class)
    }

    private fun entity() = VideoItemEntity(
        id = 5L,
        syncRelationId = 1L,
        relativePath = "rel/v.mp4",
        parentPath = "rel",
        fileName = "v.mp4",
        fileSize = 100L,
        // 下载前已有陈旧提取值——列提交不得动它们之外，也验证 null 覆盖语义
        duration = 55L,
        star = 4,
        audioGainDb = 3.5f,
    )

    @Test
    fun `successful extraction commits five video columns and never upserts`() = runTest {
        coEvery { videoRepository.updateVideoMetadata(any(), any(), any(), any(), any(), any()) } returns 1
        val sut = VideoMetadataExtractor(videoRepository, storagePort, TestDatasetIdSource, context)

        val returned = sut.extractAndSave(entity())

        // stub 环境提取「成功但字段全缺失」⇒ 五列全部显式 null（清除陈旧 55L）
        coVerify(exactly = 1) {
            videoRepository.updateVideoMetadata(5L, null, null, null, null, null)
        }
        coVerify(exactly = 0) { videoRepository.upsert(any()) }
        // 返回实体携带提取结果（调用方展示用），不再作为整行写回依据
        assertNull(returned.duration)
        assertNull(returned.width)
        assertEquals(100L, returned.fileSize)
    }

    @Test
    fun `zero-row column update returns input entity without resurrection`() = runTest {
        coEvery { videoRepository.updateVideoMetadata(any(), any(), any(), any(), any(), any()) } returns 0
        val input = entity()
        val sut = VideoMetadataExtractor(videoRepository, storagePort, TestDatasetIdSource, context)

        val returned = sut.extractAndSave(input)

        // 行已消失：不复活、不 upsert，原实体原样返回
        assertSame(input, returned)
        coVerify(exactly = 0) { videoRepository.upsert(any()) }
    }

    @Test
    fun `extraction failure keeps existing row untouched`() = runTest {
        val sut = VideoMetadataExtractor(videoRepository, storagePort, TestDatasetIdSource, context)
        val input = entity()

        // A3（rev-gpt）：作用域内显式接收返回值并断言，verify 在作用域外
        // （mockkObject 块形式退出即自动还原，返回值不经块返回值转递）。
        mockkObject(cn.vectory.syncplayer.provider.MediaUris) {
            every { cn.vectory.syncplayer.provider.MediaUris.mediaUri(any()) } throws RuntimeException("uri boom")
            val returned = sut.extractAndSave(input)
            assertSame(input, returned)
        }

        // 提取失败 ≠ 成功但字段缺失：绝不做任何 DB 写（陈旧 duration=55 保留在库中）
        coVerify(exactly = 0) { videoRepository.updateVideoMetadata(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { videoRepository.upsert(any()) }
    }

    // ------------------------------------------------- 受控 Retriever（A3，rev-gpt）
    // mockkConstructor 拦截生产代码内 `MediaMetadataRetriever().use{...}` 的构造：
    // 创建成功（构造即 mock 实例）、setDataSource 失败、release(=close，use 语义) 恰一次。

    @Test
    fun `setDataSource failure is extraction failure with release exactly once`() = runTest {
        val sut = VideoMetadataExtractor(videoRepository, storagePort, TestDatasetIdSource, context)
        val input = entity()
        // A4（rev-gpt）：mediaUri 返回类型为 Kotlin 非空 Uri——mock 实例而非 null
        val uri = mockk<Uri>()
        mockkConstructor(MediaMetadataRetriever::class)
        try {
            mockkObject(cn.vectory.syncplayer.provider.MediaUris) {
                every { cn.vectory.syncplayer.provider.MediaUris.mediaUri(any()) } returns uri
                every {
                    anyConstructed<MediaMetadataRetriever>()
                        .setDataSource(any<android.content.Context>(), uri)
                } throws IOException("setDataSource failed")

                val returned = sut.extractAndSave(input)

                assertSame(input, returned)
            }
            // 提取失败：零 DB 写
            coVerify(exactly = 0) { videoRepository.updateVideoMetadata(any(), any(), any(), any(), any(), any()) }
            coVerify(exactly = 0) { videoRepository.upsert(any()) }
            // 构造成功（到达 setDataSource 恰一次）+ use 语义下 release 恰一次
            verify(exactly = 1) {
                anyConstructed<MediaMetadataRetriever>()
                    .setDataSource(any<android.content.Context>(), uri)
            }
            verify(exactly = 1) { anyConstructed<MediaMetadataRetriever>().close() }
        } finally {
            unmockkConstructor(MediaMetadataRetriever::class)
        }
    }

    @Test
    fun `cancellation from setDataSource propagates original CE with release exactly once`() = runTest {
        val sut = VideoMetadataExtractor(videoRepository, storagePort, TestDatasetIdSource, context)
        val input = entity()
        val ce = CancellationException("retriever-ce")
        // A4（rev-gpt）：同上——非空 Uri 用 mock 实例
        val uri = mockk<Uri>()
        mockkConstructor(MediaMetadataRetriever::class)
        try {
            mockkObject(cn.vectory.syncplayer.provider.MediaUris) {
                every { cn.vectory.syncplayer.provider.MediaUris.mediaUri(any()) } returns uri
                every {
                    anyConstructed<MediaMetadataRetriever>()
                        .setDataSource(any<android.content.Context>(), uri)
                } throws ce

                val thrown = runCatching { sut.extractAndSave(input) }.exceptionOrNull()

                // CE-first：原异常对象原样传播（不被提取失败分支转换/包裹）
                assertSame(ce, thrown)
            }
            coVerify(exactly = 0) { videoRepository.updateVideoMetadata(any(), any(), any(), any(), any(), any()) }
            coVerify(exactly = 0) { videoRepository.upsert(any()) }
            // use 在异常路径同样 close 恰一次
            verify(exactly = 1) { anyConstructed<MediaMetadataRetriever>().close() }
        } finally {
            unmockkConstructor(MediaMetadataRetriever::class)
        }
    }

    // ------------------------------------------------- P2-10（opus 复审测试 B）
    // 缩略图 scaled 变体回退与局部 OOM best-effort（约定：断言次数/枚举，不断言文案）。

    private fun stubRetrieverBasics(uri: Uri) {
        every { anyConstructed<MediaMetadataRetriever>().setDataSource(any<android.content.Context>(), uri) } returns Unit
        every { anyConstructed<MediaMetadataRetriever>().extractMetadata(any()) } returns null
        every { anyConstructed<MediaMetadataRetriever>().close() } returns Unit
    }

    @Test
    fun `scaled frame null falls back to getFrameAtTime and still writes thumb`() = runTest {
        coEvery { videoRepository.updateVideoMetadata(any(), any(), any(), any(), any(), any()) } returns 1
        // 行是内部卷 READY 行 ⇒ by-id 路径（行为 null 属于 fail-closed 的「不写」，见下方路由用例）。
        coEvery { videoRepository.getById(5L) } returns entity()
        val bitmap = mockk<android.graphics.Bitmap>(relaxed = true)
        val sut = VideoMetadataExtractor(videoRepository, storagePort, TestDatasetIdSource, context)
        val uri = mockk<Uri>()
        mockkConstructor(MediaMetadataRetriever::class)
        try {
            mockkObject(cn.vectory.syncplayer.provider.MediaUris) {
                every { cn.vectory.syncplayer.provider.MediaUris.mediaUri(any()) } returns uri
                stubRetrieverBasics(uri)
                // quirky 设备：scaled 变体返回 null → 应回退全量 getFrameAtTime
                every { anyConstructed<MediaMetadataRetriever>().getScaledFrameAtTime(any(), any(), any(), any()) } returns null
                every { anyConstructed<MediaMetadataRetriever>().getFrameAtTime(any(), any()) } returns bitmap

                sut.extractAndSave(entity())
            }
            // 回退确实被采纳（scaled 一次 + fallback 一次）且缩略图仍落盘
            verify(exactly = 1) { anyConstructed<MediaMetadataRetriever>().getScaledFrameAtTime(any(), any(), any(), any()) }
            verify(exactly = 1) { anyConstructed<MediaMetadataRetriever>().getFrameAtTime(any(), any()) }
            coVerify(exactly = 1) { storagePort.writeThumb(any<Long>(), any<ByteArray>()) }
        } finally {
            unmockkConstructor(MediaMetadataRetriever::class)
        }
    }

    @Test
    fun `scaled frame oom is local best-effort and metadata columns still commit`() = runTest {
        coEvery { videoRepository.updateVideoMetadata(any(), any(), any(), any(), any(), any()) } returns 1
        val sut = VideoMetadataExtractor(videoRepository, storagePort, TestDatasetIdSource, context)
        val uri = mockk<Uri>()
        mockkConstructor(MediaMetadataRetriever::class)
        try {
            mockkObject(cn.vectory.syncplayer.provider.MediaUris) {
                every { cn.vectory.syncplayer.provider.MediaUris.mediaUri(any()) } returns uri
                stubRetrieverBasics(uri)
                every { anyConstructed<MediaMetadataRetriever>().getScaledFrameAtTime(any(), any(), any(), any()) } throws OutOfMemoryError("thumb-decode-oom")

                // 不外抛：局部 OOM 兜底后提取链路照常完成
                val returned = sut.extractAndSave(entity())
                assertEquals(5L, returned.id)
            }
            // 元数据列仍提交（提取 pass 不因缩略图 OOM 失败）
            coVerify(exactly = 1) { videoRepository.updateVideoMetadata(any(), any(), any(), any(), any(), any()) }
            // OOM 不降级到更差的全量分配——fallback 不被调用；缩略图不落盘
            verify(exactly = 0) { anyConstructed<MediaMetadataRetriever>().getFrameAtTime(any(), any()) }
            coVerify(exactly = 0) { storagePort.writeThumb(any<Long>(), any<ByteArray>()) }
        } finally {
            unmockkConstructor(MediaMetadataRetriever::class)
        }
    }

    // ------------------------------------------------- P1-11 / ADR-030 缩略图路由
    // 缩略图按当前已提交 ref 路由，且 fail-closed：by-id 重载写的是内部明文路径，
    // 所以拿不到行 / 外部卷元数据不全时两个重载都不被调用（约定：断言调用次数，不断言文案）。
    // 不是 internal+PLAIN 的组合（未知卷 ID、内部卷非 PLAIN）同样不写——不猜卷归属。

    /** 跑一次会产出缩略图的提取（retriever 返回一张位图）；负责 mockkConstructor 的清理。 */
    private fun thumbnailRouteTest(block: suspend () -> Unit) = runTest {
        mockkConstructor(MediaMetadataRetriever::class)
        try {
            stubRetrieverBasics(cn.vectory.syncplayer.provider.MediaUris.mediaUri(5L))
            every {
                anyConstructed<MediaMetadataRetriever>().getScaledFrameAtTime(any(), any(), any(), any())
            } returns mockk<android.graphics.Bitmap>(relaxed = true)
            block()
        } finally {
            unmockkConstructor(MediaMetadataRetriever::class)
        }
    }

    private fun extractor() = VideoMetadataExtractor(videoRepository, storagePort, TestDatasetIdSource, context)

    /** 外部 SD v2 已提交行（CTR_V2 + iv + generation 齐全）。 */
    private fun externalRow() = entity().copy(
        volumeId = "external:u1",
        storageFormat = "CTR_V2",
        iv = ByteArray(8),
        generation = "g7",
    )

    /** 断言路由结果：by-id 恰 [byId] 次、by-ref 恰 [byRef] 次。 */
    private fun verifyThumbWrites(byId: Int, byRef: Int) {
        coVerify(exactly = byId) { storagePort.writeThumb(any<Long>(), any()) }
        coVerify(exactly = byRef) { storagePort.writeThumb(any<StorageRef>(), any()) }
    }

    /** 在给定行桩下提取一次，断言两个 writeThumb 重载都不被调用。 */
    private suspend fun assertThumbSkipped(stubRow: () -> Unit) {
        stubRow()
        extractor().extractAndSave(entity())
        verifyThumbWrites(byId = 0, byRef = 0)
    }

    @Test
    fun `external ctr v2 row routes thumbnail write through committed ref`() = thumbnailRouteTest {
        coEvery { videoRepository.getById(5L) } returns externalRow()
        val refSlot = slot<StorageRef>()
        coEvery { storagePort.writeThumb(capture(refSlot), any()) } just runs

        extractor().extractAndSave(entity())

        verifyThumbWrites(byId = 0, byRef = 1)
        assertEquals("external:u1", refSlot.captured.volumeId)
        assertEquals("CTR_V2", refSlot.captured.format.name)
        assertEquals("ds-test", refSlot.captured.datasetId)
        assertEquals("g7", refSlot.captured.generation)
    }

    @Test
    fun `internal row keeps by-id thumbnail write`() = thumbnailRouteTest {
        coEvery { videoRepository.getById(5L) } returns entity() // internal / PLAIN

        extractor().extractAndSave(entity())

        verifyThumbWrites(byId = 1, byRef = 0)
    }

    /**
     * by-id 写入的大小上限（`CryptoScheme.THUMB_MAX_PLAIN`）触顶时抛 `IllegalArgumentException`
     * ⇒ 与其它缩略图失败同为局部 best-effort：不外抛，元数据列照常提交（ADR-030）。
     */
    @Test
    fun `oversize thumbnail rejected on the by-id path is a local best-effort miss`() = thumbnailRouteTest {
        coEvery { videoRepository.getById(5L) } returns entity() // internal / PLAIN
        coEvery { storagePort.writeThumb(any<Long>(), any()) } throws IllegalArgumentException("thumb too large")
        coEvery { videoRepository.updateVideoMetadata(any(), any(), any(), any(), any(), any()) } returns 1

        val returned = extractor().extractAndSave(entity())

        assertNull(returned.duration)
        coVerify(exactly = 1) { videoRepository.updateVideoMetadata(any(), any(), any(), any(), any(), any()) }
        coVerify(exactly = 0) { storagePort.writeThumb(any<StorageRef>(), any()) }
    }

    @Test
    fun `missing row skips thumbnail write`() = thumbnailRouteTest {
        assertThumbSkipped { coEvery { videoRepository.getById(5L) } returns null }
    }

    @Test
    fun `unreadable row skips thumbnail write`() = thumbnailRouteTest {
        assertThumbSkipped { coEvery { videoRepository.getById(5L) } throws IOException("row lookup failed") }
    }

    @Test
    fun `external row that is not ctr v2 skips thumbnail write`() = thumbnailRouteTest {
        assertThumbSkipped {
            coEvery { videoRepository.getById(5L) } returns externalRow().copy(storageFormat = "PLAIN")
        }
    }

    @Test
    fun `external row without iv skips thumbnail write`() = thumbnailRouteTest {
        assertThumbSkipped { coEvery { videoRepository.getById(5L) } returns externalRow().copy(iv = null) }
    }

    @Test
    fun `external row without generation skips thumbnail write`() = thumbnailRouteTest {
        assertThumbSkipped { coEvery { videoRepository.getById(5L) } returns externalRow().copy(generation = null) }
    }

    /** 下载占位行（allocatePlaceholder）的真实形态：外部卷 + CTR_V2 + PENDING，无 iv / generation。 */
    @Test
    fun `external pending placeholder row skips thumbnail write`() = thumbnailRouteTest {
        assertThumbSkipped {
            coEvery { videoRepository.getById(5L) } returns entity().copy(
                volumeId = "external:u1",
                storageFormat = "CTR_V2",
                storageState = "PENDING",
            )
        }
    }

    /** 捕获一次提取期间的缩略图跳过日志（android.jar stub 下 Log 为 no-op，须静态 mock）。 */
    private suspend fun thumbSkipLogs(block: suspend () -> Unit): List<String> {
        mockkStatic(Log::class)
        try {
            val messages = mutableListOf<String>()
            every { Log.w(any<String>(), any<String>()) } answers {
                messages += secondArg<String>()
                0
            }
            block()
            return messages.filter { it.startsWith("thumbnail write skipped") }
        } finally {
            unmockkStatic(Log::class)
        }
    }

    /** 跳过日志恰一条，只含行 id 与原因（红线 4：不含 path、fileName、卷 ID）。 */
    private fun assertRouteMismatchLog(logs: List<String>) {
        assertEquals(logs.toString(), 1, logs.size)
        val message = logs.single()
        assertTrue(message, message.contains("id=5"))
        assertTrue(message, message.contains("reason=ROUTE_MISMATCH"))
        assertFalse(message, message.contains("rel/v.mp4"))
        assertFalse(message, message.contains("v.mp4"))
        assertFalse(message, message.contains("usb:odd"))
    }

    /** 未知卷 ID（既非 internal 也非 external:…）不得被当作内部卷写入明文路径。 */
    @Test
    fun `unknown volume id skips thumbnail write instead of the plaintext path`() = thumbnailRouteTest {
        val logs = thumbSkipLogs {
            coEvery {
                videoRepository.getById(5L)
            } returns entity().copy(volumeId = "usb:odd", storageFormat = "PLAIN")
            extractor().extractAndSave(entity())
        }

        verifyThumbWrites(byId = 0, byRef = 0)
        assertRouteMismatchLog(logs)
    }

    /** 内部卷但格式不是 PLAIN：by-id 写的是明文路径，不猜——不写。 */
    @Test
    fun `internal row that is not plain skips thumbnail write`() = thumbnailRouteTest {
        val logs = thumbSkipLogs {
            coEvery { videoRepository.getById(5L) } returns entity().copy(
                storageFormat = "CTR_V2",
                iv = ByteArray(8),
                generation = "g7",
            )
            extractor().extractAndSave(entity())
        }

        verifyThumbWrites(byId = 0, byRef = 0)
        assertRouteMismatchLog(logs)
    }

    /** CE 仍原样传播（行查询处的 CE-first 分支不变）。 */
    @Test
    fun `cancellation from row lookup propagates and writes no thumbnail`() = thumbnailRouteTest {
        val ce = CancellationException("lookup-ce")
        coEvery { videoRepository.getById(5L) } throws ce

        val thrown = runCatching { extractor().extractAndSave(entity()) }.exceptionOrNull()

        assertSame(ce, thrown)
        verifyThumbWrites(byId = 0, byRef = 0)
    }
}
