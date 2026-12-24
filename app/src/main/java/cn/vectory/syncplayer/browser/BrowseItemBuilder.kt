package cn.vectory.syncplayer.browser

import cn.vectory.syncplayer.data.local.dao.VideoItemDao
import cn.vectory.syncplayer.data.local.dao.VideoItemDao.ChildVideoStat
import cn.vectory.syncplayer.data.local.dao.VideoItemDao.FlatItemWithPlayback
import cn.vectory.syncplayer.data.local.entity.PlaybackRecordEntity
import cn.vectory.syncplayer.data.local.entity.VideoItemEntity
import cn.vectory.syncplayer.data.model.BrowseItem
import cn.vectory.syncplayer.domain.model.MediaKind
import cn.vectory.syncplayer.ui.util.fileNameComparator
import cn.vectory.syncplayer.ui.util.isImageFile
import cn.vectory.syncplayer.ui.util.isVideoFile

/**
 * Builds the ordered browse items and list counts from query results and UI selections.
 * The caller supplies the inputs and publishes the returned values.
 */
object BrowseItemBuilder {

    /**
     * Query results and selections for one build. FILE uses the flat query result and total.
     * DIRECTORY uses folder names, subfolder flags, direct files, statistics, playback records and base paths.
     */
    data class Input(
        val folder: String,
        val sortMode: BrowserViewModel.SortMode,
        val filter: BrowserViewModel.BrowseFilter,
        val starMode: BrowserViewModel.StarFilterMode,
        val starValue: Int,
        val browseMode: BrowserViewModel.BrowseMode,
        // === FILE mode ===
        /** Total READY item count used for the flat list counts. */
        val flatTotalCount: Int,
        /**
         * Flat query results after filtering. The builder orders the admitted file rows.
         */
        val flatItems: List<FlatItemWithPlayback>,
        // === DIRECTORY mode ===
        /** Direct child folder names of [folder], as returned by the DB (order is irrelevant). */
        val subFolders: List<String>,
        /** READY file rows whose parentPath equals [folder]. */
        val itemsInFolder: List<VideoItemEntity>,
        /** Direct-level child stats under [folder], used for per-subfolder video/played/trashed counts. */
        val childVideoStats: List<ChildVideoStat>,
        /**
         * Typed descendant candidates for the folder mosaic. The builder takes video- and
         * image-extension rows from this input, including candidates in deeper subfolders.
         */
        val descendantVideoStats: List<ChildVideoStat>,
        /**
         * READY path candidates for the per-folder counts. Each matching row contributes to
         * the bucket for its first path segment relative to [folder]. Ignored in FILE mode.
         */
        val descendantFilterStats: List<VideoItemDao.DescendantFilterStat>,
        /** Direct-child folder name → whether it has deeper subfolders (DB-derived lookup). */
        val folderHasSubDirs: Map<String, Boolean>,
        /** Playback records supplied for files in the current folder. */
        val records: List<PlaybackRecordEntity>,
        /** Configured sync-relation local base paths, for the sync-base-dir badges on folders. */
        val baseDirSet: Set<String>,
        /** Database-side aggregates; null retains the legacy row-input path used by callers and tests. */
        val folderMosaicIds: List<VideoItemDao.FolderMosaicId>? = null,
        val folderDescendantCounts: List<VideoItemDao.FolderDescendantCount>? = null
    )

    /**
     * Result of a build.
     *
     * [flatTotalCount] is nullable on purpose: in DIRECTORY mode the original code never wrote
     * `_flatTotalCount`, so the ViewModel only forwards this field when non-null, preserving the
     * "retain the last FILE-mode value while browsing folders" behavior exactly.
     */
    data class Output(
        val items: List<BrowseItem>,
        val flatTotalCount: Int?,
        val hiddenByFilterCount: Int
    )

    /**
     * Build the browser list. Pure: no I/O, no state mutation, deterministic in [Input].
     */
    fun build(input: Input): Output {
        if (input.browseMode == BrowserViewModel.BrowseMode.FILE) {
            return buildFileMode(input)
        }
        return buildDirectoryMode(input)
    }

    /**
     * Computes where [target] would land inside its media group in [items] under [sortMode],
     * reusing the exact [mediaComparator] used by [build] so `(folders -> otherFiles -> images -> videos)`
     * ordering stays identical. Returns `null` when [mediaKind] is not a media group or that group is empty.
     */
    internal fun insertionIndexFor(
        items: List<BrowseItem>,
        target: BrowseItem,
        sortMode: BrowserViewModel.SortMode,
        mediaKind: MediaKind,
    ): Int? {
        if (mediaKind != MediaKind.IMAGE && mediaKind != MediaKind.VIDEO) return null
        val isTargetGroup: (BrowseItem) -> Boolean = if (mediaKind == MediaKind.IMAGE) {
            { item -> !item.isDirectory && isImageFile(item.name) }
        } else {
            { item -> !item.isDirectory && isVideoFile(item.name) }
        }
        val groupStart = items.indexOfFirst(isTargetGroup)
        if (groupStart < 0) return null
        val groupEnd = items.indexOfLast(isTargetGroup)
        val comparator = if (mediaKind == MediaKind.IMAGE) {
            mediaComparator(sortMode) { it.dateTaken }
        } else {
            mediaComparator(sortMode) { it.duration }
        }
        return (groupStart..groupEnd).firstOrNull { comparator.compare(items[it], target) > 0 } ?: groupEnd
    }

    // ===================================================================================
    // Comparators for admitted browse items. For the browse contract see
    // docs/specs/conventions.md, “Browse 排序约定（浏览排序）”.
    // ===================================================================================

    /**
     * Ascending natural name, path and ID order for admitted files; descending modes reverse it.
     * See docs/specs/conventions.md, “Browse 排序约定（浏览排序）”.
     */
    private val nameThenPathThenId: Comparator<BrowseItem> =
        compareBy<BrowseItem, String>(fileNameComparator) { it.name }
            .thenBy { it.relativePath }
            .thenBy { it.videoItemId }

    /** Ascending natural name order for folder rows; descending modes reverse it. */
    private val folderNameComparator: Comparator<BrowseItem> =
        compareBy(fileNameComparator) { it.name }

    /**
     * Sorts the other-files group for [sortMode]: ascending modes use [nameThenPathThenId],
     * descending modes use its parameter-swapped reversal.
     */
    private fun otherFilesComparator(sortMode: BrowserViewModel.SortMode): Comparator<BrowseItem> =
        when (sortMode) {
            BrowserViewModel.SortMode.FILENAME_ASC,
            BrowserViewModel.SortMode.DURATION_ASC,
            BrowserViewModel.SortMode.FILE_SIZE_ASC -> nameThenPathThenId
            BrowserViewModel.SortMode.FILENAME_DESC,
            BrowserViewModel.SortMode.DURATION_DESC,
            BrowserViewModel.SortMode.FILE_SIZE_DESC -> nameThenPathThenId.reversed()
        }

    /**
     * Sorts one media group (images or videos) for [sortMode]. [timeKey] is the group's time
     * axis: [BrowseItem.dateTaken] for images, [BrowseItem.duration] for videos.
     */
    private fun mediaComparator(
        sortMode: BrowserViewModel.SortMode,
        timeKey: (BrowseItem) -> Long?
    ): Comparator<BrowseItem> = when (sortMode) {
        BrowserViewModel.SortMode.FILENAME_ASC -> nameThenPathThenId
        BrowserViewModel.SortMode.FILENAME_DESC -> nameThenPathThenId.reversed()
        BrowserViewModel.SortMode.DURATION_ASC -> keyedComparator(timeKey, descending = false)
        BrowserViewModel.SortMode.DURATION_DESC -> keyedComparator(timeKey, descending = true)
        BrowserViewModel.SortMode.FILE_SIZE_ASC -> keyedComparator({ it.fileSize }, descending = false)
        BrowserViewModel.SortMode.FILE_SIZE_DESC -> keyedComparator({ it.fileSize }, descending = true)
    }

    /**
     * Orders by [key] with [nameThenPathThenId] as tie-breaker. A missing key is the smallest
     * value; 0 and negatives are real values. When [descending] is true, both [key] and
     * [nameThenPathThenId] compare swapped arguments instead of negating the ascending result.
     * See docs/specs/conventions.md, “Browse 排序约定（浏览排序）”.
     */
    private fun <V : Comparable<V>> keyedComparator(
        key: (BrowseItem) -> V?,
        descending: Boolean
    ): Comparator<BrowseItem> = Comparator { a, b ->
        val left = if (descending) b else a
        val right = if (descending) a else b
        val order = compareValues(key(left), key(right))
        if (order != 0) order else nameThenPathThenId.compare(left, right)
    }

    // ===================================================================================
    // FILE mode groups and orders the rows returned by the filtered flat query.
    // ===================================================================================
    private fun buildFileMode(input: Input): Output {
        val totalCount = input.flatTotalCount
        val items = input.flatItems.filter { item ->
            passesFilterAxis(
                input.filter, item.mediaType == MediaKind.VIDEO.name || item.mediaType == MediaKind.IMAGE.name,
                PlaybackFilterState(item.playbackPosition, item.playbackDuration, item.isCompleted, item.isTrashed)
            ) && (input.filter != BrowserViewModel.BrowseFilter.TRASHED ||
                !isMediaByName(item.fileName) || passesStarAxis(item.star, input.starMode, input.starValue))
        }.map { item ->
            BrowseItem(
                videoItemId = item.id,
                name = item.fileName,
                relativePath = item.relativePath,
                isDirectory = false,
                fileSize = item.fileSize,
                duration = item.duration,
                width = item.width,
                height = item.height,
                bitrate = item.bitrate,
                frameRate = item.frameRate,
                playbackPosition = item.playbackPosition,
                playbackDuration = item.playbackDuration,
                isCompleted = item.isCompleted,
                isTrashed = item.isTrashed,
                hasGainAdjusted = item.audioGainDb != null,
                star = item.star,
                mediaType = item.mediaType,
                dateTaken = item.dateTaken
            )
        }

        // Partition the admitted flat rows by filename extension.
        val imageFiles = items.filter { isImageFile(it.name) }
        val videoFiles = items.filter { isVideoFile(it.name) }
        val otherFiles = items.filter { !isVideoFile(it.name) && !isImageFile(it.name) }

        val sorted = otherFiles.sortedWith(otherFilesComparator(input.sortMode)) +
            imageFiles.sortedWith(mediaComparator(input.sortMode) { it.dateTaken }) +
            videoFiles.sortedWith(mediaComparator(input.sortMode) { it.duration })

        val hidden = (totalCount - sorted.size).coerceAtLeast(0)
        return Output(
            items = sorted,
            flatTotalCount = totalCount,
            hiddenByFilterCount = hidden
        )
    }

    // ===================================================================================
    // DIRECTORY MODE — DB is the sole truth source (no physical disk scan).
    // ===================================================================================
    private fun buildDirectoryMode(input: Input): Output {
        val folder = input.folder
        val mode = input.sortMode
        val filterVal = input.filter
        val starMode = input.starMode
        val starValue = input.starValue

        val recordMap = input.records.associateBy { it.videoItemId }
        val allFolderNames = input.subFolders.sortedWith(fileNameComparator)
        val videoEntities = input.itemsInFolder
        val childStats = input.childVideoStats
        val folderHasSubDirs = input.folderHasSubDirs
        val baseDirSet = input.baseDirSet

        // Filter the typed direct-child stats by video extension for the video, played and
        // trashed counts. UNWATCHED visibility uses the video and played counts together
        // with the subfolder check. The mosaic uses the separate descendant scan below.
        val subFolderStatsMap = childStats
            .filter { isVideoFile(it.fileName) }
            .groupBy { directChildName(folder, it.relativePath) }

        // Select up to nine video- or image-extension IDs per folder from the ordered
        // descendant candidates. Images carry thumbnails on the same thumb path videos use
        // (ImageMetadataExtractor), so they join the mosaic; non-media rows stay excluded.
        val folderVideoIdsMap = mutableMapOf<String, MutableList<Long>>()
        for (row in input.descendantVideoStats) {
            if (!isMediaByName(row.fileName)) continue
            val ids = folderVideoIdsMap.getOrPut(directChildName(folder, row.relativePath)) { mutableListOf() }
            if (ids.size < 9) ids.add(row.id)
        }

        // Count directly rather than materializing a list for every descendant.
        val folderDescendantCountMap = mutableMapOf<String, Int>()
        for (row in input.descendantFilterStats) {
            val media = isMediaByName(row.fileName)
            if (passesFilterAxis(
                    filterVal, media,
                    PlaybackFilterState(row.playbackPosition, row.playbackDuration, row.isCompleted, row.isTrashed)
                ) && (!media || passesStarAxis(row.star, starMode, starValue))) {
                val name = directChildName(folder, row.relativePath)
                folderDescendantCountMap[name] = (folderDescendantCountMap[name] ?: 0) + 1
            }
        }

        input.folderMosaicIds?.let { rows ->
            folderVideoIdsMap.clear()
            rows.forEach { folderVideoIdsMap.getOrPut(it.folderName) { mutableListOf() }.add(it.id) }
        }
        input.folderDescendantCounts?.let { rows ->
            folderDescendantCountMap.clear()
            rows.forEach { folderDescendantCountMap[it.folderName] = it.count }
        }

        val folders = allFolderNames.map { folderName ->
            val fullPath = if (folder.isEmpty()) folderName else "$folder/$folderName"
            val stats = subFolderStatsMap[folderName]
            val vidCount = stats?.size ?: 0
            val playedCount = stats?.count { it.position > 0 || it.isCompleted } ?: 0
            val trashedCount = stats?.count { it.isTrashed } ?: 0
            val childIds = folderVideoIdsMap[folderName].orEmpty()
            BrowseItem(
                videoItemId = null,
                name = folderName,
                relativePath = fullPath,
                isDirectory = true,
                isSyncBaseDir = baseDirSet.contains(fullPath),
                containsSyncBaseDir = baseDirSet.any { it.startsWith("$fullPath/") },
                isInSyncBaseDir = baseDirSet.any { fullPath.startsWith("$it/") },
                videoCount = vidCount,
                playedCount = playedCount,
                trashedCount = trashedCount,
                descendantCount = folderDescendantCountMap[folderName] ?: 0,
                videoItemIds = childIds
            )
        }

        val videos = videoEntities.map { video ->
            val record = recordMap[video.id]
            BrowseItem(
                videoItemId = video.id,
                name = video.fileName,
                relativePath = video.relativePath,
                isDirectory = false,
                fileSize = video.fileSize,
                duration = video.duration,
                width = video.width,
                height = video.height,
                bitrate = video.bitrate,
                frameRate = video.frameRate,
                playbackPosition = record?.position ?: 0,
                playbackDuration = record?.duration ?: 0,
                isCompleted = record?.isCompleted ?: false,
                isTrashed = record?.isTrashed ?: false,
                hasGainAdjusted = video.audioGainDb != null,
                star = video.star,
                mediaType = video.mediaType,
                dateTaken = video.dateTaken
            )
        }

        val allVideos = videos
        val imageFiles = allVideos.filter { isImageFile(it.name) }
        val videoFiles = allVideos.filter { isVideoFile(it.name) }
        val otherFiles = allVideos.filter { !isVideoFile(it.name) && !isImageFile(it.name) }

        // Apply the playback and star checks to the direct video and image groups.
        val filteredVideos = videoFiles.filter {
            passesFilterAxis(
                filterVal, true,
                PlaybackFilterState(it.playbackPosition, it.playbackDuration, it.isCompleted, it.isTrashed)
            )
        }
        val filteredImages = imageFiles.filter {
            passesFilterAxis(
                filterVal, true,
                PlaybackFilterState(it.playbackPosition, it.playbackDuration, it.isCompleted, it.isTrashed)
            )
        }

        val starFilteredVideos = filteredVideos.filter { passesStarAxis(it.star, starMode, starValue) }
        val starFilteredImages = filteredImages.filter { passesStarAxis(it.star, starMode, starValue) }

        val sortedFolders = when (mode) {
            BrowserViewModel.SortMode.FILENAME_ASC,
            BrowserViewModel.SortMode.DURATION_ASC,
            BrowserViewModel.SortMode.FILE_SIZE_ASC -> folders.sortedWith(folderNameComparator)
            BrowserViewModel.SortMode.FILENAME_DESC,
            BrowserViewModel.SortMode.DURATION_DESC,
            BrowserViewModel.SortMode.FILE_SIZE_DESC -> folders.sortedWith(folderNameComparator.reversed())
        }
        // Sort the direct file groups before assembling the directory list.
        val sortedNonVideos = otherFiles.sortedWith(otherFilesComparator(mode))
        val sortedVideos = starFilteredVideos.sortedWith(mediaComparator(mode) { it.duration })
        val sortedImages = starFilteredImages.sortedWith(mediaComparator(mode) { it.dateTaken })

        val totalBeforeFilter = sortedFolders.size + allVideos.size
        val filteredFolders = if (filterVal == BrowserViewModel.BrowseFilter.UNWATCHED) {
            sortedFolders.filter { folderItem ->
                val hasSubDirs = folderHasSubDirs[folderItem.name] ?: true
                !(folderItem.videoCount > 0 && folderItem.playedCount >= folderItem.videoCount && !hasSubDirs)
            }
        } else if (filterVal == BrowserViewModel.BrowseFilter.TRASHED) {
            sortedFolders.filter { it.descendantCount > 0 }
        } else {
            sortedFolders
        }
        val finalNonVideos = when (filterVal) {
            BrowserViewModel.BrowseFilter.ALL -> sortedNonVideos
            BrowserViewModel.BrowseFilter.MEDIA_ONLY -> emptyList()
            BrowserViewModel.BrowseFilter.UNWATCHED,
            BrowserViewModel.BrowseFilter.IN_PROGRESS,
            BrowserViewModel.BrowseFilter.COMPLETED -> emptyList()
            BrowserViewModel.BrowseFilter.TRASHED -> sortedNonVideos.filter { it.isTrashed }
        }
        val finalImages = when (filterVal) {
            BrowserViewModel.BrowseFilter.ALL -> sortedImages
            BrowserViewModel.BrowseFilter.MEDIA_ONLY -> sortedImages
            BrowserViewModel.BrowseFilter.UNWATCHED,
            BrowserViewModel.BrowseFilter.IN_PROGRESS,
            BrowserViewModel.BrowseFilter.COMPLETED,
            BrowserViewModel.BrowseFilter.TRASHED -> sortedImages
        }
        val hidden = (totalBeforeFilter - filteredFolders.size - finalNonVideos.size -
            finalImages.size - sortedVideos.size).coerceAtLeast(0)

        val items = (filteredFolders + finalNonVideos + finalImages + sortedVideos)
            .distinctBy { it.relativePath }

        return Output(
            items = items,
            // DIRECTORY mode never wrote _flatTotalCount in the original code; null signals the
            // ViewModel to leave the retained value untouched.
            flatTotalCount = null,
            hiddenByFilterCount = hidden
        )
    }

    /**
     * First path segment of [relativePath] relative to [folder] — i.e. the direct child folder
     * name a descendant row belongs to. Root ([folder] == '') uses the path as-is.
     */
    private fun directChildName(folder: String, relativePath: String): String {
        val afterFolder = if (folder.isEmpty()) relativePath
        else relativePath.substring(folder.length + 1)
        return afterFolder.substringBefore('/')
    }

    // ===================================================================================
    // Directory filter helpers for extension, playback and star checks.
    // ===================================================================================

    /** 扩展名媒体分类：video/image 扩展名算媒体（与列表 videoFiles/imageFiles/otherFiles 分类同源）。 */
    private fun isMediaByName(fileName: String): Boolean = isVideoFile(fileName) || isImageFile(fileName)

    /** 筛选轴判定（ALL/MEDIA_ONLY/UNWATCHED）。[isMedia] 按扩展名分类给出。 */
    private data class PlaybackFilterState(
        val position: Long, val duration: Long, val completed: Boolean, val trashed: Boolean
    )

    private fun passesFilterAxis(
        filter: BrowserViewModel.BrowseFilter,
        isMedia: Boolean,
        state: PlaybackFilterState
    ): Boolean = when (filter) {
        BrowserViewModel.BrowseFilter.ALL -> true
        BrowserViewModel.BrowseFilter.MEDIA_ONLY -> isMedia
        BrowserViewModel.BrowseFilter.UNWATCHED ->
            isMedia && state.position == 0L && state.duration == 0L && !state.completed
        BrowserViewModel.BrowseFilter.IN_PROGRESS ->
            isMedia && !state.completed && (state.position > 0L || state.duration > 0L)
        BrowserViewModel.BrowseFilter.COMPLETED -> isMedia && state.completed
        BrowserViewModel.BrowseFilter.TRASHED -> state.trashed
    }

    /** star 轴判定：仅作用于媒体扩展名行（非媒体行由调用方豁免，otherFiles 语义）。 */
    private fun passesStarAxis(star: Int, starMode: BrowserViewModel.StarFilterMode, starValue: Int): Boolean =
        when (starMode) {
            BrowserViewModel.StarFilterMode.OFF -> true
            BrowserViewModel.StarFilterMode.EQ -> star == starValue
            BrowserViewModel.StarFilterMode.GT -> star > starValue
            BrowserViewModel.StarFilterMode.LT -> star < starValue
        }
}
