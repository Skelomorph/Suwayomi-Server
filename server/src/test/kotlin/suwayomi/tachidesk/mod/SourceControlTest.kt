package suwayomi.tachidesk.mod

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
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
