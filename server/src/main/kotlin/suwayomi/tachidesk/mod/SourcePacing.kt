package suwayomi.tachidesk.mod

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-source scheduling state:
 * - one series at a time;
 * - [CHAPTER_PAUSE_MS] between chapters in the same series;
 * - [SERIES_PAUSE_MS] before switching to a new series.
 *
 * Each per-source Downloader owns its own instance, so one source's pause never
 * blocks another source.
 */
class SourcePacing(
    private val chapterPauseMs: Long = CHAPTER_PAUSE_MS,
    private val seriesPauseMs: Long = SERIES_PAUSE_MS,
) {
    companion object {
        const val CHAPTER_PAUSE_MS = 5_000L
        const val SERIES_PAUSE_MS = 60_000L
    }

    var currentSeriesId: Int? = null
        private set

    private var pauseBeforeNext = 0L

    /** Marks the previous chapter as finished/skipped/failed so the next one waits. */
    fun recordChapterFinished() {
        pauseBeforeNext = chapterPauseMs
    }

    /** Selects a new series (or first series) and returns the delay before starting it. */
    fun delayBeforeSeries(seriesId: Int): Long {
        val wait =
            if (currentSeriesId != null && currentSeriesId != seriesId) {
                seriesPauseMs
            } else {
                pauseBeforeNext
            }
        pauseBeforeNext = 0L
        currentSeriesId = seriesId
        return wait
    }

    /** Returns the delay before the next chapter in the current series. */
    fun delayBeforeNextChapter(): Long {
        val wait = pauseBeforeNext
        pauseBeforeNext = 0L
        return wait
    }

    fun reset() {
        currentSeriesId = null
        pauseBeforeNext = 0L
    }
}

/**
 * Minimum spacing between page requests for one source. Combined with the
 * per-source [SourceGate] permit this keeps one chapter/series at a time and
 * at most ~2.5 pages/sec (400 ms apart) so fast CDNs do not get hammered.
 * Archive-restored and local pages never pass through this gate.
 */
class SourcePagePacer(
    private val pagePauseMs: Long = SourcePagePacing.PAGE_INTERVAL_MS,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val locks = ConcurrentHashMap<Long, Mutex>()
    private val nextAllowedAt = ConcurrentHashMap<Long, Long>()

    suspend fun awaitTurn(sourceId: Long) {
        if (pagePauseMs <= 0) return
        locks.computeIfAbsent(sourceId) { Mutex() }.withLock {
            val now = nowMs()
            val next = nextAllowedAt[sourceId]
            if (next != null && now < next) {
                delay(next - now)
            }
            nextAllowedAt[sourceId] = nowMs() + pagePauseMs
        }
    }

    fun reset() {
        nextAllowedAt.clear()
    }
}

object SourcePagePacing {
    const val PAGE_INTERVAL_MS = 400L
    private val pacer = SourcePagePacer()

    suspend fun awaitTurn(sourceId: Long) = pacer.awaitTurn(sourceId)

    fun resetForTest() = pacer.reset()
}
