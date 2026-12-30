package suwayomi.tachidesk.mod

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
