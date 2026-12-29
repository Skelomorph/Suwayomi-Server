package suwayomi.tachidesk.mod

import java.time.Instant
import java.util.ArrayDeque

/**
 * LOCAL MOD: bounded telemetry for what the server is sending to clients.
 * Tracks active page transfers, recent page serving and archive restore activity
 * without logging secrets or file paths.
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
        val route: String? = null,
        val detail: String? = null,
    )

    private data class ActiveTransfer(
        val id: Long,
        val userId: Int,
        val deviceId: String?,
        val deviceName: String?,
        val mangaId: Int,
        val chapterIndex: Int,
        val pageIndex: Int,
        val startedAt: String,
        val startedNs: Long,
        var route: String? = null,
    )

    private data class Counters(
        var pagesServed: Long = 0,
        var bytesServed: Long = 0,
        var pageErrors: Long = 0,
        var archiveRestores: Long = 0,
        var archiveRestoreErrors: Long = 0,
        var archiveRestoreMisses: Long = 0,
        var localPages: Long = 0,
        var archiveRestoredPages: Long = 0,
        var sourceOnlinePages: Long = 0,
    )

    private val lock = Any()
    private val events = ArrayDeque<Event>()
    private val countersByUser = mutableMapOf<Int, Counters>()
    private val active = linkedMapOf<Long, ActiveTransfer>()
    private val archiveRestoredChapters = linkedMapOf<Int, Long>()
    private var nextTransferId = 1L
    private val startedAt = Instant.now().toString()

    private fun markArchiveRestored(chapterId: Int) {
        archiveRestoredChapters.remove(chapterId)
        archiveRestoredChapters[chapterId] = System.currentTimeMillis()
        while (archiveRestoredChapters.size > 5000) {
            archiveRestoredChapters.remove(archiveRestoredChapters.keys.first())
        }
    }

    /** True when this chapter was restored from the host archive (so page serving is archive-backed). */
    fun wasArchiveRestored(chapterId: Int): Boolean =
        synchronized(lock) { archiveRestoredChapters.containsKey(chapterId) }

    private fun counters(userId: Int): Counters = countersByUser.getOrPut(userId) { Counters() }

    private fun append(event: Event) {
        while (events.size >= MAX_EVENTS) events.removeFirst()
        events.addLast(event)
    }

    /** Register a page request that is currently in flight; see [finishPage]. */
    fun beginPage(
        userId: Int,
        deviceId: String?,
        deviceName: String?,
        mangaId: Int,
        chapterIndex: Int,
        pageIndex: Int,
    ): Long =
        synchronized(lock) {
            val id = nextTransferId++
            active[id] =
                ActiveTransfer(
                    id = id,
                    userId = userId,
                    deviceId = deviceId?.take(128),
                    deviceName = deviceName?.take(100),
                    mangaId = mangaId,
                    chapterIndex = chapterIndex,
                    pageIndex = pageIndex,
                    startedAt = Instant.now().toString(),
                    startedNs = System.nanoTime(),
                )
            id
        }

    fun setPageRoute(
        transferId: Long?,
        route: String?,
    ) {
        if (transferId == null || route == null) return
        synchronized(lock) {
            active[transferId]?.route = route
        }
    }

    fun finishPage(
        transferId: Long?,
        bytes: Long,
        durationMs: Long,
        ok: Boolean,
        error: String? = null,
        route: String? = null,
    ) {
        val transfer =
            synchronized(lock) {
                if (transferId != null) active.remove(transferId) else null
            }
        if (transfer != null) {
            recordPageServed(
                userId = transfer.userId,
                deviceId = transfer.deviceId,
                deviceName = transfer.deviceName,
                mangaId = transfer.mangaId,
                chapterIndex = transfer.chapterIndex,
                pageIndex = transfer.pageIndex,
                bytes = bytes,
                durationMs = durationMs,
                ok = ok,
                error = error,
                route = route ?: transfer.route,
            )
        }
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
        route: String? = null,
    ) {
        synchronized(lock) {
            val c = counters(userId)
            if (ok) {
                c.pagesServed++
                c.bytesServed += bytes.coerceAtLeast(0)
                when (route) {
                    "archive_restored" -> c.archiveRestoredPages++
                    "source_online" -> c.sourceOnlinePages++
                    else -> c.localPages++
                }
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
                    route = route,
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
        // Archive restores on the server downloader have no requesting device; client-triggered
        // page transfers carry their device on separate page events.
        synchronized(lock) {
            val c = counters(1)
            when (outcome) {
                "restored" -> {
                    c.archiveRestores++
                    markArchiveRestored(chapterId)
                }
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
            val activeNow =
                active.values
                    .filter { it.userId == userId }
                    .map {
                        mapOf(
                            "id" to it.id,
                            "startedAt" to it.startedAt,
                            "elapsedMs" to ((System.nanoTime() - it.startedNs) / 1_000_000).coerceAtLeast(0),
                            "deviceId" to it.deviceId,
                            "deviceName" to it.deviceName,
                            "mangaId" to it.mangaId,
                            "chapterIndex" to it.chapterIndex,
                            "pageIndex" to it.pageIndex,
                            "route" to it.route,
                        )
                    }
            mapOf(
                "startedAt" to startedAt,
                "serverTime" to Instant.now().toString(),
                "counters" to
                    mapOf(
                        "pagesServed" to c.pagesServed,
                        "bytesServed" to c.bytesServed,
                        "pageErrors" to c.pageErrors,
                        "localPages" to c.localPages,
                        "archiveRestoredPages" to c.archiveRestoredPages,
                        "sourceOnlinePages" to c.sourceOnlinePages,
                        "archiveRestores" to c.archiveRestores,
                        "archiveRestoreErrors" to c.archiveRestoreErrors,
                        "archiveRestoreMisses" to c.archiveRestoreMisses,
                        "activeTransfers" to activeNow.size,
                    ),
                "active" to activeNow,
                "recent" to visible,
            )
        }
}
