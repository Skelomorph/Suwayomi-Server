package suwayomi.tachidesk.mod

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * LOCAL MOD: one shared network permit per source (background downloader, on-demand
 * page serving, archive-miss page fetches) plus a 20 s zero-activity stall guard.
 * Slow transfers that keep delivering bytes are never cancelled; only 20 s without
 * any data/progress throws [SourceStallException].
 */
object SourceGate {
    const val STALL_TIMEOUT_MS = 20_000L

    private val locks = ConcurrentHashMap<Long, Mutex>()
    private val activeCounts = ConcurrentHashMap<Long, AtomicInteger>()
    private val maxConcurrent = ConcurrentHashMap<Long, AtomicInteger>()

    suspend fun <T> withSourcePermit(
        sourceId: Long,
        block: suspend () -> T,
    ): T {
        val lock = locks.computeIfAbsent(sourceId) { Mutex() }
        return lock.withLock {
            val active = activeCounts.computeIfAbsent(sourceId) { AtomicInteger(0) }.incrementAndGet()
            maxConcurrent.computeIfAbsent(sourceId) { AtomicInteger(0) }.updateAndGet { max ->
                if (active > max) active else max
            }
            try {
                block()
            } finally {
                activeCounts[sourceId]?.decrementAndGet()
            }
        }
    }

    suspend fun <T> withStallTimeout(
        timeoutMs: Long = STALL_TIMEOUT_MS,
        block: suspend () -> T,
    ): T =
        try {
            withTimeout(timeoutMs) { block() }
        } catch (_: TimeoutCancellationException) {
            throw SourceStallException(timeoutMs)
        }

    fun activeForTest(sourceId: Long): Int = activeCounts[sourceId]?.get() ?: 0

    fun maxConcurrentForTest(sourceId: Long): Int = maxConcurrent[sourceId]?.get() ?: 0

    fun resetForTest() {
        activeCounts.clear()
        maxConcurrent.clear()
    }
}

class SourceStallException(
    val timeoutMs: Long = SourceGate.STALL_TIMEOUT_MS,
    message: String = "Stalled - no data for 20 s",
) : IOException(message)

/**
 * Reads from [inner] on a worker thread with a per-read zero-activity timeout.
 * Any byte returned resets the 20 s window; on timeout the underlying stream is closed
 * and [SourceStallException] is thrown.
 */
class StallGuardedInputStream(
    private val inner: InputStream,
    private val timeoutMs: Long = SourceGate.STALL_TIMEOUT_MS,
) : InputStream() {
    private val executor =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "stall-guard").apply { isDaemon = true }
        }
    @Volatile
    private var closed = false

    override fun read(): Int {
        val single = ByteArray(1)
        val n = read(single, 0, 1)
        return if (n < 0) -1 else single[0].toInt() and 0xFF
    }

    override fun read(
        buffer: ByteArray,
        off: Int,
        len: Int,
    ): Int {
        if (closed) throw IOException("Stream closed")
        if (len == 0) return 0
        val future = executor.submit(Callable { inner.read(buffer, off, len) })
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            runCatching { inner.close() }
            throw SourceStallException(timeoutMs)
        } catch (e: ExecutionException) {
            val cause = e.cause
            when (cause) {
                is SourceStallException -> throw cause
                is IOException -> throw cause
                is RuntimeException -> throw cause
                else -> throw IOException(cause?.message ?: "Read failed", cause)
            }
        } catch (e: InterruptedException) {
            future.cancel(true)
            Thread.currentThread().interrupt()
            throw IOException("Interrupted while reading", e)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { inner.close() }
        executor.shutdownNow()
    }
}
