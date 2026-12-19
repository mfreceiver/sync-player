package cn.vectory.syncplayer.sync

import cn.vectory.syncplayer.data.local.dao.VideoItemDao
import cn.vectory.syncplayer.debug.DebugLogger
import cn.vectory.syncplayer.domain.coroutines.IoDispatcher
import cn.vectory.syncplayer.storage.DatasetIdSource
import cn.vectory.syncplayer.storage.MediaPaths
import cn.vectory.syncplayer.storage.StorageFormat
import cn.vectory.syncplayer.storage.VolumeIds
import cn.vectory.syncplayer.storage.MediaVolumeRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import javax.inject.Inject

/** Called after a sync attempt while the engine holds its storage operation mutex. */
class StaleGenerationSweeper @Inject constructor(
    private val registry: MediaVolumeRegistry,
    private val datasetIdSource: DatasetIdSource,
    private val dao: VideoItemDao,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher
) {
    suspend fun sweep() = withContext(ioDispatcher) {
        val volumeIds = registry.registeredVolumeIds().filter(VolumeIds::isExternal)
        if (volumeIds.isEmpty()) return@withContext
        val datasetId = try {
            datasetIdSource()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            warn(e)
            return@withContext
        }
        if (!DATASET_ID.matches(datasetId)) {
            DebugLogger.w(TAG, "Invalid dataset identifier; generation sweep skipped")
            return@withContext
        }

        for (volumeId in volumeIds) {
            currentCoroutineContext().ensureActive()
            try {
                sweepVolume(volumeId, datasetId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                warn(e)
            }
        }
    }

    private suspend fun sweepVolume(volumeId: String, datasetId: String) {
        val volumeRoot = registry.externalRoot(volumeId) ?: run {
            DebugLogger.w(TAG, "External volume unavailable; generation sweep skipped")
            return
        }
        val appRoot = volumeRoot.toPath().resolve(MediaPaths.externalRootRel(datasetId))
        // Check both components before listing. Never follow directory links into another dataset.
        if (!isDirectory(appRoot.parent) || !isDirectory(appRoot)) return
        val candidates = scan(appRoot)
        val rows = candidates.map { it.id }.distinct().chunked(STORAGE_LOOKUP_BATCH_SIZE)
            .flatMap { dao.getStorageByIds(it) }
            .associateBy { it.id }

        // Deletion starts only when the entire listing and all DB batches succeeded.
        for (candidate in candidates) {
            currentCoroutineContext().ensureActive()
            val row = rows[candidate.id]
            if (row != null) {
                if (row.generation == candidate.generation) continue
                if (row.storageFormat != StorageFormat.CTR_V2.name &&
                    row.storageFormat != StorageFormat.PLAIN.name) continue
            }
            if (registry.externalRoot(volumeId) != volumeRoot) return
            if (!isDirectory(appRoot.parent) || !isDirectory(appRoot) ||
                !isDirectory(candidate.path.parent)) return
            try {
                if (attributes(candidate.path).isRegularFile) Files.deleteIfExists(candidate.path)
            } catch (_: NoSuchFileException) {
                // The file disappeared after the listing.
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DebugLogger.w(TAG, "Stale generation deletion failed: ${e.javaClass.simpleName}")
            }
        }
    }

    private suspend fun scan(appRoot: Path): List<Candidate> {
        val candidates = mutableListOf<Candidate>()
        var entries = 0
        val context = currentCoroutineContext()
        fun checkBudget() {
            context.ensureActive()
            if (++entries > MAX_ENTRIES) throw IOException("scan entry limit")
        }

        Files.newDirectoryStream(appRoot).use { directories ->
            for (dir in directories) {
                checkBudget()
                val name = dir.fileName.toString()
                val isThumbs = name == MediaPaths.THUMBS_DIR
                val bucket = name.toLongOrNull()?.takeIf { it >= 0 && it.toString() == name }
                if (!isThumbs && bucket == null) continue
                if (!isDirectory(dir)) throw IOException("directory disappeared")
                Files.newDirectoryStream(dir).use { files ->
                    for (file in files) {
                        checkBudget()
                        val match = GENERATION_NAME.matchEntire(file.fileName.toString()) ?: continue
                        val id = match.groupValues[1].toLongOrNull() ?: continue
                        if (!isThumbs && id / 1000 != bucket) continue
                        if (!attributes(file).isRegularFile) continue
                        candidates.add(Candidate(file, id, match.groupValues[2]))
                    }
                }
            }
        }
        return candidates
    }

    private fun isDirectory(path: Path): Boolean = try {
        if (!attributes(path).isDirectory) throw IOException("not a directory")
        true
    } catch (_: NoSuchFileException) {
        false
    }

    private fun attributes(path: Path): BasicFileAttributes =
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)

    private fun warn(e: Exception) {
        DebugLogger.w(TAG, "Generation sweep skipped: ${e.javaClass.simpleName}")
    }

    private data class Candidate(val path: Path, val id: Long, val generation: String)

    private companion object {
        const val TAG = "StaleGenerationSweeper"
        const val MAX_ENTRIES = 100_000
        val DATASET_ID = Regex("[A-Za-z0-9_-]+")
        val GENERATION_NAME = Regex(
            "([1-9][0-9]*)\\.([0-9a-f]{32})" + Regex.escape(MediaPaths.ENC_EXT) +
                "(?:${Regex.escape(MediaPaths.TMP_SUFFIX)})?"
        )
    }
}
