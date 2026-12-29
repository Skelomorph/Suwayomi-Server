package suwayomi.tachidesk.mod

import java.time.Instant
import java.util.ArrayDeque

/**
 * LOCAL MOD: bounded telemetry for what the server is sending to clients.
 * Tracks page serving and archive restore activity without logging secrets or file paths.
 */
object ModDistribution {
    private const val MAX_EVENTS = 250
    private const val MAX_SNAPSHOT_EVENTS = 120

    data class Event(
        val at: String,
        val kind: String,
        val userId: Int? = null,
        val deviceId: String? = null,
        val deviceName: String? = null,
        val mangaId: Int? = null,
        val chapterId: Int? = null,
        val chapterIndex: Int? = null,
        val pageIndex: Int? = null,
        val status: String = "ok",
        val bytes: Long = 0,
        val durationMs: Long = 0,
        val detail: String? = null,
    )

    private data class Counters(
        var pagesServed: Long = 0,
        var bytesServed: Long = 0,
        var pageErrors: Long = 0,
        var archiveRestores: Long = 0,
        var archiveRestoreErrors: Long = 0,
        var archiveRestoreMisses: Long = 0,
    )

    private val lock = Any()
    private val events = ArrayDeque<Event>()
    private val countersByUser = mutableMapOf<Int, Counters>()
    private val startedAt = Instant.now().toString()

    private fun counters(userId: Int): Counters = countersByUser.getOrPut(userId) { Counters() }

    private fun append(event: Event) {
        while (events.size >= MAX_EVENTS) events.removeFirst()
        events.addLast(event)
    }

    fun recordPageServed(
        userId: Int,
        deviceId: String?,
        deviceName: String?,
        mangaId: Int,
        chapterIndex: Int,
        pageIndex: Int,
        bytes: Long,
        durationMs: Long,
        ok: Boolean,
        error: String? = null,
    ) {
        synchronized(lock) {
            val c = counters(userId)
            if (ok) {
                c.pagesServed++
                c.bytesServed += bytes.coerceAtLeast(0)
            } else {
                c.pageErrors++
            }
            append(
                Event(
                    at = Instant.now().toString(),
                    kind = "page",
                    userId = userId,
                    deviceId = deviceId?.take(128),
                    deviceName = deviceName?.take(100),
                    mangaId = mangaId,
                    chapterIndex = chapterIndex,
                    pageIndex = pageIndex,
                    status = if (ok) "served" else "error",
                    bytes = if (ok) bytes.coerceAtLeast(0) else 0,
                    durationMs = durationMs.coerceAtLeast(0),
                    detail = error?.take(200),
                ),
            )
        }
    }

    fun recordArchiveRestore(
        chapterId: Int,
        mangaId: Int,
        ok: Boolean,
        outcome: String,
        durationMs: Long,
    ) {
        // Archive restores happen on behalf of a requesting client; attribute to the default
        // authenticated user only in the aggregate page. Per-request page events carry the
        // requesting user/device identifiers.
        synchronized(lock) {
            val c = counters(1)
            when (outcome) {
                "restored" -> c.archiveRestores++
                "not_archived" -> c.archiveRestoreMisses++
                else -> c.archiveRestoreErrors++
            }
            append(
                Event(
                    at = Instant.now().toString(),
                    kind = "archive_restore",
                    mangaId = mangaId,
                    chapterId = chapterId,
                    status = outcome,
                    bytes = 0,
                    durationMs = durationMs.coerceAtLeast(0),
                ),
            )
        }
    }

    fun snapshot(userId: Int): Map<String, Any?> =
        synchronized(lock) {
            val c = countersByUser[userId] ?: Counters()
            val visible = events.filter { it.userId == userId || it.userId == null }.takeLast(MAX_SNAPSHOT_EVENTS)
            mapOf(
                "startedAt" to startedAt,
                "serverTime" to Instant.now().toString(),
                "counters" to
                    mapOf(
                        "pagesServed" to c.pagesServed,
                        "bytesServed" to c.bytesServed,
                        "pageErrors" to c.pageErrors,
                        "archiveRestores" to c.archiveRestores,
                        "archiveRestoreErrors" to c.archiveRestoreErrors,
                        "archiveRestoreMisses" to c.archiveRestoreMisses,
                    ),
                "recent" to visible,
            )
        }
}
