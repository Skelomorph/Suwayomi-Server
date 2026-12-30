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
        assertEquals(null, SourceRateLimit.statusFrom(RuntimeException("request error! 500")))
        SourceRateLimit.clearForTest()
        assertTrue(SourceRateLimit.noteThrowable(7, RuntimeException("request error! 521")))
        assertTrue(SourceRateLimit.isCoolingDown(7))
        assertFalse(SourceRateLimit.noteThrowable(7, RuntimeException("request error! 500")))
        SourceRateLimit.clearForTest()
    }
}
