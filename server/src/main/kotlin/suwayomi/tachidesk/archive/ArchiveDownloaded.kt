package suwayomi.tachidesk.archive

import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.manga.model.table.getWithUserData

/**
 * Archive-aware download counts.
 *
 * Archived chapters are considered downloaded on the server even after their local CBZ has been
 * purged, so count queries must include them. Only chapters that still exist in the chapter table
 * are counted; archived entries whose chapter was replaced or removed are ignored.
 *
 * Must be called inside an Exposed transaction.
 */
object ArchiveDownloaded {
    private const val ID_CHUNK = 500

    /** Returns downloaded chapter counts (local or archived) keyed by each requested manga id. */
    fun downloadCountsByManga(
        userId: Int,
        mangaIds: Collection<Int>,
    ): Map<Int, Int> {
        val requested = mangaIds.distinct()
        if (requested.isEmpty()) return emptyMap()
        val requestedSet = requested.toSet()
        val idsByManga = mutableMapOf<Int, MutableSet<Int>>()

        val archived = ArchiveBridge.archivedChapterIdSet()
        val mapping = ArchiveBridge.archivedChapterMangaMap()
        val archivedCandidates =
            if (archived.isEmpty()) {
                emptyList()
            } else if (mapping.isNotEmpty()) {
                archived.filter { chapterId -> mapping[chapterId]?.let { it in requestedSet } == true }
            } else {
                archived.toList()
            }

        for (chunk in archivedCandidates.chunked(ID_CHUNK)) {
            ChapterTable
                .select(ChapterTable.id, ChapterTable.manga)
                .where { ChapterTable.id inList chunk }
                .forEach { row ->
                    val mangaId = row[ChapterTable.manga].value
                    if (mangaId in requestedSet) {
                        idsByManga.getOrPut(mangaId) { mutableSetOf() }.add(row[ChapterTable.id].value)
                    }
                }
        }

        // Local per-user downloads are merged by chapter id so archived + local never double counts.
        for (chunk in requested.chunked(ID_CHUNK)) {
            ChapterTable
                .getWithUserData(userId)
                .select(ChapterTable.id, ChapterTable.manga)
                .where { (ChapterTable.manga inList chunk) and (ChapterUserTable.isDownloaded eq true) }
                .forEach { row ->
                    val mangaId = row[ChapterTable.manga].value
                    idsByManga.getOrPut(mangaId) { mutableSetOf() }.add(row[ChapterTable.id].value)
                }
        }

        return requested.associateWith { idsByManga[it]?.size ?: 0 }
    }
}
