package suwayomi.tachidesk.mod

import eu.kanade.tachiyomi.network.HttpException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SourceRateLimitTest {
    @Test
    fun `rate limit cooldown fails fast and resets on success`() {
        SourceRateLimit.clearForTest()
        assertFalse(SourceRateLimit.isCoolingDown(42))
        assertTrue(SourceRateLimit.noteFailure(42, 429))
        assertTrue(SourceRateLimit.isCoolingDown(42))
        assertTrue(SourceRateLimit.remainingMs(42) > 0)
        // Repeated failures while cooling do not extend the cooldown.
        val until = SourceRateLimit.activeUntilMs()
        assertFalse(SourceRateLimit.noteFailure(42, 429))
        assertEquals(until, SourceRateLimit.activeUntilMs())
        SourceRateLimit.noteSuccess(42)
        assertFalse(SourceRateLimit.isCoolingDown(42))
    }

    @Test
    fun `extracts upstream status from HttpException and wrapped source errors`() {
        assertEquals(429, SourceRateLimit.statusFrom(IllegalStateException(HttpException(429))))
        assertEquals(521, SourceRateLimit.statusFrom(RuntimeException("HTTP error 521")))
        assertEquals(429, SourceRateLimit.statusFrom(RuntimeException("request error! 429")))
        assertEquals(403, SourceRateLimit.statusFrom(RuntimeException("HTTP error 403")))
        assertEquals(500, SourceRateLimit.statusFrom(RuntimeException("request error! 500")))
        SourceRateLimit.clearForTest()
        assertTrue(SourceRateLimit.noteThrowable(7, RuntimeException("request error! 521")))
        assertTrue(SourceRateLimit.isCoolingDown(7))
        SourceRateLimit.clearForTest()
        assertTrue(SourceRateLimit.noteThrowable(7, RuntimeException("request error! 500")))
        SourceRateLimit.clearForTest()
    }

    @Test
    fun `all parked failure classes share 5m 15m 30m 1h 4h 12h retry schedule`() {
        val fiveMinutes = 5 * 60_000L
        val fifteenMinutes = 15 * 60_000L
        val halfHour = 30 * 60_000L
        val hour = 3_600_000L
        val fourHours = 4 * 3_600_000L
        val twelveHours = 12 * 3_600_000L
        val expected = listOf(fiveMinutes, fifteenMinutes, halfHour, hour, fourHours, twelveHours, twelveHours)
        val parkedKinds =
            listOf(
                SourceRateLimit.Kind.BLOCKED,
                SourceRateLimit.Kind.CHALLENGE,
                SourceRateLimit.Kind.RATE_LIMITED,
                SourceRateLimit.Kind.ORIGIN_DOWN,
                SourceRateLimit.Kind.SERVER_ERROR,
            )
        for (kind in parkedKinds) {
            for ((index, wait) in expected.withIndex()) {
                assertEquals(wait, SourceRateLimit.baseWaitMs(kind, index + 1), "$kind failure ${index + 1}")
            }
        }
        // Retry-After no longer overrides the shared retry schedule.
        assertEquals(fiveMinutes, SourceRateLimit.baseWaitMs(SourceRateLimit.Kind.RATE_LIMITED, 1, retryAfterMs = 120_000L))
        assertEquals(0L, SourceRateLimit.baseWaitMs(SourceRateLimit.Kind.MISSING, 1))
        assertEquals(0L, SourceRateLimit.baseWaitMs(SourceRateLimit.Kind.STALLED, 1))
    }

    @Test
    fun `truncated local cbz is a per-chapter error not a source park`() {
        val failure = SourceRateLimit.classify(java.util.zip.ZipException("Truncated ZIP file"))
        assertEquals(SourceRateLimit.Kind.LOCAL_ARCHIVE, failure.kind)
        assertFalse(failure.park)
        assertTrue(SourceRateLimit.describe(SourceRateLimit.Kind.LOCAL_ARCHIVE, 0).contains("not a source error"))
        SourceRateLimit.clearForTest()
        assertFalse(SourceRateLimit.noteThrowable(7, java.util.zip.ZipException("Truncated ZIP file")))
        assertFalse(SourceRateLimit.isCoolingDown(7))
        assertEquals(0L, SourceRateLimit.baseWaitMs(SourceRateLimit.Kind.LOCAL_ARCHIVE, 1))
    }

    @Test
    fun `park diagnostics capture failing chapter exception root cause and stack`() {
        SourceRateLimit.clearForTest()
        val error = IllegalStateException("outer", java.io.IOException("HTTP error 503"))
        assertTrue(
            SourceRateLimit.noteThrowable(
                9,
                error,
                chapterId = 12925,
                mangaId = 72,
                stage = "chapter download",
            ),
        )
        val state = SourceRateLimit.parkState(9)!!
        assertEquals(12925, state.chapterId)
        assertEquals(72, state.mangaId)
        assertEquals("chapter download", state.stage)
        assertEquals("IllegalStateException: outer", state.exception)
        assertEquals("IOException: HTTP error 503", state.rootCause)
        assertTrue((state.stackTop ?: "").contains("SourceRateLimitTest"))
        val wait = state.untilMs - state.updatedAt
        assertTrue(wait in 255_000L..345_000L, "first wait should be ~5 min with jitter, was $wait")
    }

    @Test
    fun `classifies failure classes and wording`() {
        assertEquals(SourceRateLimit.Kind.BLOCKED, SourceRateLimit.classify(RuntimeException("HTTP error 403 Attention Required! Sorry, you have been blocked")).kind)
        assertEquals(SourceRateLimit.Kind.CHALLENGE, SourceRateLimit.classify(RuntimeException("HTTP error 403 Just a moment")).kind)
        assertEquals(SourceRateLimit.Kind.RATE_LIMITED, SourceRateLimit.classify(RuntimeException("request error! 429 Retry-After: 90")).kind)
        assertEquals(90_000L, SourceRateLimit.classify(RuntimeException("request error! 429 Retry-After: 90")).retryAfterMs)
        assertEquals(SourceRateLimit.Kind.ORIGIN_DOWN, SourceRateLimit.classify(RuntimeException("HTTP error 522")).kind)
        assertEquals(SourceRateLimit.Kind.SERVER_ERROR, SourceRateLimit.classify(RuntimeException("request error! 500")).kind)
        val missing = SourceRateLimit.classify(RuntimeException("HTTP error 404"))
        assertEquals(SourceRateLimit.Kind.MISSING, missing.kind)
        assertFalse(missing.park)
        val stall = SourceRateLimit.classify(SourceStallException())
        assertEquals(SourceRateLimit.Kind.STALLED, stall.kind)
        assertFalse(stall.park)
        assertTrue(SourceRateLimit.describe(SourceRateLimit.Kind.STALLED, 0).contains("20 s"))
        assertTrue(SourceRateLimit.describe(SourceRateLimit.Kind.BLOCKED, 1_000L).contains("Blocked by Cloudflare"))
        assertTrue(SourceRateLimit.describe(SourceRateLimit.Kind.RATE_LIMITED, 1_000L, 45_000L).contains("429"))
    }
}
