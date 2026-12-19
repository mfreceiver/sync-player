package cn.vectory.syncplayer.browser

import cn.vectory.syncplayer.browser.BrowserViewModel.BrowseFilter
import cn.vectory.syncplayer.browser.BrowserViewModel.BrowseMode
import cn.vectory.syncplayer.browser.BrowserViewModel.SortMode
import cn.vectory.syncplayer.browser.BrowserViewModel.StarFilterMode
import cn.vectory.syncplayer.data.local.dao.VideoItemDao.FlatItemWithPlayback
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.BrowseItem
import cn.vectory.syncplayer.domain.model.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

/**
 * Pure builder tests for browse file ordering. Fixtures check group placement,
 * path and ID sequences, duplicate-path representatives and input permutations.
 * The contract is in docs/specs/conventions.md under Browse 排序约定.
 */
class BrowseSortOrderTest {

    /** One media row: id + path identify it; bytes / duration / taken feed the size and time axes. */
    private data class Row(
        val id: Long,
        val path: String,
        val bytes: Long = 0L,
        val duration: Long? = null,
        val taken: Long? = null,
        /** Persisted `video_item.mediaType`; defaults to what the file extension says. */
        val kind: String = MediaKind.fromFileName(path.substringAfterLast('/')).name
    )

    private val ascendingModes = listOf(
        SortMode.FILENAME_ASC,
        SortMode.DURATION_ASC,
        SortMode.FILE_SIZE_ASC
    )

    private val descendingModes = listOf(
        SortMode.FILENAME_DESC,
        SortMode.DURATION_DESC,
        SortMode.FILE_SIZE_DESC
    )

    private val axisPairs = listOf(
        SortMode.FILENAME_ASC to SortMode.FILENAME_DESC,
        SortMode.DURATION_ASC to SortMode.DURATION_DESC,
        SortMode.FILE_SIZE_ASC to SortMode.FILE_SIZE_DESC
    )

    // ===================================================================================
    // Helpers supplying flat rows or directory rows directly to the builder
    // ===================================================================================

    private fun flatRow(row: Row): FlatItemWithPlayback = FlatItemWithPlayback(
        id = row.id,
        fileName = row.path.substringAfterLast('/'),
        relativePath = row.path,
        fileSize = row.bytes,
        duration = row.duration,
        width = null,
        height = null,
        bitrate = null,
        frameRate = null,
        audioGainDb = null,
        star = 0,
        mediaType = row.kind,
        dateTaken = row.taken,
        playbackPosition = 0L,
        playbackDuration = 0L,
        isCompleted = false,
        isTrashed = false
    )

    private fun entity(row: Row): VideoItemEntity = VideoItemEntity(
        id = row.id,
        relativePath = row.path,
        parentPath = row.path.substringBeforeLast('/', ""),
        fileName = row.path.substringAfterLast('/'),
        fileSize = row.bytes,
        duration = row.duration,
        mediaType = row.kind,
        dateTaken = row.taken
    )

    private fun build(
        rows: List<Row>,
        mode: SortMode,
        browseMode: BrowseMode,
        folder: String = "",
        subFolders: List<String> = emptyList()
    ): List<BrowseItem> = BrowseItemBuilder.build(
        BrowseItemBuilder.Input(
            folder = folder,
            sortMode = mode,
            filter = BrowseFilter.ALL,
            starMode = StarFilterMode.OFF,
            starValue = 0,
            browseMode = browseMode,
            flatTotalCount = rows.size,
            flatItems = if (browseMode == BrowseMode.FILE) rows.map(::flatRow) else emptyList(),
            subFolders = if (browseMode == BrowseMode.DIRECTORY) subFolders else emptyList(),
            itemsInFolder = if (browseMode == BrowseMode.DIRECTORY) rows.map(::entity) else emptyList(),
            childVideoStats = emptyList(),
            descendantVideoStats = emptyList(),
            descendantFilterStats = emptyList(),
            folderHasSubDirs = emptyMap(),
            records = emptyList(),
            baseDirSet = emptySet()
        )
    ).items

    private fun filePaths(rows: List<Row>, mode: SortMode): List<String> =
        build(rows, mode, BrowseMode.FILE).map { it.relativePath }

    private fun fileIds(rows: List<Row>, mode: SortMode): List<Long> =
        build(rows, mode, BrowseMode.FILE).map { requireNotNull(it.videoItemId) }

    private fun directoryIds(rows: List<Row>, mode: SortMode, folder: String): List<Long> =
        build(rows, mode, BrowseMode.DIRECTORY, folder).map { requireNotNull(it.videoItemId) }

    private fun ids(spec: String): List<Long> = spec.split(" ").map { it.toLong() }

    // ===================================================================================
    // R-E / D1 — the three file groups in flat mode
    // ===================================================================================

    @Test
    fun `flat list is grouped other files images videos in every sort mode`() {
        val rows = listOf(
            Row(1, "docs/readme.txt", bytes = 100),
            Row(2, "notes.nfo", bytes = 3),
            Row(3, "pic10.jpg", bytes = 20, taken = 1700),
            Row(4, "pic2.jpg", bytes = 20, taken = 1700),
            Row(5, "none.jpg", bytes = 10),
            Row(6, "clip.mp4", bytes = 50, duration = 300),
            Row(7, "movie.mkv", bytes = 5),
            Row(8, "film.mp4", bytes = 50, duration = 100),
            Row(9, "apps/readme.txt", bytes = 7)
        )
        // Each descending mode strictly reverses every file group of its ascending counterpart
        // while keeping group order fixed: other files -> images -> videos.
        // Time uses dateTaken for images and duration for videos.
        val expected = mapOf(
            SortMode.FILENAME_ASC to "2 9 1 5 4 3 6 8 7",
            SortMode.FILENAME_DESC to "1 9 2 3 4 5 7 8 6",
            SortMode.DURATION_ASC to "2 9 1 5 4 3 7 8 6",
            SortMode.DURATION_DESC to "1 9 2 3 4 5 6 8 7",
            SortMode.FILE_SIZE_ASC to "2 9 1 5 4 3 7 6 8",
            SortMode.FILE_SIZE_DESC to "1 9 2 3 4 5 8 6 7"
        )
        expected.forEach { (mode, spec) ->
            assertEquals(mode.name, ids(spec), fileIds(rows, mode))
        }
        axisPairs.forEach { (asc, desc) ->
            val ascIds = fileIds(rows, asc)
            val descIds = fileIds(rows, desc)
            val perGroupReversed = ascIds.subList(0, 3).reversed() +
                ascIds.subList(3, 6).reversed() +
                ascIds.subList(6, 9).reversed()
            assertEquals("$asc vs $desc strict per-group reversal", perGroupReversed, descIds)
        }
    }

    // ===================================================================================
    // R-D — reorder the input while keeping its rows and IDs fixed
    // ===================================================================================

    @Test
    fun `flat order does not depend on the DAO row order`() {
        val rows = listOf(
            Row(1, "b/photo.jpg", bytes = 10, taken = 100),
            Row(2, "a/photo.jpg", bytes = 10, taken = 100),
            Row(3, "c/photo.jpg", bytes = 10, taken = 100),
            Row(4, "x/clip.mp4", bytes = 10, duration = 50),
            Row(5, "w/clip.mp4", bytes = 10, duration = 50),
            Row(6, "d/photo.jpg", bytes = 10, taken = 100),
            Row(7, "e/readme.txt", bytes = 10),
            Row(8, "f/readme.txt", bytes = 10)
        )
        // Within each group the numeric keys and names tie, so paths decide: ASC in ascending
        // modes and DESC in descending modes.
        val ascGrouped =
            "e/readme.txt f/readme.txt a/photo.jpg b/photo.jpg c/photo.jpg d/photo.jpg w/clip.mp4 x/clip.mp4"
        val descGrouped =
            "f/readme.txt e/readme.txt d/photo.jpg c/photo.jpg b/photo.jpg a/photo.jpg x/clip.mp4 w/clip.mp4"
        val expected = mapOf(
            SortMode.FILENAME_ASC to ascGrouped,
            SortMode.FILENAME_DESC to descGrouped,
            SortMode.DURATION_ASC to ascGrouped,
            SortMode.DURATION_DESC to descGrouped,
            SortMode.FILE_SIZE_ASC to ascGrouped,
            SortMode.FILE_SIZE_DESC to descGrouped
        )
        val listings = listOf(rows, rows.asReversed(), rows.shuffled(Random(3)), rows.shuffled(Random(11)))
        expected.forEach { (mode, spec) ->
            val paths = spec.split(" ")
            listings.forEachIndexed { index, listing ->
                assertEquals("$mode listing $index", paths, filePaths(listing, mode))
            }
        }
    }

    @Test
    fun `flat filename desc reverses each media group across folders`() {
        // Paths distinguish equal names in different folders. IDs distinguish the two rows at a/photo.jpg.
        val rows = listOf(
            Row(1, "b/photo.jpg", bytes = 10, taken = 100),
            Row(2, "a/photo.jpg", bytes = 10, taken = 100),
            Row(3, "z/same.mp4", bytes = 10, duration = 50),
            Row(4, "y/same.mp4", bytes = 10, duration = 50),
            Row(5, "c/alpha.jpg", bytes = 10, taken = 100),
            Row(6, "x/beta.mp4", bytes = 10, duration = 50),
            Row(7, "a/photo.jpg", bytes = 10, taken = 100) // same path as row 2, different id
        )
        val asc = listOf(5L, 2L, 7L, 1L, 6L, 4L, 3L)
        // DESC is the strict reversal of ASC inside each group; the group positions themselves
        // never flip (D1), so the videos do not jump ahead of the images.
        val desc = listOf(1L, 7L, 2L, 5L, 3L, 4L, 6L)
        assertEquals(asc, fileIds(rows, SortMode.FILENAME_ASC))
        assertEquals(desc, fileIds(rows, SortMode.FILENAME_DESC))
        assertEquals("images then videos, each group strictly reversed",
            asc.take(4).reversed() + asc.drop(4).reversed(), desc)
        assertEquals(asc, fileIds(rows.asReversed(), SortMode.FILENAME_ASC))
        assertEquals(desc, fileIds(rows.asReversed(), SortMode.FILENAME_DESC))
    }

    @Test
    fun `directory order does not depend on the DAO row order`() {
        val rows = listOf(
            Row(1, "set/b.mp4", bytes = 100, duration = 20),
            Row(2, "set/a.mp4", bytes = 100, duration = 30),
            Row(3, "set/c.jpg", bytes = 100, taken = 5),
            Row(4, "set/d.jpg", bytes = 100, taken = 5),
            Row(5, "set/dup.mp4", bytes = 100, duration = 10),
            Row(6, "set/dup.mp4", bytes = 100, duration = 10) // same path twice, different id
        )
        val expected = mapOf(
            SortMode.FILENAME_ASC to "3 4 2 1 5",
            SortMode.FILENAME_DESC to "4 3 6 1 2", // reversed list keeps the other dup row
            SortMode.DURATION_ASC to "3 4 5 1 2",
            SortMode.DURATION_DESC to "4 3 2 1 6",
            SortMode.FILE_SIZE_ASC to "3 4 2 1 5",
            SortMode.FILE_SIZE_DESC to "4 3 6 1 2"
        )
        val listings = listOf(rows, rows.asReversed(), rows.shuffled(Random(5)))
        expected.forEach { (mode, spec) ->
            val ids = ids(spec)
            listings.forEachIndexed { index, listing ->
                assertEquals("$mode listing $index", ids, directoryIds(listing, mode, "set"))
            }
        }
    }

    // ===================================================================================
    // R-B / R-C / R-F — the value rules, on both axes and in both modes
    // ===================================================================================

    @Test
    fun `missing zero and negative time values keep their class in both directions and modes`() {
        val rows = listOf(
            Row(1, "set/z-missing.jpg"),
            Row(2, "set/a-missing.jpg"),
            Row(3, "set/zero.jpg", taken = 0),
            Row(4, "set/neg.jpg", taken = -1000),
            Row(5, "set/b-zero.jpg", taken = 0),
            Row(6, "set/pos.jpg", taken = 5000),
            Row(7, "set/v-null.mp4"),
            Row(8, "set/v-zero.mp4", duration = 0),
            Row(9, "set/v-pos.mp4", duration = 100)
        )
        // ASC: missing -> negative -> zero -> positive. DESC strictly reverses each media group,
        // so tied missing values and tied zeros reverse as well instead of being merged.
        val asc = listOf(2L, 1L, 4L, 5L, 3L, 6L, 7L, 8L, 9L)
        val desc = listOf(6L, 3L, 5L, 4L, 1L, 2L, 9L, 8L, 7L)
        assertEquals(asc.take(6).reversed() + asc.drop(6).reversed(), desc)
        assertEquals(asc, fileIds(rows, SortMode.DURATION_ASC))
        assertEquals(desc, fileIds(rows, SortMode.DURATION_DESC))
        assertEquals(asc, directoryIds(rows, SortMode.DURATION_ASC, "set"))
        assertEquals(desc, directoryIds(rows, SortMode.DURATION_DESC, "set"))
    }

    @Test
    fun `tied rows follow natural filename asc in ascending modes and desc in descending modes`() {
        // ids and listing order both put the "10" rows first: only the natural name may decide.
        val rows = listOf(
            Row(1, "set/pic10.jpg", bytes = 20, taken = 100),
            Row(2, "set/pic2.jpg", bytes = 20, taken = 100),
            Row(3, "set/clip10.mp4", bytes = 20, duration = 100),
            Row(4, "set/clip2.mp4", bytes = 20, duration = 100)
        )
        ascendingModes.forEach { mode ->
            assertEquals(mode.name, listOf(2L, 1L, 4L, 3L), fileIds(rows, mode))
            assertEquals(mode.name, listOf(2L, 1L, 4L, 3L), directoryIds(rows, mode, "set"))
        }
        // Every descending mode strictly reverses each group: pic10 before pic2, clip10 before
        // clip2, while images still precede videos.
        val descPaths = listOf("set/pic10.jpg", "set/pic2.jpg", "set/clip10.mp4", "set/clip2.mp4")
        descendingModes.forEach { mode ->
            assertEquals(mode.name, listOf(1L, 2L, 3L, 4L), fileIds(rows, mode))
            assertEquals(mode.name, listOf(1L, 2L, 3L, 4L), directoryIds(rows, mode, "set"))
            assertEquals(mode.name, descPaths, filePaths(rows, mode))
        }
    }

    @Test
    fun `numeric axes break ties by name path and id in asc and reverse all three levels in desc`() {
        // Primary key ties span natural name (2 vs 10), relativePath (a/ vs b/) and id (10 vs 20 / 30 vs 40).
        val rows = listOf(
            Row(1, "z/high.jpg", bytes = 50, taken = 500),
            Row(2, "d/pic10.jpg", bytes = 20, taken = 100),
            Row(3, "d/pic2.jpg", bytes = 20, taken = 100),
            Row(10, "a/same.jpg", bytes = 20, taken = 100),
            Row(20, "a/same.jpg", bytes = 20, taken = 100),
            Row(4, "b/same.jpg", bytes = 20, taken = 100),
            Row(5, "a/low.jpg", bytes = 10, taken = 50),
            Row(6, "z/high.mp4", bytes = 50, duration = 500),
            Row(7, "d/clip10.mp4", bytes = 20, duration = 100),
            Row(8, "d/clip2.mp4", bytes = 20, duration = 100),
            Row(30, "a/same.mp4", bytes = 20, duration = 100),
            Row(40, "a/same.mp4", bytes = 20, duration = 100),
            Row(9, "b/same.mp4", bytes = 20, duration = 100),
            Row(11, "a/low.mp4", bytes = 10, duration = 50)
        )
        // Images ASC: low(5), pic2(3), pic10(2), a/same(10), a/same(20), b/same(4), high(1).
        // Videos ASC: low(11), clip2(8), clip10(7), a/same(30), a/same(40), b/same(9), high(6).
        val ascImages = listOf(5L, 3L, 2L, 10L, 20L, 4L, 1L)
        val ascVideos = listOf(11L, 8L, 7L, 30L, 40L, 9L, 6L)
        val asc = ascImages + ascVideos
        val desc = ascImages.reversed() + ascVideos.reversed()
        listOf(SortMode.DURATION_ASC, SortMode.FILE_SIZE_ASC).forEach { mode ->
            assertEquals(mode.name, asc, fileIds(rows, mode))
            assertEquals("$mode reversed input", asc, fileIds(rows.asReversed(), mode))
        }
        listOf(SortMode.DURATION_DESC, SortMode.FILE_SIZE_DESC).forEach { mode ->
            assertEquals(mode.name, desc, fileIds(rows, mode))
            assertEquals("$mode reversed input", desc, fileIds(rows.asReversed(), mode))
        }
    }

    @Test
    fun `missing time values tie-break by name path and id in asc and reverse all three levels in desc`() {
        val rows = listOf(
            Row(1, "d/null10.jpg"),
            Row(2, "d/null2.jpg"),
            Row(10, "a/null.jpg"),
            Row(20, "a/null.jpg"),
            Row(3, "b/null.jpg"),
            Row(4, "d/neg.jpg", taken = -5),
            Row(5, "d/pos.jpg", taken = 5),
            Row(6, "d/vnull10.mp4"),
            Row(7, "d/vnull2.mp4"),
            Row(30, "a/vnull.mp4"),
            Row(40, "a/vnull.mp4"),
            Row(8, "b/vnull.mp4"),
            Row(9, "d/vzero.mp4", duration = 0)
        )
        // Natural order puts digits before punctuation, so null2 < null10 < null.jpg (a/ < b/).
        // Images ASC: null2(2), null10(1), a/null(10,20), b/null(3), neg(4), pos(5).
        // Videos ASC: vnull2(7), vnull10(6), a/vnull(30,40), b/vnull(8), vzero(9).
        val ascImages = listOf(2L, 1L, 10L, 20L, 3L, 4L, 5L)
        val ascVideos = listOf(7L, 6L, 30L, 40L, 8L, 9L)
        assertEquals(ascImages + ascVideos, fileIds(rows, SortMode.DURATION_ASC))
        assertEquals(ascImages.reversed() + ascVideos.reversed(), fileIds(rows, SortMode.DURATION_DESC))

        val dirRows = listOf(
            Row(1, "set/null10.jpg"),
            Row(2, "set/null2.jpg"),
            Row(10, "set/dup-null.jpg"),
            Row(20, "set/dup-null.jpg"),
            Row(3, "set/pos.jpg", taken = 5),
            Row(30, "set/dup-null.mp4"),
            Row(40, "set/dup-null.mp4"),
            Row(4, "set/vpos.mp4", duration = 5)
        )
        assertEquals(listOf(10L, 2L, 1L, 3L, 30L, 4L), directoryIds(dirRows, SortMode.DURATION_ASC, "set"))
        assertEquals(listOf(3L, 1L, 2L, 20L, 4L, 40L), directoryIds(dirRows, SortMode.DURATION_DESC, "set"))
    }

    @Test
    fun `other files group reverses name path and id in all three descending modes for flat and directory`() {
        // Varying fileSize proves size does not reorder other files even under FILE_SIZE modes.
        val flatRows = listOf(
            Row(1, "d/note10.txt", bytes = 1),
            Row(2, "d/note2.txt", bytes = 999),
            Row(10, "a/readme.txt", bytes = 500),
            Row(20, "a/readme.txt", bytes = 5),
            Row(3, "b/readme.txt", bytes = 100),
            Row(4, "d/img.jpg", bytes = 50, taken = 10),
            Row(5, "d/vid.mp4", bytes = 50, duration = 10)
        )
        val flatAsc = listOf(2L, 1L, 10L, 20L, 3L, 4L, 5L)
        val flatDesc = listOf(3L, 20L, 10L, 1L, 2L, 4L, 5L)
        ascendingModes.forEach { mode ->
            assertEquals("flat $mode", flatAsc, fileIds(flatRows, mode))
        }
        descendingModes.forEach { mode ->
            assertEquals("flat $mode", flatDesc, fileIds(flatRows, mode))
        }

        val dirRows = listOf(
            Row(1, "set/note10.txt", bytes = 1),
            Row(2, "set/note2.txt", bytes = 999),
            Row(30, "set/dup.txt", bytes = 500),
            Row(40, "set/dup.txt", bytes = 5),
            Row(4, "set/img.jpg", bytes = 50, taken = 10),
            Row(5, "set/vid.mp4", bytes = 50, duration = 10)
        )
        ascendingModes.forEach { mode ->
            assertEquals("dir $mode", listOf(30L, 2L, 1L, 4L, 5L), directoryIds(dirRows, mode, "set"))
        }
        descendingModes.forEach { mode ->
            assertEquals("dir $mode", listOf(1L, 2L, 40L, 4L, 5L), directoryIds(dirRows, mode, "set"))
        }
    }

    @Test
    fun `directory list keeps folders other files images videos group order while reversing each group in desc`() {
        val subFolders = listOf("dir10", "dir2")
        val rows = listOf(
            Row(1, "set/doc10.txt", bytes = 1),
            Row(2, "set/doc2.txt", bytes = 900),
            Row(3, "set/pic10.jpg", bytes = 20, taken = 100),
            Row(4, "set/pic2.jpg", bytes = 20, taken = 100),
            Row(5, "set/pic-null.jpg", bytes = 10),
            Row(6, "set/pic-big.jpg", bytes = 80, taken = 200),
            Row(7, "set/clip10.mp4", bytes = 30, duration = 100),
            Row(8, "set/clip2.mp4", bytes = 30, duration = 100),
            Row(9, "set/clip-null.mp4", bytes = 10),
            Row(10, "set/clip-big.mp4", bytes = 90, duration = 200)
        )
        val expectedGroups = listOf(0, 0, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3)
        axisPairs.forEach { (asc, desc) ->
            val ascItems = build(rows, asc, BrowseMode.DIRECTORY, "set", subFolders)
            val descItems = build(rows, desc, BrowseMode.DIRECTORY, "set", subFolders)
            val groupOf = { item: BrowseItem ->
                when {
                    item.isDirectory -> 0
                    MediaKind.fromFileName(item.name) == MediaKind.IMAGE -> 2
                    MediaKind.fromFileName(item.name) == MediaKind.VIDEO -> 3
                    else -> 1
                }
            }
            assertEquals("$asc groups", expectedGroups, ascItems.map(groupOf))
            assertEquals("$desc groups", expectedGroups, descItems.map(groupOf))
            val keyOf = { item: BrowseItem -> item.relativePath to item.videoItemId }
            val ascKeys = ascItems.map(keyOf)
            val perGroupReversed = ascKeys.subList(0, 2).reversed() +
                ascKeys.subList(2, 4).reversed() +
                ascKeys.subList(4, 8).reversed() +
                ascKeys.subList(8, 12).reversed()
            assertEquals("$asc vs $desc per-group reversal", perGroupReversed, descItems.map(keyOf))
        }
    }

    @Test
    fun `directory deduplication reverses each group before keeping the first row per path`() {
        // Distinct numeric keys on same path: a@1, a@2, b@3 -> ASC keeps a@1, b@3; DESC keeps b@3, a@2.
        val distinctTime = listOf(
            Row(1, "set/a.jpg", taken = 1),
            Row(2, "set/a.jpg", taken = 2),
            Row(3, "set/b.jpg", taken = 3)
        )
        assertEquals(listOf(1L, 3L), directoryIds(distinctTime, SortMode.DURATION_ASC, "set"))
        assertEquals(listOf(3L, 2L), directoryIds(distinctTime, SortMode.DURATION_DESC, "set"))

        // Tied numeric keys on same path: a@5(1), a@5(2), b@5(3) -> ASC keeps 1, 3; DESC keeps 3, 2.
        val tiedNumeric = listOf(
            Row(1, "set/a.jpg", bytes = 50, taken = 5),
            Row(2, "set/a.jpg", bytes = 50, taken = 5),
            Row(3, "set/b.jpg", bytes = 50, taken = 5)
        )
        listOf(SortMode.DURATION_ASC, SortMode.FILE_SIZE_ASC).forEach { mode ->
            assertEquals(mode.name, listOf(1L, 3L), directoryIds(tiedNumeric, mode, "set"))
        }
        listOf(SortMode.DURATION_DESC, SortMode.FILE_SIZE_DESC).forEach { mode ->
            assertEquals(mode.name, listOf(3L, 2L), directoryIds(tiedNumeric, mode, "set"))
        }

        // Interleaved duplicate path (a@1, b@2, a@3): pre-dedup reverses, then distinctBy keeps first per path.
        val interleaved = listOf(
            Row(1, "set/a.jpg", taken = 1),
            Row(2, "set/b.jpg", taken = 2),
            Row(3, "set/a.jpg", taken = 3)
        )
        assertEquals(listOf(1L, 2L), directoryIds(interleaved, SortMode.DURATION_ASC, "set"))
        assertEquals(listOf(3L, 2L), directoryIds(interleaved, SortMode.DURATION_DESC, "set"))

        // Duplicate path in other files: ASC keeps lower id, DESC keeps higher id across all three axes.
        val dupOther = listOf(
            Row(10, "set/dup.txt", bytes = 100),
            Row(20, "set/dup.txt", bytes = 5)
        )
        ascendingModes.forEach { mode ->
            assertEquals(mode.name, listOf(10L), directoryIds(dupOther, mode, "set"))
        }
        descendingModes.forEach { mode ->
            assertEquals(mode.name, listOf(20L), directoryIds(dupOther, mode, "set"))
        }
    }

    @Test
    fun `rows whose persisted mediaType disagrees with the extension sort as images in both modes`() {
        val rows = listOf(
            Row(1, "set/x-bad.jpg", taken = 300, kind = "VIDEO"),
            Row(2, "set/a-plain.jpg", taken = 100),
            Row(3, "set/u-unknown.jpg", taken = 200, kind = "UNKNOWN"),
            Row(4, "set/v.mp4", duration = 500)
        )
        // The time axis reads dateTaken for every image-extension row, whatever mediaType says.
        assertEquals(listOf(2L, 3L, 1L, 4L), fileIds(rows, SortMode.DURATION_ASC))
        assertEquals(listOf(2L, 3L, 1L, 4L), directoryIds(rows, SortMode.DURATION_ASC, "set"))
        assertEquals(listOf(1L, 3L, 2L, 4L), fileIds(rows, SortMode.DURATION_DESC))
        assertEquals(listOf(1L, 3L, 2L, 4L), directoryIds(rows, SortMode.DURATION_DESC, "set"))
    }

    // ===================================================================================
    // Robustness — the shared comparator is a total order for unusual names too
    // ===================================================================================

    @Test
    fun `sort never throws and stays grouped and deterministic for unusual file names`() {
        val names = listOf("", ".", "..", ".jpg", "  ", "-1.jpg", "007.jpg", "1.jpg", "000.jpg", "图片.jpg",
            "😀.jpg", "A.JPG", "a.jpg", "007.mp4", "1.mp4", "archive.tar.gz", "9")
        val rows = names.mapIndexed { index, name -> Row(index + 1L, "set/$name", bytes = 10, taken = 0) }
        val groupOf = rows.associate { row ->
            row.id to when (MediaKind.fromFileName(names[row.id.toInt() - 1])) {
                MediaKind.IMAGE -> 1
                MediaKind.VIDEO -> 2
                else -> 0
            }
        }
        val listings = listOf(rows, rows.asReversed(), rows.shuffled(Random(7)))
        SortMode.entries.forEach { mode ->
            val expected = fileIds(rows, mode)
            assertEquals("$mode is a permutation", rows.map { it.id }.sorted(), expected.sorted())
            // 6 other files, 9 images, 2 videos — each group contiguous and in the fixed order.
            val groups = List(6) { 0 } + List(9) { 1 } + List(2) { 2 }
            assertEquals("$mode keeps the group order", groups, expected.map { groupOf.getValue(it) })
            listings.forEachIndexed { index, listing ->
                assertEquals("file $mode listing $index", expected, fileIds(listing, mode))
                assertEquals("directory $mode listing $index", expected, directoryIds(listing, mode, "set"))
            }
        }
    }

    @Test
    fun `sort stays deterministic for a large listing with many ties`() {
        // Exercise repeated names and numeric ties across four folders with 240 rows in several input orders.
        val rows = (0 until 240).map { index ->
            val folder = "d${index % 4}"
            if (index % 3 == 0) {
                Row(
                    id = index + 1L,
                    path = "$folder/clip${index / 4}.mp4",
                    bytes = (index % 5).toLong(),
                    duration = (index % 4).toLong()
                )
            } else {
                Row(
                    id = index + 1L,
                    path = "$folder/IMG_${(index / 4).toString().padStart(4, '0')}.jpg",
                    bytes = (index % 7).toLong(),
                    taken = if (index % 11 == 0) null else (index % 6).toLong()
                )
            }
        }
        val listings = listOf(rows, rows.asReversed(), rows.shuffled(Random(42)), rows.shuffled(Random(99)))
        SortMode.entries.forEach { mode ->
            val expected = fileIds(rows, mode)
            assertEquals("$mode is a permutation", rows.map { it.id }.sorted(), expected.sorted())
            listings.forEachIndexed { index, listing ->
                assertEquals("file $mode listing $index", expected, fileIds(listing, mode))
                (0 until 4).forEach { folderIndex ->
                    val folder = "d$folderIndex"
                    val inFolder = rows.filter { it.path.startsWith("$folder/") }.map { it.id }.toSet()
                    // DIRECTORY mode receives one folder's rows (the DAO scopes by parentPath).
                    val directory = directoryIds(listing.filter { it.path.startsWith("$folder/") }, mode, folder)
                    assertEquals("directory $mode listing $index $folder",
                        directoryIds(rows.filter { it.path.startsWith("$folder/") }, mode, folder), directory)
                    // With ALL, star OFF and unique paths here, compare file IDs projected to this folder.
                    assertEquals("projection $mode $folder", directory, expected.filter { it in inFolder })
                }
            }
        }
    }
}
