package suwayomi.tachidesk.graphql

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.manga.impl.download.DownloadManager
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.MangaUserTable
import suwayomi.tachidesk.test.GraphQLTest
import suwayomi.tachidesk.test.clearTables
import suwayomi.tachidesk.test.createLibraryManga
import kotlin.test.Test
import kotlin.test.assertEquals

class DownloadMutationTest : GraphQLTest() {
    @Test
    fun enqueueDuplicateIdentityChaptersReturnImmediately() =
        runBlocking {
            DownloadManager.clear()
            val mangaId = createLibraryManga("DUPLICATE_ENQUEUE_TEST")
            val ids =
                transaction {
                    ChapterTable
                        .batchInsert(listOf("dup-a", "dup-b")) { url ->
                            this[ChapterTable.url] = url
                            this[ChapterTable.name] = "Same Chapter"
                            this[ChapterTable.chapter_number] = 1f
                            this[ChapterTable.sourceOrder] = 1
                            this[ChapterTable.manga] = mangaId
                            this[ChapterTable.memo] = JsonObject(emptyMap())
                        }.map { it[ChapterTable.id].value }
                }
            try {
                val first =
                    graphql(
                        """
                        mutation {
                            enqueueChapterDownloads(input: {ids: [${ids[0]}]}) {
                                downloadStatus { queue { chapter { id } } }
                            }
                        }
                        """.trimIndent(),
                    )
                first.assertNoErrors()
                val duplicateSingle =
                    graphql(
                        """
                        mutation {
                            enqueueChapterDownload(input: {id: ${ids[1]}}) {
                                downloadStatus { queue { chapter { id } } }
                            }
                        }
                        """.trimIndent(),
                    )
                duplicateSingle.assertNoErrors()
                val duplicateBatch =
                    graphql(
                        """
                        mutation {
                            enqueueChapterDownloads(input: {ids: [${ids[1]}]}) {
                                downloadStatus { queue { chapter { id } } }
                            }
                        }
                        """.trimIndent(),
                    )
                duplicateBatch.assertNoErrors()
            } finally {
                DownloadManager.dequeue(1, ids)
                clearTables(ChapterUserTable, ChapterTable, MangaUserTable, MangaTable)
            }
        }

    @Test
    fun startDownloaderReturnsStoppedForAnEmptyQueue() {
        runBlocking { DownloadManager.clear() }

        val response =
            graphql(
                """
                mutation {
                    startDownloader(input: {clientMutationId: "empty"}) {
                        clientMutationId
                        downloadStatus {
                            state
                            queue {
                                state
                            }
                        }
                    }
                }
                """.trimIndent(),
            )

        response.assertNoErrors()
        assertEquals("empty", response.dataPath("startDownloader", "clientMutationId"))
        assertEquals("STOPPED", response.dataPath("startDownloader", "downloadStatus", "state"))
        assertEquals(emptyList<Any>(), response.dataPath("startDownloader", "downloadStatus", "queue"))
    }
}
