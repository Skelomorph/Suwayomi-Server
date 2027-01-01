package suwayomi.tachidesk.archive

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ArchiveBridgeTest {
    private lateinit var dir: File
    private lateinit var indexFile: File
    private lateinit var statusFile: File

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("archive-bridge-test").toFile()
        indexFile = File(dir, "archive-index.json")
        statusFile = File(dir, "archive-status.json")
        ArchiveBridge.resetForTest()
        ArchiveBridge.enabledOverride = true
        ArchiveBridge.indexPathOverride = indexFile.path
        ArchiveBridge.statusPathOverride = statusFile.path
    }

    @AfterTest
    fun tearDown() {
        ArchiveBridge.resetForTest()
        dir.deleteRecursively()
    }

    private fun writeIndex(vararg ids: Int) {
        val list = ids.joinToString(",")
        indexFile.writeText("""{"version":1,"chapterIds":[$list]}""")
    }

    private fun writeStatus(available: Boolean, checkedAt: Long = System.currentTimeMillis() / 1000L, reason: String? = null) {
        val reasonJson = if (reason == null) "null" else "\"$reason\""
        statusFile.writeText("""{"available":$available,"reason":$reasonJson,"checkedAt":$checkedAt}""")
    }

    @Test
    fun `disabled archive does not block or report warnings`() {
        ArchiveBridge.resetForTest()
        val status = ArchiveBridge.archiveStatus()
        assertEquals(false, status["enabled"])
        assertEquals(true, status["available"])
        assertEquals(false, status["fallbackBlocked"])
        assertEquals(ArchiveRestoreOutcome.NOT_ARCHIVED, ArchiveBridge.restoreFromArchive(1, 1, "Ch 1", null))
    }

    @Test
    fun `missing status blocks fallback for archived chapters without http`() {
        writeIndex(10, 20)
        val calls = AtomicInteger(0)
        val server = startServer(calls, 200)
        try {
            ArchiveBridge.baseUrlOverride = "http://127.0.0.1:${server.address.port}"
            val status = ArchiveBridge.archiveStatus()
            assertEquals(false, status["available"])
            assertEquals(true, status["stale"] == false)
            assertEquals(2, status["indexedChapters"])
            assertEquals(true, status["fallbackBlocked"])
            assertEquals(ArchiveRestoreOutcome.UNAVAILABLE, ArchiveBridge.restoreFromArchive(10, 1, "Ch 1", null))
            assertEquals(0, calls.get())
            assertEquals(ArchiveRestoreOutcome.NOT_ARCHIVED, ArchiveBridge.restoreFromArchive(99, 1, "Ch 99", null))
            assertEquals(0, calls.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `stale availability status blocks fallback`() {
        writeIndex(10)
        writeStatus(available = true, checkedAt = System.currentTimeMillis() / 1000L - 120)
        val status = ArchiveBridge.archiveStatus()
        assertEquals(false, status["available"])
        assertEquals(true, status["stale"])
        assertEquals(true, status["fallbackBlocked"])
        assertTrue((status["reason"] as String).contains("stale"))
    }

    @Test
    fun `missing index blocks fallback`() {
        writeStatus(available = true)
        val status = ArchiveBridge.archiveStatus()
        assertEquals(false, status["available"])
        assertEquals(false, status["indexAvailable"])
        assertEquals(true, status["fallbackBlocked"])
        val calls = AtomicInteger(0)
        val server = startServer(calls, 200)
        try {
            ArchiveBridge.baseUrlOverride = "http://127.0.0.1:${server.address.port}"
            assertEquals(ArchiveRestoreOutcome.UNAVAILABLE, ArchiveBridge.restoreFromArchive(10, 1, "Ch 1", null))
            assertEquals(0, calls.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `fresh available status restores indexed chapter over http`() {
        writeIndex(10)
        writeStatus(available = true)
        val calls = AtomicInteger(0)
        val server = startServer(calls, 200)
        try {
            ArchiveBridge.baseUrlOverride = "http://127.0.0.1:${server.address.port}"
            val status = ArchiveBridge.archiveStatus()
            assertEquals(true, status["available"])
            assertEquals(false, status["fallbackBlocked"])
            assertEquals(ArchiveRestoreOutcome.RESTORED, ArchiveBridge.restoreFromArchive(10, 5, "Ch 10", "Scan"))
            assertEquals(1, calls.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `indexed chapter restore errors wait instead of falling back`() {
        writeIndex(10)
        writeStatus(available = true)
        val calls = AtomicInteger(0)
        val response = AtomicReference(500)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/restore") { exchange ->
            calls.incrementAndGet()
            val code = response.get()
            val body = (if (code == 200) """{"restored":true}""" else """{"restored":false}""").toByteArray()
            exchange.sendResponseHeaders(code, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            ArchiveBridge.baseUrlOverride = "http://127.0.0.1:${server.address.port}"
            assertEquals(ArchiveRestoreOutcome.UNAVAILABLE, ArchiveBridge.restoreFromArchive(10, 5, "Ch 10", null))
            response.set(404)
            assertEquals(ArchiveRestoreOutcome.UNAVAILABLE, ArchiveBridge.restoreFromArchive(10, 5, "Ch 10", null))
            assertEquals(2, calls.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `invalid index file counts as unavailable`() {
        indexFile.writeText("not json")
        writeStatus(available = true)
        val status = ArchiveBridge.archiveStatus()
        assertEquals(false, status["indexAvailable"])
        assertEquals(false, status["available"])
        assertEquals(true, status["fallbackBlocked"])
        assertFalse(status["available"] as Boolean)
    }

    @Test
    fun `device confirm forwards ids to the archive service`() {
        writeIndex(10, 20)
        writeStatus(available = true)
        val seen = AtomicReference<String>("")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/confirm") { exchange ->
            seen.set(exchange.requestBody.readBytes().decodeToString())
            val body = """{"confirmed":[10],"deleted":[10]}""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            ArchiveBridge.baseUrlOverride = "http://127.0.0.1:${server.address.port}"
            assertTrue(ArchiveBridge.confirmDeviceDownloads(listOf(10, 10, -1)))
            assertTrue(seen.get().contains("10"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `device confirm fails without contacting http when archive is unavailable`() {
        writeIndex(10)
        val calls = AtomicInteger(0)
        val server = startServer(calls, 200)
        try {
            ArchiveBridge.baseUrlOverride = "http://127.0.0.1:${server.address.port}"
            assertFalse(ArchiveBridge.confirmDeviceDownloads(listOf(10)))
            assertEquals(0, calls.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `archived chapter ids are exposed only when enabled and indexed`() {
        ArchiveBridge.enabledOverride = false
        assertEquals(emptyList(), ArchiveBridge.archivedChapterIds())
        ArchiveBridge.enabledOverride = true
        assertEquals(null, ArchiveBridge.archivedChapterIds())
        writeIndex(30, 10, 20)
        assertEquals(listOf(10, 20, 30), ArchiveBridge.archivedChapterIds())
    }

    @Test
    fun `mirror index version 2 exposes series ids and chapter to series mapping`() {
        indexFile.writeText(
            """{"version":2,"chapterIds":[10,20],"mangaIds":[7],"chapterManga":{"10":7,"20":7}}""",
        )
        writeStatus(available = true)
        val status = ArchiveBridge.archiveStatus()
        assertEquals(2, status["indexedChapters"])
        assertEquals(1, status["indexedSeries"])
        assertEquals(listOf(7), ArchiveBridge.archivedMangaIds())
        assertEquals(mapOf(10 to 7, 20 to 7), ArchiveBridge.archivedChapterMangaMap())
        assertEquals(true, ArchiveBridge.isChapterArchived(10))
        assertEquals(false, ArchiveBridge.isChapterArchived(99))
    }

    private fun startServer(calls: AtomicInteger, code: Int): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/restore") { exchange ->
            calls.incrementAndGet()
            val body = ("""{"restored":${code == 200}}""").toByteArray()
            exchange.sendResponseHeaders(code, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        return server
    }
}
