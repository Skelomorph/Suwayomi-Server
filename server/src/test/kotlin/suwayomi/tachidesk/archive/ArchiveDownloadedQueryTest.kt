package suwayomi.tachidesk.archive

import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.test.GraphQLTest
import suwayomi.tachidesk.test.clearTables
import suwayomi.tachidesk.test.createChapters
import suwayomi.tachidesk.test.createLibraryManga
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class ArchiveDownloadedQueryTest : GraphQLTest() {
    private lateinit var dir: File
    private lateinit var indexFile: File

    @BeforeEach
    fun setUp() {
        dir = Files.createTempDirectory("archive-downloaded-test").toFile()
        indexFile = File(dir, "archive-index.json")
        ArchiveBridge.resetForTest()
        ArchiveBridge.enabledOverride = true
        ArchiveBridge.indexPathOverride = indexFile.path
        ArchiveBridge.statusPathOverride = File(dir, "archive-status.json").path
    }

    @AfterEach
    fun tearDown() {
        ArchiveBridge.resetForTest()
        dir.deleteRecursively()
        clearTables(ChapterTable, MangaTable)
    }

    @Test
    fun `archived chapters count as downloaded in chapter queries and manga counts`() {
        val mangaId = createLibraryManga("Manga")
        createChapters(mangaId, 3, read = false)
        val chapterIds =
            transaction {
                ChapterTable
                    .selectAll()
                    .where { ChapterTable.manga eq mangaId }
                    .orderBy(ChapterTable.sourceOrder to SortOrder.ASC)
                    .map { it[ChapterTable.id].value }
            }
        val archivedId = chapterIds[1]
        indexFile.writeText(
            """{"version":2,"chapterIds":[$archivedId],"mangaIds":[$mangaId],"chapterManga":{"$archivedId":$mangaId}}""",
        )

        val response =
            graphql(
                """
                query(${'$'}mangaId: Int!) {
                    chapters(condition: { mangaId: ${'$'}mangaId }) {
                        nodes { id user { isDownloaded } }
                    }
                    archived: chapters(condition: { mangaId: ${'$'}mangaId, isDownloaded: true }) {
                        totalCount
                    }
                    unarchived: chapters(
                        condition: { mangaId: ${'$'}mangaId },
                        filter: { isDownloaded: { equalTo: false } },
                    ) {
                        totalCount
                    }
                    manga(id: ${'$'}mangaId) {
                        user { downloadCount }
                    }
                }
                """.trimIndent(),
                mapOf("mangaId" to mangaId),
            )
        response.assertNoErrors()

        val nodes = response.dataPath("chapters", "nodes") as List<*>
        val downloadedById =
            nodes.associate {
                val node = it as Map<*, *>
                val user = node["user"] as Map<*, *>
                node["id"].toString() to (user["isDownloaded"] == true)
            }
        assertEquals(false, downloadedById[chapterIds[0].toString()])
        assertEquals(true, downloadedById[archivedId.toString()])
        assertEquals(false, downloadedById[chapterIds[2].toString()])
        assertEquals(1, response.dataPath("archived", "totalCount"))
        assertEquals(2, response.dataPath("unarchived", "totalCount"))
        assertEquals(1, response.dataPath("manga", "user", "downloadCount"))
    }
}
