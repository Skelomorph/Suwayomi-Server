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
    fun `backoff timers follow error class schedule and caps`() {
        assertEquals(12 * 3_600_000L, SourceRateLimit.baseWaitMs(SourceRateLimit.Kind.BLOCKED, 1))
        assertEquals(24 * 3_600_000L, SourceRateLimit.baseWaitMs(SourceRateLimit.Kind.BLOCKED, 2))
        assertEquals(60_000L, SourceRateLimit.baseWaitMs(SourceRateLimit.Kind.RATE_LIMITED, 1))
        assertEquals(5 * 60_000L, SourceRateLimit.baseWaitMs(SourceRateLimit.Kind.RATE_LIMITED, 2))
        assertEquals(6 * 3_600_000L, SourceRateLimit.baseWaitMs(SourceRateLimit.Kind.RATE_LIMITED, 9))
        assertEquals(120_000L, SourceRateLimit.baseWaitMs(SourceRateLimit.Kind.RATE_LIMITED, 1, retryAfterMs = 120_000L))
        assertEquals(2 * 60_000L, SourceRateLimit.baseWaitMs(SourceRateLimit.Kind.ORIGIN_DOWN, 1))
        assertEquals(30 * 60_000L, SourceRateLimit.baseWaitMs(SourceRateLimit.Kind.ORIGIN_DOWN, 9))
        assertEquals(60_000L, SourceRateLimit.baseWaitMs(SourceRateLimit.Kind.SERVER_ERROR, 1))
        assertEquals(3_600_000L, SourceRateLimit.baseWaitMs(SourceRateLimit.Kind.SERVER_ERROR, 9))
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
