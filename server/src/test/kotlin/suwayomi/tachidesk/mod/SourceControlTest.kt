package suwayomi.tachidesk.mod

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import suwayomi.tachidesk.manga.impl.download.Downloader
import suwayomi.tachidesk.manga.impl.download.firstCandidateInSeries
import suwayomi.tachidesk.manga.impl.download.model.DownloadQueueItem
import suwayomi.tachidesk.manga.impl.download.selectSourcesToStart
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SourceControlTest {
    @Test
    fun `per-source gate allows only one permit and another source runs independently`() =
        runBlocking {
            SourceGate.resetForTest()
            val order = mutableListOf<String>()
            val first =
                async(Dispatchers.Default) {
                    SourceGate.withSourcePermit(1L) {
                        order.add("a-start")
                        delay(80)
                        order.add("a-end")
                    }
                }
            val second =
                async(Dispatchers.Default) {
                    delay(10)
                    SourceGate.withSourcePermit(1L) {
                        order.add("b-start")
                        delay(20)
                        order.add("b-end")
                    }
                }
            val other =
                async(Dispatchers.Default) {
                    delay(10)
                    SourceGate.withSourcePermit(2L) { order.add("other") }
                }
            first.await()
            second.await()
            other.await()
            assertEquals(1, SourceGate.maxConcurrentForTest(1L))
            assertTrue(order.indexOf("a-end") < order.indexOf("b-start"))
        }

    @Test
    fun `manual pause persists duration and resumes early or at expiry`() {
        SourcePause.clearForTest()
        val now = 1_000_000L
        for (days in listOf(1, 3, 5, 7)) {
            SourcePause.clearForTest()
            val record = SourcePause.pause(42L, days, setBy = "user:1", reason = "test", nowMs = now)
            assertEquals(now + days * 86_400_000L, record.pausedUntilMs)
            assertTrue(SourcePause.isPaused(42L, now + 1))
            assertFalse(SourcePause.isPaused(42L, record.pausedUntilMs))
        }
        SourcePause.clearForTest()
        SourcePause.pause(42L, 3, nowMs = now)
        assertTrue(SourcePause.resume(42L))
        assertFalse(SourcePause.isPaused(42L, now + 1))
        SourcePause.setForTest(SourcePauseRecord(7L, now, now + 50))
        assertEquals(listOf(7L), SourcePause.releaseExpired(now + 100))
        assertTrue(SourcePause.snapshot(now + 100).isEmpty())
        SourcePause.clearForTest()
    }

    @Test
    fun `pacing pauses per source between chapters and before switching series`() {
        assertEquals(5_000L, Downloader.CHAPTER_PAUSE_MS)
        assertEquals(60_000L, Downloader.SERIES_PAUSE_MS)
        assertEquals(5_000L, SourcePacing.CHAPTER_PAUSE_MS)
        assertEquals(60_000L, SourcePacing.SERIES_PAUSE_MS)

        val first = SourcePacing()
        assertEquals(0L, first.delayBeforeSeries(1))
        first.recordChapterFinished()
        assertEquals(5_000L, first.delayBeforeNextChapter())
        assertEquals(0L, first.delayBeforeNextChapter())
        first.recordChapterFinished()
        assertEquals(60_000L, first.delayBeforeSeries(2))
        assertEquals(0L, first.delayBeforeSeries(2))
        assertEquals(0L, first.delayBeforeNextChapter())

        // Every source has its own pacing state, so one source's 60 s switch does not block another source.
        val other = SourcePacing()
        assertEquals(0L, other.delayBeforeSeries(10))
        other.recordChapterFinished()
        assertEquals(5_000L, other.delayBeforeNextChapter())
        first.recordChapterFinished()
        assertEquals(60_000L, first.delayBeforeSeries(3))
        other.recordChapterFinished()
        assertEquals(5_000L, other.delayBeforeNextChapter())
    }

    @Test
    fun `page pacing caps one source to about 2-3 pages per second and keeps sources independent`() =
        runBlocking {
            assertEquals(400L, SourcePagePacing.PAGE_INTERVAL_MS)
            SourcePagePacing.resetForTest()
            val pacer = SourcePagePacer(pagePauseMs = 60)
            val started = System.nanoTime()
            repeat(3) { pacer.awaitTurn(1L) }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue(elapsedMs >= 100, "three page turns on one source should be paced, took ${elapsedMs}ms")
            val otherStart = System.nanoTime()
            pacer.awaitTurn(2L)
            val otherMs = (System.nanoTime() - otherStart) / 1_000_000
            assertTrue(otherMs < 40, "another source must not wait: ${otherMs}ms")
        }

    @Test
    fun `series scheduler does not reject current series behind another series in queue`() {
        val other = DownloadQueueItem(5162, 1, mangaId = 32, sourceId = 7537715367149829912L, pageCount = -1)
        val current = DownloadQueueItem(3839, 318, mangaId = 24, sourceId = 7537715367149829912L, pageCount = -1)
        val candidates = listOf(other, current)
        // Current series continues even though Salt Friend (manga 32) is first overall.
        assertEquals(current, firstCandidateInSeries(candidates, current))
        // Reordering another chapter of the current series ahead still pauses the later one.
        val currentEarlier = DownloadQueueItem(3838, 317, mangaId = 24, sourceId = 7537715367149829912L, pageCount = -1)
        assertEquals(currentEarlier, firstCandidateInSeries(listOf(other, currentEarlier, current), current))
    }

    @Test
    fun `parked and paused sources do not consume parallel downloader slots`() {
        val queued = listOf(100L, 200L, 300L, 400L, 500L, 600L)
        // Only 2 real sources are running; 100 and 200 are parked but still have active jobs in activeSourceIds.
        val chosen =
            selectSourcesToStart(
                queuedSourceIds = queued,
                activeSourceIds = setOf(100L, 200L),
                coolingSourceIds = setOf(100L, 200L),
                pausedSourceIds = emptySet(),
                maxParallel = 4,
            )
        assertEquals(listOf(300L, 400L, 500L, 600L), chosen)
        // Without parked sources, two occupied slots leave two slots.
        assertEquals(
            listOf(300L, 400L),
            selectSourcesToStart(
                queuedSourceIds = queued,
                activeSourceIds = setOf(100L, 200L),
                coolingSourceIds = emptySet(),
                pausedSourceIds = emptySet(),
                maxParallel = 4,
            ),
        )
        // Paused sources are skipped too; active parked downloaders do not occupy slots.
        assertEquals(
            listOf(400L, 500L, 600L),
            selectSourcesToStart(
                queuedSourceIds = queued,
                activeSourceIds = setOf(100L, 200L),
                coolingSourceIds = emptySet(),
                pausedSourceIds = setOf(100L, 200L, 300L),
                maxParallel = 4,
            ),
        )
        assertEquals(
            listOf(100L),
            selectSourcesToStart(
                queuedSourceIds = queued,
                activeSourceIds = emptySet(),
                coolingSourceIds = emptySet(),
                pausedSourceIds = setOf(200L),
                maxParallel = 1,
            ),
        )
    }

    @Test
    fun `manual pause persists to disk and reloads after restart`() {
        val dir = Files.createTempDirectory("source-pause-test").toFile()
        val file = File(dir, "source-pause.json")
        try {
            SourcePause.setStateFileForTest(file)
            val now = 2_000_000L
            val record = SourcePause.pause(42L, 3, setBy = "user:1", reason = "restart", nowMs = now)
            assertTrue(file.exists())
            assertTrue(file.length() > 0)

            SourcePause.reloadFromFileForTest()
            val loaded = SourcePause.record(42L, now + 1)
            assertTrue(loaded != null)
            assertEquals(record.pausedUntilMs, loaded!!.pausedUntilMs)
            assertEquals("user:1", loaded.setBy)
            assertEquals("restart", loaded.reason)

            assertTrue(SourcePause.resume(42L))
            SourcePause.reloadFromFileForTest()
            assertFalse(SourcePause.isPaused(42L, now + 1))
        } finally {
            SourcePause.setStateFileForTest(null)
            SourcePause.clearForTest()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `stall guard cancels zero activity but allows slow trickle`() {
        val trickle =
            object : InputStream() {
                private var sent = 0

                override fun read(): Int {
                    if (sent >= 4) return -1
                    Thread.sleep(60)
                    sent++
                    return 'x'.code
                }

                override fun read(
                    b: ByteArray,
                    off: Int,
                    len: Int,
                ): Int {
                    if (sent >= 4) return -1
                    Thread.sleep(60)
                    b[off] = 'x'.code.toByte()
                    sent++
                    return 1
                }
            }
        val bytes = StallGuardedInputStream(trickle, timeoutMs = 200).use { it.readBytes() }
        assertEquals(4, bytes.size)

        val hung =
            object : InputStream() {
                override fun read(): Int {
                    Thread.sleep(5_000)
                    return -1
                }
            }
        assertFailsWith<SourceStallException> {
            StallGuardedInputStream(hung, timeoutMs = 120).use { it.readBytes() }
        }
        assertFailsWith<SourceStallException> { throw SourceStallException() }
        assertTrue(SourceStallException() is IOException)
    }
}
