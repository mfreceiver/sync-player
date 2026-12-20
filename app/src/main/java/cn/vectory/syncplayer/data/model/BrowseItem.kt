package cn.vectory.syncplayer.data.model

/**
 * Domain model for a browsable file item in the browser.
 */
data class BrowseItem(
    val videoItemId: Long?,
    val name: String,
    val relativePath: String,
    val isDirectory: Boolean,
    val fileSize: Long = 0,
    val duration: Long? = null,
    // New metadata fields
    val width: Int? = null,
    val height: Int? = null,
    val bitrate: Long? = null,
    val frameRate: Float? = null,
    val playbackPosition: Long = 0,
    val playbackDuration: Long = 0,
    val isCompleted: Boolean = false,
    val isTrashed: Boolean = false,
    val isSyncBaseDir: Boolean = false,
    val containsSyncBaseDir: Boolean = false,
    val isInSyncBaseDir: Boolean = false,
    // Folder statistics (non-zero only for directory items)
    val videoCount: Int = 0,
    val playedCount: Int = 0,
    val trashedCount: Int = 0,
    /**
     * U2-6: descendant file count under this folder matching the CURRENT browse filter/star
     * criteria (directory items only; 0 = hide the "(N)" suffix). ALL counts every file
     * (incl. non-media, mirroring the builder's ALL semantics); MEDIA_ONLY/UNWATCHED count
     * media only, with the DAO's star/unwatched criteria already applied upstream.
     */
    val descendantCount: Int = 0,
    // Video metadata
    val hasGainAdjusted: Boolean = false,
    val star: Int = 0,
    /** Up to 9 all-depth descendant video/image ids for the folder thumbnail mosaic (MediaUris.thumbUri). */
    val videoItemIds: List<Long> = emptyList(),
    // Image metadata
    val mediaType: String = "VIDEO",
    val dateTaken: Long? = null
)
