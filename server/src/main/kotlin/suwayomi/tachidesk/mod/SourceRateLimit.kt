package suwayomi.tachidesk.mod

import eu.kanade.tachiyomi.network.HttpException
import suwayomi.tachidesk.server.ApplicationDirs
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * LOCAL MOD: short per-source cooldown after upstream rate limits (HTTP 429 or
 * Cloudflare 52x origin errors). Page requests fail fast with 503 while a source
 * is cooling down instead of blocking request threads for 25 s, and the
 * downloader parks that source until the cooldown expires.
 *
 * The active cooldown is mirrored to `<dataRoot>/source-cooldown.json` so the
 * host throttle script can pause the downloader during source backoff.
 */
object SourceRateLimit {
    private data class Entry(
        var untilMs: Long = 0,
        var failures: Int = 0,
    )

    private const val BASE_429_MS = 30_000L
    private const val BASE_BLOCKED_MS = 60_000L
    private const val BASE_ORIGIN_MS = 20_000L
    private const val MAX_MS = 300_000L
    private val entries = ConcurrentHashMap<Long, Entry>()
    private val statusRegex = Regex("""(?:HTTP error|request error!|HTTP)\s*(\d{3})""")

    // 403 is commonly a blocked/broken source; parking it prevents thousands of rapid failures.
    private val rateLimitStatuses = setOf(403, 429, 521, 522, 523, 524)

    private fun now(): Long = System.currentTimeMillis()

    fun remainingMs(sourceId: Long): Long {
        val entry = entries[sourceId] ?: return 0
        return (entry.untilMs - now()).coerceAtLeast(0)
    }

    fun isCoolingDown(sourceId: Long): Boolean = remainingMs(sourceId) > 0

    fun statusFrom(t: Throwable?): Int? {
        var current = t
        var depth = 0
        while (current != null && depth < 6) {
            if (current is HttpException) return current.code.takeIf { it in rateLimitStatuses }
            statusRegex.find(current.message ?: "")?.let { match ->
                match.groupValues.getOrNull(1)?.toIntOrNull()?.let { code ->
                    return code.takeIf { it in rateLimitStatuses }
                }
            }
            current = current.cause
            depth++
        }
        return null
    }

    fun noteSuccess(sourceId: Long) {
        val removed = entries.remove(sourceId) != null
        if (removed) writeState()
    }

    fun noteThrowable(sourceId: Long, t: Throwable?): Boolean {
        val status = statusFrom(t) ?: return false
        return noteFailure(sourceId, status)
    }

    fun noteFailure(
        sourceId: Long,
        status: Int,
    ): Boolean {
        if (status !in rateLimitStatuses) return false
        val current = now()
        val entry = entries.computeIfAbsent(sourceId) { Entry() }
        synchronized(entry) {
            if (entry.untilMs > current) return false
            entry.failures += 1
            val base =
                when (status) {
                    429 -> BASE_429_MS
                    403 -> BASE_BLOCKED_MS
                    else -> BASE_ORIGIN_MS
                }
            val shift = (entry.failures - 1).coerceIn(0, 4)
            val wait = (base shl shift).coerceAtMost(MAX_MS)
            entry.untilMs = current + wait
        }
        writeState()
        return true
    }

    private fun writeState() {
        try {
            val root = Injekt.get<ApplicationDirs>().dataRoot
            val active =
                entries
                    .mapNotNull { (sourceId, entry) ->
                        val until = synchronized(entry) { entry.untilMs }
                        if (until > now()) sourceId to until else null
                    }
                    .maxByOrNull { it.second }
            val file = File(root, "source-cooldown.json")
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            val json =
                if (active == null) {
                    """{"untilMs":0,"sourceId":0,"status":0,"updatedMs":${now()}}"""
                } else {
                    """{"untilMs":${active.second},"sourceId":${active.first},"updatedMs":${now()}}"""
                }
            tmp.writeText(json)
            if (!tmp.renameTo(file)) {
                file.writeText(json)
                tmp.delete()
            }
        } catch (_: Exception) {
            // Cooldown still works in memory when the data directory is unavailable (tests).
        }
    }

    /** Test/helper hook to inspect active cooldown deadline. */
    fun activeUntilMs(): Long =
        entries.values.maxOfOrNull { synchronized(it) { it.untilMs } } ?: 0

    fun clearForTest() {
        entries.clear()
    }
}
