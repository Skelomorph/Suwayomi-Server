package suwayomi.tachidesk.mod

import eu.kanade.tachiyomi.network.HttpException
import kotlinx.coroutines.TimeoutCancellationException
import suwayomi.tachidesk.server.ApplicationDirs
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil
import kotlin.random.Random

/**
 * LOCAL MOD: per-source parking/backoff, persisted across restarts (`<dataRoot>/source-cooldown.json`).
 *
 * All parked source failures (403 blocked/challenge, 429, 521-524, 5xx/timeouts, unknown)
 * share one retry schedule: 5 min -> 15 min -> 30 min -> 1 h -> 4 h -> 12 h cap (+/-15% jitter).
 * 404/410/empty chapter: permanent per-chapter error, does not park the source.
 * Stall (20 s zero activity): per-chapter skip/move to end, does not park the source.
 */
object SourceRateLimit {
    enum class Kind(
        val code: String,
    ) {
        BLOCKED("CLOUDFLARE_BLOCKED"),
        CHALLENGE("CLOUDFLARE_CHALLENGE"),
        RATE_LIMITED("RATE_LIMITED_429"),
        ORIGIN_DOWN("ORIGIN_DOWN_52X"),
        SERVER_ERROR("SERVER_ERROR_5XX"),
        MISSING("CHAPTER_MISSING"),
        STALLED("STALLED_20S"),
        LOCAL_ARCHIVE("LOCAL_ARCHIVE_CORRUPT"),
    }

    data class ParkState(
        val sourceId: Long,
        val status: Int = 0,
        val kind: String = "",
        val errorCode: String = "",
        val untilMs: Long = 0,
        val failures: Int = 0,
        val updatedAt: Long = 0,
        val message: String = "",
        val chapterId: Int? = null,
        val mangaId: Int? = null,
        val stage: String? = null,
        val exception: String? = null,
        val rootCause: String? = null,
        val stackTop: String? = null,
    )

    private data class PersistedState(
        val untilMs: Long = 0,
        val sourceId: Long = 0,
        val status: Int = 0,
        val updatedMs: Long = 0,
        val sources: List<ParkState> = emptyList(),
    )

    private data class Entry(
        var untilMs: Long = 0,
        var failures: Int = 0,
        var status: Int = 0,
        var kind: Kind? = null,
        var updatedAt: Long = 0,
        var message: String = "",
        var chapterId: Int? = null,
        var mangaId: Int? = null,
        var stage: String? = null,
        var exception: String? = null,
        var rootCause: String? = null,
        var stackTop: String? = null,
    )

    class Failure(
        val kind: Kind,
        val status: Int,
        val park: Boolean,
        val retryAfterMs: Long? = null,
    )

    private const val MINute = 60_000L
    private const val HOUR = 3_600_000L
    private const val DAY = 86_400_000L
    private val PARK_RETRY_SCHEDULE = listOf(5 * MINute, 15 * MINute, 30 * MINute, HOUR, 4 * HOUR, 12 * HOUR)

    private val entries = ConcurrentHashMap<Long, Entry>()
    private val mapper = jacksonObjectMapper()
    private val statusRegex = Regex("""(?:HTTP error|request error!|HTTP)\s*(\d{3})""")
    private val retryAfterRegex = Regex("""retry-after\s*[:=]?\s*(\d+)""", RegexOption.IGNORE_CASE)

    @Volatile
    private var loaded = false

    private fun now(): Long = System.currentTimeMillis()

    private fun stateFile(): File? =
        try {
            File(Injekt.get<ApplicationDirs>().dataRoot, "source-cooldown.json")
        } catch (_: Exception) {
            null
        }

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            try {
                val file = stateFile()
                if (file != null && file.exists()) {
                    val parsed = mapper.readValue<PersistedState>(file.readText())
                    parsed.sources.forEach { state ->
                        if (state.sourceId != 0L) {
                            val kind = Kind.entries.firstOrNull { it.code == state.errorCode } ?: Kind.SERVER_ERROR
                            entries[state.sourceId] =
                                Entry(
                                    untilMs = state.untilMs,
                                    failures = state.failures,
                                    status = state.status,
                                    kind = kind,
                                    updatedAt = state.updatedAt,
                                    message = state.message,
                                    chapterId = state.chapterId,
                                    mangaId = state.mangaId,
                                    stage = state.stage,
                                    exception = state.exception,
                                    rootCause = state.rootCause,
                                    stackTop = state.stackTop,
                                )
                        }
                    }
                }
            } catch (_: Exception) {
                // Old single-entry format or unavailable data dir: start clean in memory.
            }
            loaded = true
        }
    }

    // ---------- classification ----------

    private fun causes(t: Throwable?): List<Throwable> {
        val out = mutableListOf<Throwable>()
        var current = t
        var depth = 0
        while (current != null && depth < 8) {
            out.add(current)
            current = current.cause
            depth++
        }
        return out
    }

    fun statusFrom(t: Throwable?): Int? {
        for (current in causes(t)) {
            if (current is HttpException) return current.code.takeIf { it in 400..599 }
            statusRegex.find(current.message ?: "")?.let { match ->
                match.groupValues.getOrNull(1)?.toIntOrNull()?.takeIf { it in 400..599 }?.let { return it }
            }
        }
        return null
    }

    private fun isTimeout(t: Throwable?): Boolean =
        causes(t).any { current ->
            current is SocketTimeoutException ||
                current is TimeoutCancellationException ||
                current is InterruptedIOException ||
                Regex("""time(d)?\s*out|timeout""", RegexOption.IGNORE_CASE).containsMatchIn(current.message ?: "")
        }

    private fun nestedMessage(t: Throwable?): String =
        causes(t).joinToString(" | ") { it.message ?: it::class.simpleName ?: "" }.lowercase()

    fun retryAfterMsFrom(t: Throwable?): Long? {
        for (current in causes(t)) {
            retryAfterRegex.find(current.message ?: "")?.let { match ->
                val seconds = match.groupValues.getOrNull(1)?.toLongOrNull() ?: return@let
                if (seconds > 0) return (seconds * 1000L).coerceAtMost(24 * HOUR)
            }
        }
        return null
    }

    fun classify(t: Throwable?): Failure {
        if (t is SourceStallException) {
            return Failure(Kind.STALLED, 0, park = false)
        }
        val status = statusFrom(t)
        val message = nestedMessage(t)
        val retryAfter = retryAfterMsFrom(t)

        if (status == 404 || status == 410) return Failure(Kind.MISSING, status, park = false)

        // A truncated/corrupt local CBZ is a chapter file problem, not a source outage:
        // do not park the whole source because one local archive cannot be read.
        val localArchiveCorrupt =
            message.contains("truncated zip") ||
                message.contains("zip file is truncated") ||
                message.contains("error in opening zip") ||
                message.contains("zip end header not found") ||
                message.contains("invalid entry crc")
        if (localArchiveCorrupt) return Failure(Kind.LOCAL_ARCHIVE, status ?: 0, park = false)

        val looksBlocked =
            message.contains("attention required") ||
                message.contains("you have been blocked") ||
                message.contains("ip blocked")
        val looksChallenge =
            message.contains("just a moment") ||
                message.contains("cf-mitigated") ||
                message.contains("challenge")
        if (status == 403 || looksBlocked || looksChallenge) {
            if (looksChallenge && !looksBlocked) return Failure(Kind.CHALLENGE, status ?: 403, park = true)
            return Failure(Kind.BLOCKED, status ?: 403, park = true)
        }
        if (status == 429) return Failure(Kind.RATE_LIMITED, 429, park = true, retryAfterMs = retryAfter)
        if (status != null && status in 521..524) {
            return Failure(Kind.ORIGIN_DOWN, status, park = true)
        }
        if ((status != null && status >= 500) || isTimeout(t)) {
            return Failure(Kind.SERVER_ERROR, status ?: 0, park = true)
        }
        // Unknown/unclassified source exception: park using the transient server schedule.
        return Failure(Kind.SERVER_ERROR, status ?: 0, park = true)
    }

    // ---------- backoff schedule ----------

    private fun schedule(
        failures: Int,
        steps: List<Long>,
    ): Long = steps[(failures - 1).coerceAtLeast(0).coerceAtMost(steps.lastIndex)]

    /** Deterministic base wait before jitter. [retryAfterMs] is informational only. */
    fun baseWaitMs(
        kind: Kind,
        failures: Int,
        retryAfterMs: Long? = null,
    ): Long =
        when (kind) {
            Kind.MISSING, Kind.STALLED, Kind.LOCAL_ARCHIVE -> 0L
            Kind.BLOCKED, Kind.CHALLENGE, Kind.RATE_LIMITED, Kind.ORIGIN_DOWN, Kind.SERVER_ERROR ->
                schedule(failures, PARK_RETRY_SCHEDULE)
        }

    /** Applies +/-15% jitter so sources/clients do not retry in lockstep. */
    fun nextWaitMs(
        kind: Kind,
        failures: Int,
        retryAfterMs: Long? = null,
    ): Long {
        val base = baseWaitMs(kind, failures, retryAfterMs)
        if (base <= 0) return 0
        val jitter = 0.85 + Random.nextDouble() * 0.30
        return (base * jitter).toLong().coerceAtLeast(1_000L)
    }

    private fun formatUntil(untilMs: Long): String =
        Instant
            .ofEpochMilli(untilMs)
            .truncatedTo(ChronoUnit.SECONDS)
            .toString()
            .replace("T", " ")
            .removeSuffix("Z") + " UTC"

    fun describe(
        kind: Kind,
        untilMs: Long,
        retryAfterMs: Long? = null,
    ): String =
        when (kind) {
            Kind.BLOCKED -> "Blocked by Cloudflare (IP blocked) - paused until ${formatUntil(untilMs)}"
            Kind.CHALLENGE -> "Cloudflare challenge requires verification - paused until ${formatUntil(untilMs)}"
            Kind.RATE_LIMITED -> {
                val ra = if (retryAfterMs != null && retryAfterMs > 0) " (Retry-After ${ceil(retryAfterMs / 1000.0).toLong()}s)" else ""
                "Rate limited by source (429) - paused until ${formatUntil(untilMs)}$ra"
            }
            Kind.ORIGIN_DOWN -> "Source site down (Cloudflare 52x origin error) - paused until ${formatUntil(untilMs)}"
            Kind.SERVER_ERROR -> "Source server error/timeout (5xx) - paused until ${formatUntil(untilMs)}"
            Kind.MISSING -> "Chapter not found or unavailable on source"
            Kind.STALLED -> "Stalled - no data for 20 s, moved to end of queue"
            Kind.LOCAL_ARCHIVE ->
                "Local chapter archive is corrupt or truncated (not a source error) - quarantine the file and retry the chapter"
        }

    // ---------- state API ----------

    fun remainingMs(sourceId: Long): Long {
        ensureLoaded()
        val entry = entries[sourceId] ?: return 0
        return synchronized(entry) { (entry.untilMs - now()).coerceAtLeast(0) }
    }

    fun isCoolingDown(sourceId: Long): Boolean = remainingMs(sourceId) > 0

    private fun toParkState(
        sourceId: Long,
        entry: Entry,
    ): ParkState =
        ParkState(
            sourceId = sourceId,
            status = entry.status,
            kind = entry.kind?.name ?: "",
            errorCode = entry.kind?.code ?: "",
            untilMs = entry.untilMs,
            failures = entry.failures,
            updatedAt = entry.updatedAt,
            message = entry.message,
            chapterId = entry.chapterId,
            mangaId = entry.mangaId,
            stage = entry.stage,
            exception = entry.exception,
            rootCause = entry.rootCause,
            stackTop = entry.stackTop,
        )

    fun parkState(sourceId: Long): ParkState? {
        ensureLoaded()
        val entry = entries[sourceId] ?: return null
        return synchronized(entry) {
            if (entry.untilMs <= now()) return null
            toParkState(sourceId, entry)
        }
    }

    fun errorMessageFor(sourceId: Long): String? = parkState(sourceId)?.message

    fun snapshot(): List<ParkState> {
        ensureLoaded()
        val current = now()
        return entries
            .mapNotNull { (sourceId, entry) ->
                synchronized(entry) {
                    if (entry.untilMs > current) toParkState(sourceId, entry) else null
                }
            }.sortedBy { it.untilMs }
    }

    fun noteSuccess(sourceId: Long) {
        ensureLoaded()
        val removed = entries.remove(sourceId) != null
        if (removed) writeState()
    }

    fun noteThrowable(
        sourceId: Long,
        t: Throwable?,
        chapterId: Int? = null,
        mangaId: Int? = null,
        stage: String? = null,
    ): Boolean {
        val failure = classify(t)
        if (!failure.park) return false
        return park(sourceId, failure, t, chapterId, mangaId, stage)
    }

    fun noteFailure(
        sourceId: Long,
        status: Int,
    ): Boolean {
        val kind =
            when (status) {
                403 -> Kind.BLOCKED
                429 -> Kind.RATE_LIMITED
                in 521..524 -> Kind.ORIGIN_DOWN
                in 500..599 -> Kind.SERVER_ERROR
                else -> return false
            }
        return park(sourceId, Failure(kind, status, park = true))
    }

    private fun park(
        sourceId: Long,
        failure: Failure,
        t: Throwable? = null,
        chapterId: Int? = null,
        mangaId: Int? = null,
        stage: String? = null,
    ): Boolean {
        ensureLoaded()
        val current = now()
        val entry = entries.computeIfAbsent(sourceId) { Entry() }
        val cause = t?.let { causes(it).lastOrNull() }
        val exception = t?.let { "${it::class.simpleName}: ${it.message ?: ""}".trim().take(300) }
        val rootCause =
            cause?.let { "${it::class.simpleName}: ${it.message ?: ""}".trim().take(300) }
        val stackTop =
            t?.stackTrace
                ?.take(16)
                ?.joinToString("\n") { frame -> frame.toString() }
                ?.take(2500)
        synchronized(entry) {
            if (entry.untilMs > current) return false
            entry.failures += 1
            val wait = nextWaitMs(failure.kind, entry.failures, failure.retryAfterMs)
            entry.untilMs = current + wait
            entry.status = failure.status
            entry.kind = failure.kind
            entry.updatedAt = current
            entry.message = describe(failure.kind, entry.untilMs, failure.retryAfterMs)
            entry.chapterId = chapterId ?: entry.chapterId
            entry.mangaId = mangaId ?: entry.mangaId
            entry.stage = stage
            entry.exception = exception
            entry.rootCause = rootCause
            entry.stackTop = stackTop
        }
        writeState()
        return true
    }

    private fun writeState() {
        try {
            val file = stateFile() ?: return
            file.parentFile?.mkdirs()
            val active = snapshot()
            val top = active.maxByOrNull { it.untilMs }
            val persisted =
                PersistedState(
                    untilMs = top?.untilMs ?: 0,
                    sourceId = top?.sourceId ?: 0,
                    status = top?.status ?: 0,
                    updatedMs = now(),
                    sources =
                        entries.mapNotNull { (sourceId, entry) ->
                            synchronized(entry) {
                                if (entry.untilMs <= 0) {
                                    null
                                } else {
                                    toParkState(sourceId, entry)
                                }
                            }
                        },
                )
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(persisted))
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText())
                tmp.delete()
            }
        } catch (_: Exception) {
            // Cooldown still works in memory when the data directory is unavailable (tests).
        }
    }

    fun longestRemainingMs(): Long = snapshot().maxOfOrNull { (it.untilMs - now()).coerceAtLeast(0) } ?: 0

    fun longestRemainingSeconds(): Long = ceil(longestRemainingMs() / 1000.0).toLong()

    /** Test/helper hook to inspect active cooldown deadline. */
    fun activeUntilMs(): Long = snapshot().maxOfOrNull { it.untilMs } ?: 0

    fun clearForTest() {
        entries.clear()
        loaded = true
    }
}
