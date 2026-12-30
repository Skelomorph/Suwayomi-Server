package suwayomi.tachidesk.archive

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import suwayomi.tachidesk.mod.ModDistribution
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * Optional archive-first hook: calls a host Archive Service
 * (SUWAYOMI_ARCHIVE_URL, optional X-Archive-Token from SUWAYOMI_ARCHIVE_TOKEN)
 * to restore an archived chapter into the downloads directory before falling back to online.
 * Disabled (returns false) when SUWAYOMI_ARCHIVE_URL is unset.
 */
object ArchiveBridge {
    private val logger = KotlinLogging.logger {}

    private val baseUrl = System.getenv("SUWAYOMI_ARCHIVE_URL")?.trim()?.trimEnd('/') ?: ""
    private val token = System.getenv("SUWAYOMI_ARCHIVE_TOKEN") ?: ""
    private val enabled = baseUrl.isNotBlank()
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    private val json = Json { ignoreUnknownKeys = true }
    private val notArchived = ConcurrentHashMap<Int, Long>()
    private const val NOT_ARCHIVED_TTL_MS = 5 * 60_000L

    @Serializable
    private data class RestoreRequest(
        val chapter_id: Int,
        val manga_id: Int,
        val chapter_name: String? = null,
        val scanlator: String? = null,
    )

    fun restoreFromArchive(
        chapterId: Int,
        mangaId: Int,
        chapterName: String?,
        scanlator: String?,
    ): Boolean {
        if (!enabled) return false
        val now = System.currentTimeMillis()
        val missingUntil = notArchived[chapterId]
        if (missingUntil != null) {
            if (missingUntil > now) return false
            notArchived.remove(chapterId)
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
                    .uri(URI.create("$baseUrl/restore"))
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
                    true
                }
                404 -> {
                    notArchived[chapterId] = System.currentTimeMillis() + NOT_ARCHIVED_TTL_MS
                    ModDistribution.recordArchiveRestore(chapterId, mangaId, false, "not_archived", durationMs)
                    false
                }
                else -> {
                    ModDistribution.recordArchiveRestore(chapterId, mangaId, false, "error", durationMs)
                    logger.warn { "Archive restore returned HTTP ${resp.statusCode()} for chapter $chapterId: ${resp.body().take(200)}" }
                    false
                }
            }
        } catch (ex: Exception) {
            ModDistribution.recordArchiveRestore(
                chapterId,
                mangaId,
                false,
                "error",
                (System.nanoTime() - started) / 1_000_000,
            )
            logger.warn { "Archive restore failed for chapter $chapterId: ${ex.message}" }
            false
        }
    }
}
