package cn.vectory.syncplayer.browser

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import cn.vectory.syncplayer.NoOpTestApp
import cn.vectory.syncplayer.browser.BrowserViewModel.BrowseFilter
import cn.vectory.syncplayer.browser.BrowserViewModel.BrowseMode
import cn.vectory.syncplayer.browser.BrowserViewModel.SortMode
import cn.vectory.syncplayer.browser.BrowserViewModel.StarFilterMode
import cn.vectory.syncplayer.data.local.AppDatabase
import cn.vectory.syncplayer.data.local.dao.VideoItemDao
import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.BrowseItem
import cn.vectory.syncplayer.data.repository.PlaybackRepository
import cn.vectory.syncplayer.data.repository.VideoRepository
import cn.vectory.syncplayer.domain.model.MediaKind
import cn.vectory.syncplayer.ui.util.fileNameComparator
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Room-backed tests for file ordering, admission and folder visibility.
 * The ordering helpers use ALL with star OFF and compare paths. Experiment A builds
 * inputs through repositories and checks file IDs, counts, visibility and mosaic IDs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NoOpTestApp::class)
class BrowseSortTwoModeConsistencyTest {

    /** One persisted row: path identifies it; bytes / ms / taken feed the size and time axes. */
    private data class Row(
        val path: String,
        val bytes: Long = 0L,
        val ms: Long? = null,
        val taken: Long? = null,
        /** Persisted `video_item.mediaType`; defaults to what the extension says. */
        val kind: String = MediaKind.fromFileName(path.substringAfterLast('/')).name
    )

    private lateinit var db: AppDatabase
    private lateinit var dao: VideoItemDao

    @Before
    fun setUp() {
        openDatabase()
    }

    @After
    fun tearDown() {
        db.close()
    }

    // ===================================================================================
    // Ordering helpers for the ALL / star OFF fixture
    // ===================================================================================

    private fun openDatabase() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            AppDatabase::class.java
        ).allowMainThreadQueries().build()
        dao = db.videoItemDao()
    }

    private suspend fun insert(rows: List<Row>) {
        dao.upsertAll(
            rows.map { row ->
                VideoItemEntity(
                    relativePath = row.path,
                    parentPath = row.path.substringBeforeLast('/', ""),
                    fileName = row.path.substringAfterLast('/'),
                    fileSize = row.bytes,
                    duration = row.ms,
                    mediaType = row.kind,
                    dateTaken = row.taken
                )
            }
        )
    }

    /** FILE mode: every READY row through the flat DAO query, then the builder. */
    private suspend fun flatPaths(mode: SortMode): List<String> {
        val rows = dao.getFlatItemsFiltered(0, 0, "OFF", 0)
        return BrowseItemBuilder.build(
            BrowseItemBuilder.Input(
                folder = "",
                sortMode = mode,
                filter = BrowseFilter.ALL,
                starMode = StarFilterMode.OFF,
                starValue = 0,
                browseMode = BrowseMode.FILE,
                flatTotalCount = rows.size,
                flatItems = rows,
                subFolders = emptyList(),
                itemsInFolder = emptyList(),
                childVideoStats = emptyList(),
                descendantVideoStats = emptyList(),
                descendantFilterStats = emptyList(),
                folderHasSubDirs = emptyMap(),
                records = emptyList(),
                baseDirSet = emptySet()
            )
        ).items.map { it.relativePath }
    }

    /** DIRECTORY mode for [folder]: its child folders + its own rows, then the builder. */
    private suspend fun directoryItems(folder: String, mode: SortMode): List<BrowseItem> =
        BrowseItemBuilder.build(
            BrowseItemBuilder.Input(
                folder = folder,
                sortMode = mode,
                filter = BrowseFilter.ALL,
                starMode = StarFilterMode.OFF,
                starValue = 0,
                browseMode = BrowseMode.DIRECTORY,
                flatTotalCount = 0,
                flatItems = emptyList(),
                subFolders = dao.getSubFolders(folder).first(),
                itemsInFolder = dao.getItemsInFolder(folder).first(),
                childVideoStats = emptyList(),
                descendantVideoStats = emptyList(),
                descendantFilterStats = emptyList(),
                folderHasSubDirs = emptyMap(),
                records = emptyList(),
                baseDirSet = emptySet()
            )
        ).items

    private suspend fun directoryPaths(folder: String, mode: SortMode): List<String> =
        directoryItems(folder, mode).filterNot { it.isDirectory }.map { it.relativePath }

    private fun names(paths: List<String>): List<String> = paths.map { it.removePrefix("set/") }

    private fun directChildrenOf(folder: String, paths: List<String>): List<String> =
        paths.filter { it.substringBeforeLast('/') == folder }

    /** Classify the expected groups with MediaKind.fromFileName. */
    private fun kindOf(path: String): MediaKind = MediaKind.fromFileName(path.substringAfterLast('/'))

    /** Sol A1 dataset, in the insertion order of the review (missing / zero / negative dateTaken, ties). */
    private val solRows = listOf(
        Row("set/pic10.jpg", bytes = 20, taken = 1700000000000),
        Row("set/z-video.mp4", bytes = 20, ms = 120000),
        Row("set/z-null.jpg", bytes = 20),
        Row("set/child/pic2.jpg", bytes = 20, taken = 1710000000000),
        Row("set/b-zero.jpg", bytes = 40, taken = 0),
        Row("set/x-bad.jpg", bytes = 30, taken = 1710000000000, kind = "VIDEO"),
        Row("set/a-video.mp4", bytes = 20, ms = 120000),
        Row("set/pic2.jpg", bytes = 20, taken = 1700000000000),
        Row("set/c-null.jpg", bytes = 20),
        Row("set/u-unknown.jpg", bytes = 30, taken = 1730000000000, kind = "UNKNOWN"),
        Row("set/readme.txt", bytes = 5),
        Row("set/e-early.jpg", bytes = 10, taken = -1000),
        Row("set/l-latest.jpg", bytes = 50, taken = 1720000000000)
    )

    // ===================================================================================
    // Direct image and video path sequences in the two modes
    // ===================================================================================

    @Test
    fun `flat projection and directory agree on image and video order in every sort mode`() = runBlocking {
        insert(solRows)
        SortMode.entries.forEach { mode ->
            // The flat list spans child folders too; compare the rows of `set` itself.
            val flat = directChildrenOf("set", flatPaths(mode))
            val directory = directoryPaths("set", mode)
            val images = { paths: List<String> -> paths.filter { kindOf(it) == MediaKind.IMAGE } }
            val videos = { paths: List<String> -> paths.filter { kindOf(it) == MediaKind.VIDEO } }
            assertEquals("$mode images", images(directory), images(flat))
            assertEquals("$mode videos", videos(directory), videos(flat))
        }
    }

    @Test
    fun `sol dataset sorts to the specified order in both modes`() = runBlocking {
        insert(solRows)
        // The expected FILE paths include child/pic2.jpg. Each descending mode strictly reverses
        // every file group of its ascending counterpart.
        val flat = mapOf(
            SortMode.FILENAME_ASC to listOf(
                "readme.txt", "b-zero.jpg", "c-null.jpg", "e-early.jpg", "l-latest.jpg", "child/pic2.jpg",
                "pic2.jpg", "pic10.jpg", "u-unknown.jpg", "x-bad.jpg", "z-null.jpg", "a-video.mp4", "z-video.mp4"
            ),
            SortMode.FILENAME_DESC to listOf(
                "readme.txt", "z-null.jpg", "x-bad.jpg", "u-unknown.jpg", "pic10.jpg", "pic2.jpg",
                "child/pic2.jpg", "l-latest.jpg", "e-early.jpg", "c-null.jpg", "b-zero.jpg",
                "z-video.mp4", "a-video.mp4"
            ),
            SortMode.DURATION_ASC to listOf(
                "readme.txt", "c-null.jpg", "z-null.jpg", "e-early.jpg", "b-zero.jpg", "pic2.jpg", "pic10.jpg",
                "child/pic2.jpg", "x-bad.jpg", "l-latest.jpg", "u-unknown.jpg", "a-video.mp4", "z-video.mp4"
            ),
            SortMode.DURATION_DESC to listOf(
                "readme.txt", "u-unknown.jpg", "l-latest.jpg", "x-bad.jpg", "child/pic2.jpg", "pic10.jpg",
                "pic2.jpg", "b-zero.jpg", "e-early.jpg", "z-null.jpg", "c-null.jpg", "z-video.mp4", "a-video.mp4"
            ),
            SortMode.FILE_SIZE_ASC to listOf(
                "readme.txt", "e-early.jpg", "c-null.jpg", "child/pic2.jpg", "pic2.jpg", "pic10.jpg",
                "z-null.jpg", "u-unknown.jpg", "x-bad.jpg", "b-zero.jpg", "l-latest.jpg",
                "a-video.mp4", "z-video.mp4"
            ),
            SortMode.FILE_SIZE_DESC to listOf(
                "readme.txt", "l-latest.jpg", "b-zero.jpg", "x-bad.jpg", "u-unknown.jpg", "z-null.jpg",
                "pic10.jpg", "pic2.jpg", "child/pic2.jpg", "c-null.jpg", "e-early.jpg",
                "z-video.mp4", "a-video.mp4"
            )
        )
        SortMode.entries.forEach { mode ->
            assertEquals("flat $mode", flat.getValue(mode), names(flatPaths(mode)))
        }
        // The directory lists `set` only: same sequence without `child/pic2.jpg`.
        SortMode.entries.forEach { mode ->
            val expected = flat.getValue(mode).filterNot { it.startsWith("child/") }
            assertEquals("directory $mode", expected, names(directoryPaths("set", mode)))
        }
    }

    // ===================================================================================
    // R-D — compare this fixture’s paths before and after rebuilding in reverse insertion order
    // ===================================================================================

    @Test
    fun `flat and directory orders survive a database rebuild with reversed row ids`() = runBlocking {
        insert(solRows)
        val forward = SortMode.entries.associateWith { flatPaths(it) to directoryPaths("set", it) }
        db.close()
        openDatabase()
        insert(solRows.asReversed())
        SortMode.entries.forEach { mode ->
            assertEquals("flat $mode", forward.getValue(mode).first, flatPaths(mode))
            assertEquals("directory $mode", forward.getValue(mode).second, directoryPaths("set", mode))
        }
    }

    // ===================================================================================
    // R-B / R-C / R-F — the value rules through the real DAO rows
    // ===================================================================================

    @Test
    fun `missing zero and negative dateTaken keep their class through the real dao in both modes`() = runBlocking {
        insert(
            listOf(
                Row("set/z-missing.jpg"),
                Row("set/a-missing.jpg"),
                Row("set/zero.jpg", taken = 0),
                Row("set/neg.jpg", taken = -1000),
                Row("set/b-zero.jpg", taken = 0),
                Row("set/pos.jpg", taken = 5000)
            )
        )
        val asc = listOf("a-missing.jpg", "z-missing.jpg", "neg.jpg", "b-zero.jpg", "zero.jpg", "pos.jpg")
        val desc = asc.reversed()
        assertEquals(asc, names(flatPaths(SortMode.DURATION_ASC)))
        assertEquals(asc, names(directoryPaths("set", SortMode.DURATION_ASC)))
        assertEquals(desc, names(flatPaths(SortMode.DURATION_DESC)))
        assertEquals(desc, names(directoryPaths("set", SortMode.DURATION_DESC)))
    }

    @Test
    fun `tied rows follow natural filename asc in ascending modes and desc in descending modes through the real dao`() =
        runBlocking {
            // The fixture inserts the “10” names before the “2” names in both media groups.
            insert(
                listOf(
                    Row("set/pic10.jpg", bytes = 20, taken = 100),
                    Row("set/pic2.jpg", bytes = 20, taken = 100),
                    Row("set/clip10.mp4", bytes = 20, ms = 100),
                    Row("set/clip2.mp4", bytes = 20, ms = 100)
                )
            )
            val asc = listOf("pic2.jpg", "pic10.jpg", "clip2.mp4", "clip10.mp4")
            val desc = listOf("pic10.jpg", "pic2.jpg", "clip10.mp4", "clip2.mp4")
            val ascModes = listOf(SortMode.FILENAME_ASC, SortMode.DURATION_ASC, SortMode.FILE_SIZE_ASC)
            val descModes = listOf(SortMode.FILENAME_DESC, SortMode.DURATION_DESC, SortMode.FILE_SIZE_DESC)
            ascModes.forEach { mode ->
                assertEquals("flat $mode", asc, names(flatPaths(mode)))
                assertEquals("directory $mode", asc, names(directoryPaths("set", mode)))
            }
            descModes.forEach { mode ->
                assertEquals("flat $mode", desc, names(flatPaths(mode)))
                assertEquals("directory $mode", desc, names(directoryPaths("set", mode)))
            }
        }

    @Test
    fun `rows whose persisted mediaType disagrees with the extension sort as images in both modes`() = runBlocking {
        insert(
            listOf(
                Row("set/x-bad.jpg", taken = 300, kind = "VIDEO"),
                Row("set/a-plain.jpg", taken = 100),
                Row("set/u-unknown.jpg", taken = 200, kind = "UNKNOWN"),
                Row("set/v.mp4", ms = 500)
            )
        )
        // The time axis reads dateTaken for every image-extension row, whatever mediaType says.
        val asc = listOf("a-plain.jpg", "u-unknown.jpg", "x-bad.jpg", "v.mp4")
        val desc = listOf("x-bad.jpg", "u-unknown.jpg", "a-plain.jpg", "v.mp4")
        assertEquals(asc, names(flatPaths(SortMode.DURATION_ASC)))
        assertEquals(asc, names(directoryPaths("set", SortMode.DURATION_ASC)))
        assertEquals(desc, names(flatPaths(SortMode.DURATION_DESC)))
        assertEquals(desc, names(directoryPaths("set", SortMode.DURATION_DESC)))
    }

    @Test
    fun `other files and folders reverse in every descending mode through the real dao`() = runBlocking {
        val rows = listOf(
            Row("set/dir10/a.mp4", bytes = 10, ms = 10),
            Row("set/dir2/b.mp4", bytes = 20, ms = 20),
            Row("set/note10.txt", bytes = 1),
            Row("set/note2.txt", bytes = 99),
            Row("set/pic.jpg", bytes = 50, taken = 10),
            Row("set/vid.mp4", bytes = 50, ms = 10)
        )
        insert(rows)
        val ascModes = listOf(SortMode.FILENAME_ASC, SortMode.DURATION_ASC, SortMode.FILE_SIZE_ASC)
        val descModes = listOf(SortMode.FILENAME_DESC, SortMode.DURATION_DESC, SortMode.FILE_SIZE_DESC)
        val dirAsc = listOf("dir2", "dir10", "note2.txt", "note10.txt", "pic.jpg", "vid.mp4")
        val dirDesc = listOf("dir10", "dir2", "note10.txt", "note2.txt", "pic.jpg", "vid.mp4")
        val flatOtherAsc = listOf("note2.txt", "note10.txt")
        val flatOtherDesc = listOf("note10.txt", "note2.txt")
        ascModes.forEach { mode ->
            assertEquals("dir $mode", dirAsc, names(directoryItems("set", mode).map { it.relativePath }))
            assertEquals("flat other $mode", flatOtherAsc, names(flatPaths(mode)).take(2))
        }
        descModes.forEach { mode ->
            assertEquals("dir $mode", dirDesc, names(directoryItems("set", mode).map { it.relativePath }))
            assertEquals("flat other $mode", flatOtherDesc, names(flatPaths(mode)).take(2))
        }
        // Rebuilding with reversed insertion order preserves both modes across all six sort modes.
        val forward = SortMode.entries.associateWith { mode ->
            flatPaths(mode) to directoryItems("set", mode).map { it.relativePath }
        }
        db.close()
        openDatabase()
        insert(rows.asReversed())
        SortMode.entries.forEach { mode ->
            val dirAfter = directoryItems("set", mode).map { it.relativePath }
            assertEquals("rebuild flat $mode", forward.getValue(mode).first, flatPaths(mode))
            assertEquals("rebuild dir $mode", forward.getValue(mode).second, dirAfter)
        }
    }

    // ===================================================================================
    // Experiment A — repository queries and locally constructed builder inputs.
    // Check file IDs and counts, folder visibility, direct statistics and mosaic IDs.
    // ===================================================================================

    /** Star threshold used for every star mode below. */
    private val starThreshold = 2

    private val experimentAIds = setOf(1L, 2L, 3L, 4L, 5L)

    /** Experiment A members with star OFF in DIRECTORY mode: direct files are classified by extension. */
    private val directoryStarOff = mapOf(
        BrowseFilter.ALL to experimentAIds,
        BrowseFilter.MEDIA_ONLY to setOf(1L, 3L, 4L, 5L),
        BrowseFilter.UNWATCHED to setOf(1L, 4L, 5L)
    )

    /** Experiment A members with star OFF, keyed by the persisted mediaType of fresh.mp4 (id 4). */
    private val starOffMembers = mapOf(
        MediaKind.OTHER to mapOf(
            BrowseMode.FILE to mapOf(
                BrowseFilter.ALL to experimentAIds,
                BrowseFilter.MEDIA_ONLY to setOf(2L, 3L, 5L),
                BrowseFilter.UNWATCHED to setOf(2L, 5L)
            ),
            BrowseMode.DIRECTORY to directoryStarOff
        ),
        MediaKind.VIDEO to mapOf(
            BrowseMode.FILE to mapOf(
                BrowseFilter.ALL to experimentAIds,
                BrowseFilter.MEDIA_ONLY to setOf(2L, 3L, 4L, 5L),
                BrowseFilter.UNWATCHED to setOf(2L, 4L, 5L)
            ),
            BrowseMode.DIRECTORY to directoryStarOff
        )
    )

    /** Experiment A stars are 3, 1, 3, 3, 2: the star modes at threshold 2 select these ids. */
    private val starMembers = mapOf(
        StarFilterMode.EQ to setOf(5L),
        StarFilterMode.GT to setOf(1L, 3L, 4L),
        StarFilterMode.LT to setOf(2L)
    )

    /** The deeper non-media row makes the folder a non-leaf and contributes zero to its UNWATCHED N. */
    private val deeperRow = VideoItemEntity(
        id = 6L,
        relativePath = "set/leaf/deep/note.txt",
        parentPath = "set/leaf/deep",
        fileName = "note.txt",
        fileSize = 1L,
        mediaType = MediaKind.OTHER.name
    )

    /** Real repositories over the in-memory database, as BrowserContentCoordinator receives them. */
    private val repository: VideoRepository by lazy { VideoRepository(dao, db) }
    private val playbackRepository: PlaybackRepository by lazy {
        PlaybackRepository(db.playbackRecordDao(), db)
    }

    /** Experiment A row with a fixed id under `set/leaf` (a leaf folder): 1 byte, no duration. */
    private fun experimentARow(id: Long, fileName: String, type: MediaKind, star: Int) = VideoItemEntity(
        id = id,
        relativePath = "set/leaf/$fileName",
        parentPath = "set/leaf",
        fileName = fileName,
        fileSize = 1L,
        star = star,
        mediaType = type.name
    )

    /**
     * Experiment A: legacy.jpg is typed OTHER, sidecar.nfo is typed VIDEO although it is no video
     * by extension, played.mp4 has position 7, good.HEIF an explicit all-zero record, and
     * fresh.mp4 is typed [freshType].
     */
    private suspend fun insertExperimentA(freshType: MediaKind) {
        dao.upsertAll(
            listOf(
                experimentARow(1L, "legacy.jpg", MediaKind.OTHER, star = 3),
                experimentARow(2L, "sidecar.nfo", MediaKind.VIDEO, star = 1),
                experimentARow(3L, "played.mp4", MediaKind.VIDEO, star = 3),
                experimentARow(4L, "fresh.mp4", freshType, star = 3),
                experimentARow(5L, "good.HEIF", MediaKind.IMAGE, star = 2)
            )
        )
        db.playbackRecordDao().upsert(PlaybackRecordEntity(videoItemId = 3L, position = 7L))
        db.playbackRecordDao().upsert(PlaybackRecordEntity(videoItemId = 5L))
    }

    /** Assemble flat candidates from the repository using the selected filter and star arguments. */
    private suspend fun fileInput(filter: BrowseFilter, star: StarFilterMode): BrowseItemBuilder.Input =
        BrowseItemBuilder.Input(
            folder = "set/leaf",
            sortMode = SortMode.FILENAME_ASC,
            filter = filter,
            starMode = star,
            starValue = starThreshold,
            browseMode = BrowseMode.FILE,
            flatTotalCount = repository.getTotalItemCount(),
            flatItems = repository.getFlatItemsFiltered(
                mediaOnly = filter == BrowseFilter.MEDIA_ONLY || filter == BrowseFilter.UNWATCHED,
                unwatchedOnly = filter == BrowseFilter.UNWATCHED,
                starMode = star.name,
                starValue = starThreshold
            ),
            subFolders = emptyList(),
            itemsInFolder = emptyList(),
            childVideoStats = emptyList(),
            descendantVideoStats = emptyList(),
            descendantFilterStats = emptyList(),
            folderHasSubDirs = emptyMap(),
            records = playbackRepository.getByFolderFlow("set/leaf").first(),
            baseDirSet = emptySet()
        )

    /** Assemble directory inputs from the repository queries for this folder. */
    private suspend fun directoryInput(
        folder: String,
        filter: BrowseFilter,
        star: StarFilterMode
    ): BrowseItemBuilder.Input {
        val subFolders = repository.getSubFolders(folder).first()
        return BrowseItemBuilder.Input(
            folder = folder,
            sortMode = SortMode.FILENAME_ASC,
            filter = filter,
            starMode = star,
            starValue = starThreshold,
            browseMode = BrowseMode.DIRECTORY,
            flatTotalCount = 0,
            flatItems = emptyList(),
            subFolders = subFolders,
            itemsInFolder = repository.getItemsInFolder(folder).first(),
            childVideoStats = repository.getChildVideoStats(folder),
            descendantVideoStats = repository.getDescendantVideoStats(folder),
            descendantFilterStats = repository.getDescendantFilterStats(folder),
            folderHasSubDirs = repository.getDirectChildFolderHasSubFolders(
                folder,
                subFolders.sortedWith(fileNameComparator)
            ),
            records = playbackRepository.getByFolderFlow(folder).first(),
            baseDirSet = emptySet()
        )
    }

    /** Collect file IDs for the flat fixture or the selected directory fixture containing only files. */
    private suspend fun shownIds(
        mode: BrowseMode,
        filter: BrowseFilter,
        star: StarFilterMode,
        folder: String = "set/leaf"
    ): List<Long> {
        val input = if (mode == BrowseMode.FILE) fileInput(filter, star) else directoryInput(folder, filter, star)
        return BrowseItemBuilder.build(input).items.map { requireNotNull(it.videoItemId) }
    }

    private suspend fun fileIds(filter: BrowseFilter, star: StarFilterMode): List<Long> =
        shownIds(BrowseMode.FILE, filter, star)

    /** Ids of the leaf's own files in DIRECTORY mode. */
    private suspend fun leafFileIds(filter: BrowseFilter, star: StarFilterMode = StarFilterMode.OFF): List<Long> =
        shownIds(BrowseMode.DIRECTORY, filter, star)

    /** Folder rows listed for the parent `set` (experiment A has exactly one direct subfolder, `leaf`). */
    private suspend fun leafRows(filter: BrowseFilter): List<BrowseItem> =
        BrowseItemBuilder.build(directoryInput("set", filter, StarFilterMode.OFF)).items.filter { it.isDirectory }

    /** Raw candidates of the N scan for `set`: every READY descendant row, whatever its persisted type. */
    private suspend fun descendantCandidates(): Set<Long> =
        repository.getDescendantFilterStats("set").map { it.id }.toSet()

    /** Persisted-type flip of fresh.mp4 (4): id, star and the playback records are untouched. */
    private suspend fun retypeFresh(type: MediaKind) {
        dao.upsert(checkNotNull(dao.getById(4L)).copy(mediaType = type.name))
    }

    /** Ids and count: a filtered result must neither gain nor lose nor duplicate a row. */
    private fun assertIds(expected: Set<Long>, actual: List<Long>) {
        assertEquals(expected, actual.toSet())
        assertEquals(expected.size, actual.size)
    }

    /**
     * Expected ids = star OFF members ∩ the star set, plus — in DIRECTORY mode under ALL only —
     * the non-media sidecar.nfo (2), whose star is never asked.
     */
    private fun expectedIds(
        freshType: MediaKind,
        mode: BrowseMode,
        filter: BrowseFilter,
        star: StarFilterMode
    ): Set<Long> {
        val off = starOffMembers.getValue(freshType).getValue(mode).getValue(filter)
        val matched = if (star == StarFilterMode.OFF) off else off intersect starMembers.getValue(star)
        return if (mode == BrowseMode.DIRECTORY && filter == BrowseFilter.ALL) matched + 2L else matched
    }

    /** Both persisted states of fresh.mp4 × both modes × 3 filters × 4 star modes: 48 cells of ids + counts. */
    private suspend fun assertExperimentAMemberships(freshType: MediaKind) {
        for (mode in listOf(BrowseMode.FILE, BrowseMode.DIRECTORY)) {
            for (filter in listOf(BrowseFilter.ALL, BrowseFilter.MEDIA_ONLY, BrowseFilter.UNWATCHED)) {
                for (star in StarFilterMode.entries) {
                    val expected = expectedIds(freshType, mode, filter, star)
                    val actual = shownIds(mode, filter, star)
                    assertEquals("$freshType $mode $filter $star", expected, actual.toSet())
                    assertEquals("$freshType $mode $filter $star", expected.size, actual.size)
                }
            }
        }
    }

    /** The leaf's own file list per filter does not depend on the persisted type of 4. */
    private suspend fun assertLeafFiles() {
        assertIds(experimentAIds, leafFileIds(BrowseFilter.ALL))
        assertIds(setOf(1L, 3L, 4L, 5L), leafFileIds(BrowseFilter.MEDIA_ONLY))
        assertIds(setOf(1L, 4L, 5L), leafFileIds(BrowseFilter.UNWATCHED))
    }

    /**
     * Playback controls on correctly typed videos (star 3): 6 only has duration > 0, 7 only
     * isCompleted. Both are eligible media in either mode (positive control) and UNWATCHED drops
     * both in either mode; 5 (explicit all-zero record) and 4 (no record) still pass. In
     * DIRECTORY mode legacy.jpg (1, typed OTHER, star 3) is an image by extension and passes GT too.
     */
    private suspend fun assertPlaybackControls() {
        dao.upsertAll(
            listOf(
                experimentARow(6L, "duration-only.mp4", MediaKind.VIDEO, star = 3),
                experimentARow(7L, "completed-only.mp4", MediaKind.VIDEO, star = 3)
            )
        )
        db.playbackRecordDao().upsert(PlaybackRecordEntity(videoItemId = 6L, duration = 100L))
        db.playbackRecordDao().upsert(PlaybackRecordEntity(videoItemId = 7L, isCompleted = true))
        val off = StarFilterMode.OFF
        val gt = StarFilterMode.GT
        val mediaOnly = BrowseFilter.MEDIA_ONLY
        val unwatched = BrowseFilter.UNWATCHED
        // MEDIA_ONLY admits both playback controls with OFF and with GT 2 in this fixture.
        assertIds(setOf(2L, 3L, 4L, 5L, 6L, 7L), fileIds(mediaOnly, off))
        assertIds(setOf(1L, 3L, 4L, 5L, 6L, 7L), leafFileIds(mediaOnly, off))
        assertIds(setOf(3L, 4L, 6L, 7L), fileIds(mediaOnly, gt))
        assertIds(setOf(1L, 3L, 4L, 6L, 7L), leafFileIds(mediaOnly, gt))
        // … and UNWATCHED drops both in either mode.
        assertIds(setOf(2L, 4L, 5L), fileIds(unwatched, off))
        assertIds(setOf(1L, 4L, 5L), leafFileIds(unwatched, off))
        assertIds(setOf(4L), fileIds(unwatched, gt))
        assertIds(setOf(1L, 4L), leafFileIds(unwatched, gt))
    }

    /**
     * Experiment A checks membership for each mode, filter and star setting before and
     * after fresh.mp4 (4) is retyped. It also checks the order of the UNWATCHED/OFF IDs.
     */
    @Test
    fun fileAndDirectoryFiltersRespectPersistedAndExtensionMembership() = runBlocking {
        insertExperimentA(freshType = MediaKind.OTHER)
        assertExperimentAMemberships(MediaKind.OTHER)
        // Groups other files → images → videos: the sidecar stays ahead of the media rows.
        assertEquals(listOf(2L, 5L), fileIds(BrowseFilter.UNWATCHED, StarFilterMode.OFF))
        assertEquals(listOf(5L, 1L, 4L), leafFileIds(BrowseFilter.UNWATCHED))

        // Only the persisted type of 4 changes: same id, same star, no playback record.
        retypeFresh(MediaKind.VIDEO)
        assertExperimentAMemberships(MediaKind.VIDEO)
        assertEquals(listOf(2L, 5L, 4L), fileIds(BrowseFilter.UNWATCHED, StarFilterMode.OFF))
        assertEquals(listOf(5L, 1L, 4L), leafFileIds(BrowseFilter.UNWATCHED))
        assertPlaybackControls()
    }

    /**
     * In this fixture, UNWATCHED hides the leaf when its only admitted direct-child video is
     * played. Retyping fresh.mp4 (4) from OTHER to VIDEO changes the direct-child counts, adds
     * ID 4 to the mosaic and makes the leaf visible. The count N does not depend on the
     * persisted type: with star OFF it is 5 under ALL before and after, and 3 under UNWATCHED
     * once the leaf is visible. Mosaic candidates come from a separate descendant query that
     * admits video- and image-extension rows: good.HEIF (5) is in the mosaic from the start
     * while the video and played counts stay video-only. All eligible rows are directly in the
     * leaf, so this fixture covers the overlap between the two query scopes.
     */
    @Test
    fun unwatchedLeafVisibilityUsesTypedChildVideosIndependentlyOfDescendantCount() = runBlocking {
        insertExperimentA(freshType = MediaKind.OTHER)
        val all = leafRows(BrowseFilter.ALL).single()
        assertEquals(listOf(1, 1), listOf(all.videoCount, all.playedCount))
        assertEquals(setOf(3L, 5L), all.videoItemIds.toSet())
        assertEquals(5, all.descendantCount)
        assertEquals(experimentAIds, descendantCandidates())
        assertLeafFiles()
        // The leaf's only typed child video is played and it has no subfolder: hidden, no N shown.
        assertTrue(leafRows(BrowseFilter.UNWATCHED).isEmpty())

        // Non-leaf control, persisted type of 4 unchanged: one deeper non-media row keeps the row …
        dao.upsert(deeperRow)
        val control = leafRows(BrowseFilter.UNWATCHED).single()
        assertEquals(listOf(1, 1), listOf(control.videoCount, control.playedCount))
        assertEquals(setOf(3L, 5L), control.videoItemIds.toSet())
        assertEquals(3, control.descendantCount)
        dao.deleteById(6L)
        assertTrue(leafRows(BrowseFilter.UNWATCHED).isEmpty())

        // … and only the persisted type of 4 changes: a second, unplayed typed child video.
        retypeFresh(MediaKind.VIDEO)
        assertLeafFiles()
        val retyped = leafRows(BrowseFilter.ALL).single()
        assertEquals(listOf(2, 1), listOf(retyped.videoCount, retyped.playedCount))
        assertEquals(setOf(3L, 4L, 5L), retyped.videoItemIds.toSet())
        assertEquals(5, retyped.descendantCount)
        assertEquals(experimentAIds, descendantCandidates())
        assertEquals(3, leafRows(BrowseFilter.UNWATCHED).single().descendantCount)
    }
}
