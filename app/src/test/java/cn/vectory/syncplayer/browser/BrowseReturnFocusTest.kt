package cn.vectory.syncplayer.browser

import cn.vectory.syncplayer.data.model.BrowseItem
import cn.vectory.syncplayer.domain.model.MediaKind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BrowseReturnFocusTest {

    private fun folderItem(name: String) = BrowseItem(
        videoItemId = null,
        name = name,
        relativePath = name,
        isDirectory = true,
    )

    private fun otherItem(id: Long, name: String) = BrowseItem(
        videoItemId = id,
        name = name,
        relativePath = name,
        isDirectory = false,
        mediaType = "OTHER",
    )

    private fun imageItem(
        id: Long,
        name: String,
        fileSize: Long = 0L,
        dateTaken: Long? = null,
    ) = BrowseItem(
        videoItemId = id,
        name = name,
        relativePath = name,
        isDirectory = false,
        fileSize = fileSize,
        dateTaken = dateTaken,
        mediaType = "IMAGE",
    )

    private fun videoItem(
        id: Long,
        name: String,
        fileSize: Long = 0L,
        duration: Long? = null,
    ) = BrowseItem(
        videoItemId = id,
        name = name,
        relativePath = name,
        isDirectory = false,
        fileSize = fileSize,
        duration = duration,
        mediaType = "VIDEO",
    )

    @Suppress("LongParameterList")
    private fun target(
        mediaId: Long,
        mediaKind: MediaKind = MediaKind.VIDEO,
        expectedFolder: String = "",
        leftNeighborIds: LongArray = LongArray(0),
        rightNeighborIds: LongArray = LongArray(0),
        fileName: String? = null,
        relativePath: String? = null,
        fileSize: Long? = null,
        duration: Long? = null,
        dateTaken: Long? = null,
    ) = ReturnFocusTarget(
        mediaId = mediaId,
        mediaKind = mediaKind,
        expectedFolder = expectedFolder,
        requestId = "req-1",
        leftNeighborIds = leftNeighborIds,
        rightNeighborIds = rightNeighborIds,
        fileName = fileName,
        relativePath = relativePath,
        fileSize = fileSize,
        duration = duration,
        dateTaken = dateTaken,
    )

    @Test
    fun `resolveReturnTargetIndex returns exact index when media id is present`() {
        val items = listOf(
            folderItem("sub"),
            otherItem(1L, "notes.txt"),
            imageItem(2L, "a.jpg"),
            videoItem(3L, "a.mp4"),
            videoItem(4L, "b.mp4"),
        )
        assertEquals(
            4,
            resolveReturnTargetIndex(
                currentItems = items,
                target = target(mediaId = 4L, mediaKind = MediaKind.VIDEO),
                sortMode = BrowserViewModel.SortMode.FILENAME_ASC,
                preLaunchItem = null,
            ),
        )
    }

    @Test
    fun `resolveReturnTargetIndex ignores directory items even if videoItemId matches`() {
        val fakeDir = BrowseItem(
            videoItemId = 42L,
            name = "dir",
            relativePath = "dir",
            isDirectory = true,
        )
        val items = listOf(fakeDir, videoItem(10L, "only.mp4"))
        assertEquals(
            1,
            resolveReturnTargetIndex(
                currentItems = items,
                target = target(mediaId = 42L, mediaKind = MediaKind.VIDEO),
                sortMode = BrowserViewModel.SortMode.FILENAME_ASC,
                preLaunchItem = null,
            ),
        )
    }

    @Test
    fun `insertionIndexFor handles all six sort modes for videos`() {
        val prefix = listOf(folderItem("dir"), imageItem(100L, "pic.jpg"))
        val v1 = videoItem(1L, "alpha.mp4", fileSize = 100L, duration = 10_000L)
        val v2 = videoItem(2L, "middle.mp4", fileSize = 200L, duration = 20_000L)
        val v3 = videoItem(3L, "omega.mp4", fileSize = 300L, duration = 30_000L)

        fun index(items: List<BrowseItem>, mode: BrowserViewModel.SortMode): Int? =
            BrowseItemBuilder.insertionIndexFor(items, v2, mode, MediaKind.VIDEO)

        // FILENAME_ASC: [dir, pic, alpha, omega] -> middle inserts before omega (index 3)
        assertEquals(3, index(prefix + listOf(v1, v3), BrowserViewModel.SortMode.FILENAME_ASC))
        // FILENAME_DESC: [dir, pic, omega, alpha] -> middle inserts before alpha (index 3)
        assertEquals(3, index(prefix + listOf(v3, v1), BrowserViewModel.SortMode.FILENAME_DESC))
        // FILE_SIZE_ASC: [dir, pic, v1(100), v3(300)] -> v2(200) inserts before v3 (index 3)
        assertEquals(3, index(prefix + listOf(v1, v3), BrowserViewModel.SortMode.FILE_SIZE_ASC))
        // FILE_SIZE_DESC: [dir, pic, v3(300), v1(100)] -> v2(200) inserts before v1 (index 3)
        assertEquals(3, index(prefix + listOf(v3, v1), BrowserViewModel.SortMode.FILE_SIZE_DESC))
        // DURATION_ASC: [dir, pic, v1(10s), v3(30s)] -> v2(20s) inserts before v3 (index 3)
        assertEquals(3, index(prefix + listOf(v1, v3), BrowserViewModel.SortMode.DURATION_ASC))
        // DURATION_DESC: [dir, pic, v3(30s), v1(10s)] -> v2(20s) inserts before v1 (index 3)
        assertEquals(3, index(prefix + listOf(v3, v1), BrowserViewModel.SortMode.DURATION_DESC))
    }

    @Test
    fun `insertionIndexFor inserts at group start, middle and clamped tail for images`() {
        val i1 = imageItem(1L, "a.jpg", fileSize = 100L, dateTaken = 1_000L)
        val i3 = imageItem(3L, "c.jpg", fileSize = 300L, dateTaken = 3_000L)
        val items = listOf(folderItem("dir"), i1, i3, videoItem(9L, "v.mp4"))
        val mode = BrowserViewModel.SortMode.DURATION_ASC

        // Middle insertion by dateTaken ascending -> index 2
        val middle = imageItem(2L, "b.jpg", fileSize = 200L, dateTaken = 2_000L)
        assertEquals(2, BrowseItemBuilder.insertionIndexFor(items, middle, mode, MediaKind.IMAGE))

        // Before first image -> groupStart (index 1)
        val earliest = imageItem(4L, "0.jpg", dateTaken = 500L)
        assertEquals(1, BrowseItemBuilder.insertionIndexFor(items, earliest, mode, MediaKind.IMAGE))

        // After last image -> clamped to groupEnd (index 2, last image; never spills into video group)
        val latest = imageItem(5L, "z.jpg", dateTaken = 9_000L)
        assertEquals(2, BrowseItemBuilder.insertionIndexFor(items, latest, mode, MediaKind.IMAGE))
    }

    @Test
    fun `insertionIndexFor returns null when target media group is empty`() {
        val items = listOf(folderItem("dir"), videoItem(1L, "a.mp4"))
        val removedImage = imageItem(2L, "gone.jpg")
        assertNull(
            BrowseItemBuilder.insertionIndexFor(
                items,
                removedImage,
                BrowserViewModel.SortMode.FILENAME_ASC,
                MediaKind.IMAGE,
            ),
        )
    }

    @Test
    fun `resolveReturnTargetIndex interpolates from preLaunchItem when exact id is gone`() {
        val items = listOf(
            folderItem("dir"),
            videoItem(1L, "a.mp4", fileSize = 100L),
            videoItem(3L, "c.mp4", fileSize = 300L),
        )
        val removed = videoItem(2L, "b.mp4", fileSize = 200L)
        assertEquals(
            2,
            resolveReturnTargetIndex(
                currentItems = items,
                target = target(mediaId = 2L),
                sortMode = BrowserViewModel.SortMode.FILE_SIZE_ASC,
                preLaunchItem = removed,
            ),
        )
    }

    @Test
    fun `resolveReturnTargetIndex uses persisted sort fields after process recreation when preLaunchItem is null`() {
        val videoItems = listOf(
            folderItem("dir"),
            videoItem(1L, "a.mp4", fileSize = 100L, duration = 10_000L),
            videoItem(3L, "c.mp4", fileSize = 300L, duration = 30_000L),
            videoItem(4L, "d.mp4", fileSize = 400L, duration = 40_000L),
        )
        val persistedVideoTarget = target(
            mediaId = 2L,
            mediaKind = MediaKind.VIDEO,
            fileName = "b.mp4",
            relativePath = "b.mp4",
            fileSize = 200L,
            duration = 20_000L,
        )
        assertEquals(
            2,
            resolveReturnTargetIndex(
                currentItems = videoItems,
                target = persistedVideoTarget,
                sortMode = BrowserViewModel.SortMode.DURATION_ASC,
                preLaunchItem = null,
            ),
        )

        val imageItems = listOf(
            folderItem("dir"),
            imageItem(10L, "p1.jpg", fileSize = 100L, dateTaken = 1_000L),
            imageItem(30L, "p3.jpg", fileSize = 300L, dateTaken = 3_000L),
            videoItem(40L, "v.mp4", fileSize = 400L, duration = 40_000L),
        )
        val persistedImageTarget = target(
            mediaId = 20L,
            mediaKind = MediaKind.IMAGE,
            fileName = "p2.jpg",
            relativePath = "p2.jpg",
            fileSize = 200L,
            dateTaken = 2_000L,
        )
        assertEquals(
            2,
            resolveReturnTargetIndex(
                currentItems = imageItems,
                target = persistedImageTarget,
                sortMode = BrowserViewModel.SortMode.DURATION_ASC,
                preLaunchItem = null,
            ),
        )
    }

    @Test
    fun `resolveReturnTargetIndex falls back to right neighbors before left neighbors`() {
        val items = listOf(
            folderItem("dir"),
            videoItem(1L, "a.mp4"),
            videoItem(4L, "d.mp4"),
            videoItem(5L, "e.mp4"),
        )
        val rightFirst = target(
            mediaId = 3L,
            leftNeighborIds = longArrayOf(2L, 1L),
            rightNeighborIds = longArrayOf(99L, 4L, 5L),
        )
        assertEquals(
            2,
            resolveReturnTargetIndex(items, rightFirst, BrowserViewModel.SortMode.FILENAME_ASC, preLaunchItem = null),
        )

        val leftOnly = target(
            mediaId = 3L,
            leftNeighborIds = longArrayOf(2L, 1L),
            rightNeighborIds = longArrayOf(99L),
        )
        assertEquals(
            1,
            resolveReturnTargetIndex(items, leftOnly, BrowserViewModel.SortMode.FILENAME_ASC, preLaunchItem = null),
        )
    }

    @Test
    fun `resolveGroupBoundaryIndex selects video tail or first video for image group`() {
        val itemsWithVideo = listOf(folderItem("dir"), videoItem(10L, "a.mp4"), videoItem(11L, "b.mp4"))
        assertEquals(2, resolveGroupBoundaryIndex(itemsWithVideo, MediaKind.VIDEO))
        assertEquals(1, resolveGroupBoundaryIndex(itemsWithVideo, MediaKind.IMAGE))

        val itemsWithoutVideo = listOf(folderItem("dir"), otherItem(1L, "doc.txt"))
        assertEquals(1, resolveGroupBoundaryIndex(itemsWithoutVideo, MediaKind.IMAGE))
        assertEquals(1, resolveGroupBoundaryIndex(itemsWithoutVideo, MediaKind.VIDEO))

        assertNull(resolveGroupBoundaryIndex(emptyList(), MediaKind.VIDEO))
        assertNull(resolveGroupBoundaryIndex(emptyList(), MediaKind.IMAGE))
    }

    @Test
    fun `buildNeighborWindow extracts reversed left and forward right slices within radius`() {
        val queue = listOf(10L, 20L, 30L, 40L, 50L, 60L)

        val (leftMid, rightMid) = buildNeighborWindow(queue, targetId = 30L, radius = 2)
        assertArrayEquals(longArrayOf(20L, 10L), leftMid)
        assertArrayEquals(longArrayOf(40L, 50L), rightMid)

        val (leftStart, rightStart) = buildNeighborWindow(queue, targetId = 10L, radius = 2)
        assertArrayEquals(LongArray(0), leftStart)
        assertArrayEquals(longArrayOf(20L, 30L), rightStart)

        val (leftEnd, rightEnd) = buildNeighborWindow(queue, targetId = 60L, radius = 2)
        assertArrayEquals(longArrayOf(50L, 40L), leftEnd)
        assertArrayEquals(LongArray(0), rightEnd)

        val (leftMissing, rightMissing) = buildNeighborWindow(queue, targetId = 999L, radius = 2)
        assertArrayEquals(LongArray(0), leftMissing)
        assertArrayEquals(LongArray(0), rightMissing)

        val (leftZero, rightZero) = buildNeighborWindow(queue, targetId = 30L, radius = 0)
        assertArrayEquals(LongArray(0), leftZero)
        assertArrayEquals(LongArray(0), rightZero)
    }

    @Test
    fun `computeCenterScrollDeltaPx handles normal, padded, oversized, and degenerate geometry`() {
        // Viewport [0, 1000], item height 200 -> desiredTop = 400
        assertEquals(
            200f,
            computeCenterScrollDeltaPx(
                viewportStartOffset = 0,
                viewportEndOffset = 1000,
                itemTopOffset = 600,
                itemHeight = 200,
            ),
            0.001f,
        )
        assertEquals(
            -300f,
            computeCenterScrollDeltaPx(
                viewportStartOffset = 0,
                viewportEndOffset = 1000,
                itemTopOffset = 100,
                itemHeight = 200,
            ),
            0.001f,
        )
        // Padded viewport [-100, 900] -> center 400, item height 200 -> desiredTop = 300
        assertEquals(
            50f,
            computeCenterScrollDeltaPx(
                viewportStartOffset = -100,
                viewportEndOffset = 900,
                itemTopOffset = 350,
                itemHeight = 200,
            ),
            0.001f,
        )
        // Oversized item (height >= viewportHeight) -> desiredTop = 0
        assertEquals(
            120f,
            computeCenterScrollDeltaPx(
                viewportStartOffset = 0,
                viewportEndOffset = 800,
                itemTopOffset = 120,
                itemHeight = 900,
            ),
            0.001f,
        )
        // Degenerate zero/negative dimensions -> 0f
        assertEquals(0f, computeCenterScrollDeltaPx(0, 0, 50, 100), 0.001f)
        assertEquals(0f, computeCenterScrollDeltaPx(0, 800, 50, 0), 0.001f)
        assertEquals(0f, computeCenterScrollDeltaPx(100, 50, 50, 100), 0.001f)
    }
}
