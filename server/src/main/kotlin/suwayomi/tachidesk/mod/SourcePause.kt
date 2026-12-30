package suwayomi.tachidesk.mod

import suwayomi.tachidesk.server.ApplicationDirs
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File

/**
 * LOCAL MOD: manual per-source pause with expiration (item 16).
 * Persisted at <dataRoot>/mod-state/source-pause.json so pauses survive restarts.
 */
data class SourcePauseRecord(
    val sourceId: Long,
    val pausedAtMs: Long,
    val pausedUntilMs: Long,
    val setBy: String? = null,
    val reason: String? = null,
)

private data class SourcePauseFile(
    val sources: List<SourcePauseRecord> = emptyList(),
)

object SourcePause {
    private const val DAY_MS = 86_400_000L
    private val mapper = jacksonObjectMapper()
    private val lock = Any()
    private val records = LinkedHashMap<Long, SourcePauseRecord>()

    @Volatile
    private var loaded = false

    @Volatile
    private var testStateFile: File? = null

    private fun stateFile(): File? =
        testStateFile ?: try {
            File(Injekt.get<ApplicationDirs>().dataRoot, "mod-state/source-pause.json")
        } catch (_: Exception) {
            null
        }

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            try {
                val file = stateFile()
                if (file != null && file.exists()) {
                    val parsed = mapper.readValue<SourcePauseFile>(file.readText())
                    parsed.sources.forEach { record -> records[record.sourceId] = record }
                }
            } catch (_: Exception) {
                // Keep working in memory when the data directory is unavailable (tests).
            }
            loaded = true
        }
    }

    private fun saveLocked() {
        try {
            val file = stateFile() ?: return
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(
                mapper
                    .writerWithDefaultPrettyPrinter()
                    .writeValueAsString(SourcePauseFile(records.values.toList())),
            )
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText())
                tmp.delete()
            }
        } catch (_: Exception) {
            // In-memory state still works (tests / unwritable data dir).
        }
    }

    fun pause(
        sourceId: Long,
        durationDays: Int,
        setBy: String? = null,
        reason: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): SourcePauseRecord {
        ensureLoaded()
        val days = durationDays.coerceIn(1, 30)
        val record =
            SourcePauseRecord(
                sourceId = sourceId,
                pausedAtMs = nowMs,
                pausedUntilMs = nowMs + days * DAY_MS,
                setBy = setBy,
                reason = reason,
            )
        synchronized(lock) {
            records[sourceId] = record
            saveLocked()
        }
        return record
    }

    fun resume(sourceId: Long): Boolean {
        ensureLoaded()
        return synchronized(lock) {
            val removed = records.remove(sourceId) != null
            if (removed) saveLocked()
            removed
        }
    }

    fun record(sourceId: Long, nowMs: Long = System.currentTimeMillis()): SourcePauseRecord? {
        ensureLoaded()
        return synchronized(lock) { records[sourceId]?.takeIf { it.pausedUntilMs > nowMs } }
    }

    fun isPaused(sourceId: Long, nowMs: Long = System.currentTimeMillis()): Boolean = record(sourceId, nowMs) != null

    fun pausedUntilMs(sourceId: Long, nowMs: Long = System.currentTimeMillis()): Long =
        record(sourceId, nowMs)?.pausedUntilMs ?: 0L

    /** Removes expired pauses and returns the source ids that just became active again. */
    fun releaseExpired(nowMs: Long = System.currentTimeMillis()): List<Long> {
        ensureLoaded()
        return synchronized(lock) {
            val expired =
                records.values
                    .filter { it.pausedUntilMs <= nowMs }
                    .map { it.sourceId }
            expired.forEach { records.remove(it) }
            if (expired.isNotEmpty()) saveLocked()
            expired
        }
    }

    fun snapshot(nowMs: Long = System.currentTimeMillis()): List<SourcePauseRecord> {
        ensureLoaded()
        return synchronized(lock) { records.values.filter { it.pausedUntilMs > nowMs } }
    }

    fun clearForTest() {
        synchronized(lock) {
            records.clear()
            loaded = true
        }
    }

    /** Test helper: bypass file loading and set a record directly in memory. */
    fun setForTest(record: SourcePauseRecord) {
        synchronized(lock) {
            records[record.sourceId] = record
            loaded = true
        }
    }

    /** Test helper: use an isolated file and reload it on the next operation (simulates a process restart). */
    fun setStateFileForTest(file: File?) {
        synchronized(lock) {
            testStateFile = file
            records.clear()
            loaded = false
        }
    }

    /** Test helper: drop in-memory records and force a re-read of the persisted file. */
    fun reloadFromFileForTest() {
        synchronized(lock) {
            records.clear()
            loaded = false
        }
    }
}
