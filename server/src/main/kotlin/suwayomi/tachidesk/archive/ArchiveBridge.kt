package suwayomi.tachidesk.archive

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import suwayomi.tachidesk.mod.ModDistribution
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

const val ARCHIVE_UNAVAILABLE_ERROR_CODE = "ARCHIVE_UNAVAILABLE"
const val ARCHIVE_UNAVAILABLE_MESSAGE = "Archive unavailable - waiting; not fetching from source"

enum class ArchiveRestoreOutcome { RESTORED, NOT_ARCHIVED, UNAVAILABLE }

class ArchiveUnavailableException(message: String = ARCHIVE_UNAVAILABLE_MESSAGE) : Exception(message)

/**
 * Optional archive-first hook: calls a host Archive Service
 * (SUWAYOMI_ARCHIVE_URL, optional X-Archive-Token from SUWAYOMI_ARCHIVE_TOKEN)
 * to restore an archived chapter into the downloads directory before falling back to online.
 * Disabled (returns NOT_ARCHIVED) when SUWAYOMI_ARCHIVE_URL is unset.
 *
 * The host mirrors a compact chapter index and guard status into mod-state so that an unavailable
 * archive mount never causes archived chapters to be re-fetched from online sources.
 */
object ArchiveBridge {
    private val logger = KotlinLogging.logger {}

    private val baseUrl = System.getenv("SUWAYOMI_ARCHIVE_URL")?.trim()?.trimEnd('/') ?: ""
    private val token = System.getenv("SUWAYOMI_ARCHIVE_TOKEN") ?: ""
    private val envEnabled = baseUrl.isNotBlank()
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    private val json = Json { ignoreUnknownKeys = true }
    private val notArchived = ConcurrentHashMap<Int, Long>()
    private const val NOT_ARCHIVED_TTL_MS = 5 * 60_000L
    private const val STATUS_STALE_SECONDS = 60L
    private const val DEFAULT_MOD_STATE_DIR = "/home/suwayomi/.local/share/Tachidesk/mod-state"

    internal var enabledOverride: Boolean? = null
    internal var indexPathOverride: String? = null
    internal var statusPathOverride: String? = null
    internal var baseUrlOverride: String? = null

    @Serializable
    private data class RestoreRequest(
        val chapter_id: Int,
        val manga_id: Int,
        val chapter_name: String? = null,
        val scanlator: String? = null,
    )

    @Serializable
    private data class ConfirmRequest(
        val chapter_ids: List<Int> = emptyList(),
    )

    @Serializable
    internal data class ArchiveIndexFile(
        val version: Int = 1,
        val chapterIds: List<Int> = emptyList(),
        val mangaIds: List<Int> = emptyList(),
        val chapterManga: Map<String, Int> = emptyMap(),
    )

    internal data class ArchiveIndex(
        val chapterIds: Set<Int>,
        val mangaIds: Set<Int>,
        val chapterManga: Map<Int, Int>,
    )

    @Serializable
    internal data class ArchiveStatusFile(
        val available: Boolean = true,
        val reason: String? = null,
        val checkedAt: Long? = null,
    )

    private val indexLock = Any()
    private var cachedIndexPath: String? = null
    private var cachedIndexMtime = -1L
    private var cachedIndex: ArchiveIndex? = null

    fun isEnabled(): Boolean = enabledOverride ?: envEnabled

    /** Archived chapter ids exposed to clients for the server-to-device fast path. */
    fun archivedChapterIds(): List<Int>? {
        if (!isEnabled()) return emptyList()
        return loadIndex()?.chapterIds?.sorted()
    }

    /** Archived series (manga) ids exposed to clients and archive status. */
    fun archivedMangaIds(): List<Int>? {
        if (!isEnabled()) return emptyList()
        return loadIndex()?.mangaIds?.sorted()
    }

    /** Fast membership set for download/count queries; empty when archive is disabled or unindexed. */
    fun archivedChapterIdSet(): Set<Int> {
        if (!isEnabled()) return emptySet()
        return loadIndex()?.chapterIds ?: emptySet()
    }

    /** Archived chapter id -> manga id when the mirror index carries series mapping. */
    fun archivedChapterMangaMap(): Map<Int, Int> {
        if (!isEnabled()) return emptyMap()
        return loadIndex()?.chapterManga ?: emptyMap()
    }

    private fun baseUrl(): String =
        baseUrlOverride
            ?: System.getenv("SUWAYOMI_ARCHIVE_URL")?.trim()?.trimEnd('/')
            ?: ""

    private fun indexPath(): String =
        indexPathOverride
            ?: System.getenv("SUWAYOMI_ARCHIVE_INDEX_PATH")?.takeIf { it.isNotBlank() }
            ?: "$DEFAULT_MOD_STATE_DIR/archive-index.json"

    private fun statusPath(): String =
        statusPathOverride
            ?: System.getenv("SUWAYOMI_ARCHIVE_STATUS_PATH")?.takeIf { it.isNotBlank() }
            ?: "$DEFAULT_MOD_STATE_DIR/archive-status.json"

    internal fun resetForTest() {
        synchronized(indexLock) {
            cachedIndexPath = null
            cachedIndexMtime = -1L
            cachedIndex = null
        }
        notArchived.clear()
        enabledOverride = null
        indexPathOverride = null
        statusPathOverride = null
        baseUrlOverride = null
    }

    private fun loadIndex(): ArchiveIndex? {
        val path = indexPath()
        val file = File(path)
        synchronized(indexLock) {
            if (!file.isFile) {
                cachedIndexPath = path
                cachedIndexMtime = -1L
                cachedIndex = null
                return null
            }
            val mtime = file.lastModified()
            if (cachedIndexPath == path && cachedIndexMtime == mtime && cachedIndex != null) {
                return cachedIndex
            }
            return try {
                val parsed = json.decodeFromString(ArchiveIndexFile.serializer(), file.readText())
                val chapterManga =
                    parsed.chapterManga.entries
                        .mapNotNull { (key, value) ->
                            val chapterId = key.toIntOrNull() ?: return@mapNotNull null
                            if (chapterId <= 0 || value <= 0) null else chapterId to value
                        }
                        .toMap()
                val ids = parsed.chapterIds.toSet() + chapterManga.keys
                val series = parsed.mangaIds.toSet() + chapterManga.values
                val index = ArchiveIndex(ids, series, chapterManga)
                cachedIndexPath = path
                cachedIndexMtime = mtime
                cachedIndex = index
                index
            } catch (ex: Exception) {
                logger.warn { "Cannot read archive index $path: ${ex.message}" }
                cachedIndexPath = path
                cachedIndexMtime = -1L
                cachedIndex = null
                null
            }
        }
    }

    private fun readStatus(): ArchiveStatusFile? {
        val file = File(statusPath())
        if (!file.isFile) return null
        return try {
            json.decodeFromString(ArchiveStatusFile.serializer(), file.readText())
        } catch (ex: Exception) {
            logger.warn { "Cannot read archive status ${file.path}: ${ex.message}" }
            null
        }
    }

    fun isChapterArchived(chapterId: Int): Boolean? = loadIndex()?.chapterIds?.contains(chapterId)

    /**
     * Snapshot for the mod status endpoint/UI. When the archive is unavailable or its index is
     * missing, [fallbackBlocked] is true and archived/missing chapters wait instead of hitting
     * online sources.
     */
    fun archiveStatus(): Map<String, Any?> {
        val enabled = isEnabled()
        val status = readStatus()
        val index = loadIndex()
        val nowSeconds = System.currentTimeMillis() / 1000L
        val checkedAt = status?.checkedAt
        val stale = checkedAt != null && nowSeconds - checkedAt > STATUS_STALE_SECONDS
        val indexAvailable = index != null
        val statusAvailable = status?.available ?: false
        val available = !enabled || (indexAvailable && statusAvailable && !stale && status != null)
        val reason =
            when {
                !enabled -> null
                !indexAvailable -> "Archive index unavailable"
                status == null -> "Archive status unavailable"
                stale -> "Archive status stale (guard heartbeat missing)"
                !statusAvailable -> status.reason ?: "Archive unavailable"
                else -> null
            }
        return linkedMapOf(
            "enabled" to enabled,
            "available" to available,
            "reason" to reason,
            "checkedAt" to checkedAt,
            "stale" to stale,
            "indexAvailable" to indexAvailable,
            "indexedChapters" to index?.chapterIds?.size,
            "indexedSeries" to index?.mangaIds?.size,
            "fallbackBlocked" to (enabled && !available),
        )
    }

    fun restoreFromArchive(
        chapterId: Int,
        mangaId: Int,
        chapterName: String?,
        scanlator: String?,
    ): ArchiveRestoreOutcome {
        if (!isEnabled()) return ArchiveRestoreOutcome.NOT_ARCHIVED
        val archived = isChapterArchived(chapterId)
        if (archived == false) return ArchiveRestoreOutcome.NOT_ARCHIVED

        val status = archiveStatus()
        if (status["available"] != true) {
            ModDistribution.recordArchiveRestore(chapterId, mangaId, false, "unavailable", 0)
            logger.warn {
                "Archive unavailable (${status["reason"]}) for chapter $chapterId; not fetching from source"
            }
            return ArchiveRestoreOutcome.UNAVAILABLE
        }

        val now = System.currentTimeMillis()
        if (archived != true) {
            val missingUntil = notArchived[chapterId]
            if (missingUntil != null) {
                if (missingUntil > now) return ArchiveRestoreOutcome.NOT_ARCHIVED
                notArchived.remove(chapterId)
            }
        }
        if (notArchived.size > 4000) {
            notArchived.entries.removeIf { it.value <= now }
        }
        val started = System.nanoTime()
        return try {
            val body = json.encodeToString(RestoreRequest(chapterId, mangaId, chapterName, scanlator))
            val builder =
                HttpRequest
                    .newBuilder()
                    .uri(URI.create("${baseUrl()}/restore"))
                    .timeout(Duration.ofSeconds(25))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
            if (token.isNotBlank()) builder.header("X-Archive-Token", token)
            val resp = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
            val durationMs = (System.nanoTime() - started) / 1_000_000
            when (resp.statusCode()) {
                200 -> {
                    notArchived.remove(chapterId)
                    logger.debug { "Restored chapter $chapterId from local archive" }
                    ModDistribution.recordArchiveRestore(chapterId, mangaId, true, "restored", durationMs)
                    ArchiveRestoreOutcome.RESTORED
                }
                404 -> {
                    if (archived == true) {
                        ModDistribution.recordArchiveRestore(chapterId, mangaId, false, "unavailable", durationMs)
                        logger.warn {
                            "Archive index lists chapter $chapterId but restore returned 404; not fetching from source"
                        }
                        ArchiveRestoreOutcome.UNAVAILABLE
                    } else {
                        notArchived[chapterId] = System.currentTimeMillis() + NOT_ARCHIVED_TTL_MS
                        ModDistribution.recordArchiveRestore(chapterId, mangaId, false, "not_archived", durationMs)
                        ArchiveRestoreOutcome.NOT_ARCHIVED
                    }
                }
                else -> {
                    ModDistribution.recordArchiveRestore(chapterId, mangaId, false, "unavailable", durationMs)
                    logger.warn {
                        "Archive restore returned HTTP ${resp.statusCode()} for chapter $chapterId: ${resp.body().take(200)}; not fetching from source"
                    }
                    ArchiveRestoreOutcome.UNAVAILABLE
                }
            }
        } catch (ex: Exception) {
            ModDistribution.recordArchiveRestore(
                chapterId,
                mangaId,
                false,
                "unavailable",
                (System.nanoTime() - started) / 1_000_000,
            )
            logger.warn { "Archive restore failed for chapter $chapterId: ${ex.message}; not fetching from source" }
            ArchiveRestoreOutcome.UNAVAILABLE
        }
    }

    /**
     * Device confirmation: the device finished downloading these archived chapters, so the
     * host archive service may purge the restored server copies immediately. Only copies that
     * are still archive-restored are touched; missing/disabled archive is a no-op success.
     */
    fun confirmDeviceDownloads(chapterIds: List<Int>): Boolean {
        val ids = chapterIds.filter { it > 0 }.distinct().take(100)
        if (!isEnabled() || ids.isEmpty()) return true
        val status = archiveStatus()
        if (status["available"] != true) return false
        return try {
            val body = json.encodeToString(ConfirmRequest(ids))
            val builder =
                HttpRequest
                    .newBuilder()
                    .uri(URI.create("${baseUrl()}/confirm"))
                    .timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
            if (token.isNotBlank()) builder.header("X-Archive-Token", token)
            val resp = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
            if (resp.statusCode() in 200..299) {
                logger.debug { "Archive confirmed ${ids.size} device-downloaded chapter(s)" }
                true
            } else {
                logger.warn {
                    "Archive confirm returned HTTP ${resp.statusCode()} for ${ids.size} chapter(s): ${resp.body().take(200)}"
                }
                false
            }
        } catch (ex: Exception) {
            logger.warn { "Archive confirm failed for ${ids.size} chapter(s): ${ex.message}" }
            false
        }
    }
}
