package suwayomi.tachidesk.manga.impl.download

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import android.app.Application
import android.content.Context
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.batchUpsert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import suwayomi.tachidesk.graphql.types.ChapterDownloadReorder
import suwayomi.tachidesk.manga.impl.download.model.DownloadChapter
import suwayomi.tachidesk.manga.impl.download.model.DownloadQueueItem
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Downloading
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Error
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Finished
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Pending
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Queued
import suwayomi.tachidesk.manga.impl.download.model.DownloadStatus
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdate
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdateType
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdates
import suwayomi.tachidesk.manga.impl.download.model.OldDownloadStatus
import suwayomi.tachidesk.manga.impl.download.model.Status
import suwayomi.tachidesk.archive.ArchiveBridge
import suwayomi.tachidesk.mod.SourcePause
import suwayomi.tachidesk.mod.SourcePauseRecord
import suwayomi.tachidesk.mod.SourceRateLimit
import suwayomi.tachidesk.manga.model.dataclass.ChapterDataClass
import suwayomi.tachidesk.manga.model.dataclass.MangaDataClass
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.toDataClass
import suwayomi.tachidesk.server.serverConfig
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.reflect.jvm.jvmName
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}

/**
 * Picks source ids to start without letting manually paused or cooling-down (parked) sources
 * consume parallel downloader slots. Exposed for tests.
 */
internal fun selectSourcesToStart(
    queuedSourceIds: List<Long>,
    activeSourceIds: Set<Long>,
    coolingSourceIds: Set<Long>,
    pausedSourceIds: Set<Long>,
    maxParallel: Int,
): List<Long> {
    val occupied = activeSourceIds.count { it !in coolingSourceIds && it !in pausedSourceIds }
    val slots = (maxParallel - occupied).coerceAtLeast(0)
    if (slots == 0) return emptyList()
    return queuedSourceIds
        .asSequence()
        .distinct()
        .filter { it !in activeSourceIds && it !in coolingSourceIds && it !in pausedSourceIds }
        .take(slots)
        .toList()
}

@OptIn(FlowPreview::class)
object DownloadManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val downloadQueue = CopyOnWriteArrayList<DownloadQueueItem>()
    private val downloadUpdates = CopyOnWriteArraySet<DownloadUpdate>()
    private val downloaders = ConcurrentHashMap<Long, Downloader>()

    private const val DOWNLOAD_QUEUE_KEY = "downloadQueueKey"
    private val sharedPreferences =
        Injekt.get<Application>().getSharedPreferences(DownloadManager::class.jvmName, Context.MODE_PRIVATE)

    private fun loadDownloadQueue(): List<Int> =
        sharedPreferences
            .getStringSet(DOWNLOAD_QUEUE_KEY, emptySet())
            ?.mapNotNull {
                it.toInt()
            }.orEmpty()

    private fun saveDownloadQueue() {
        sharedPreferences
            .edit()
            .putStringSet(DOWNLOAD_QUEUE_KEY, downloadQueue.map { it.chapterId.toString() }.toSet())
            .commit()
    }

    private fun triggerSaveDownloadQueue() {
        scope.launch { saveQueueFlow.emit(Unit) }
    }

    private fun handleDownloadUpdate(
        immediate: Boolean,
        download: DownloadUpdate? = null,
    ) {
        notifyAllClients(immediate, listOfNotNull(download))
    }

    /** Admin troubleshooting: clear a source park and optionally skip its failing chapter. */
    fun retrySource(
        sourceId: Long,
        skipFailing: Boolean = false,
    ): Map<String, Any?> {
        val park = SourceRateLimit.parkState(sourceId)
        var skippedChapterId: Int? = null
        if (skipFailing) {
            val failingId = park?.chapterId
            val item = failingId?.let { id -> downloadQueue.firstOrNull { it.chapterId == id } }
            if (item != null) {
                item.state = Error
                item.progress = 0f
                item.errorCode = "SKIPPED_ADMIN"
                item.errorMessage = "Skipped from server troubleshooting"
                skippedChapterId = item.chapterId
                notifyAllClients(false, listOf(DownloadUpdate(DownloadUpdateType.ERROR, item, -1)))
            }
        }
        SourceRateLimit.noteSuccess(sourceId)
        downloadQueue
            .filter { it.sourceId == sourceId && it.state == Queued && it.errorCode != null }
            .forEach {
                it.errorCode = null
                it.errorMessage = null
                it.progress = 0f
            }
        triggerSaveDownloadQueue()
        notifyAllClients()
        refreshDownloaders()
        return linkedMapOf(
            "ok" to true,
            "sourceId" to sourceId.toString(),
            "skippedChapterId" to skippedChapterId,
        )
    }

    fun restoreAndResumeDownloads() {
        scope.launch {
            logger.debug { "restoreAndResumeDownloads: Restore download queue..." }
            enqueue(loadDownloadQueue())
            // Restore manual per-source pause state on restart.
            val pausedIds = SourcePause.snapshot().map { it.sourceId }.toSet()
            if (pausedIds.isNotEmpty()) {
                downloadQueue.filter { it.sourceId in pausedIds && it.state != Finished }.forEach { it.state = Pending }
            }

            if (downloadQueue.any { it.state != Pending && it.state != Error }) {
                logger.info { "restoreAndResumeDownloads: Restored download queue, starting downloads..." }
            }
        }
    }

    private val notifyFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    @Deprecated("Replaced with updatesFlow", replaceWith = ReplaceWith("updatesFlow"))
    private val statusFlow = MutableSharedFlow<DownloadStatus>()

    @Deprecated("Replaced with updates", replaceWith = ReplaceWith("updates"))
    val status = statusFlow.onStart { emit(getStatus()) }

    private val updatesFlow = MutableSharedFlow<DownloadUpdates>()
    val updates = updatesFlow.onStart { emit(getDownloadUpdates(addInitial = true)) }

    init {
        scope.launch {
            notifyFlow.sample(1.seconds).collect {
                notifyAllClients(immediate = true, gqlEmit = true)
            }
        }
    }

    private val saveQueueFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    init {
        saveQueueFlow.onEach { saveDownloadQueue() }.launchIn(scope)
    }

    private fun notifyAllClients(
        immediate: Boolean = false,
        downloads: List<DownloadUpdate> = emptyList(),
        gqlEmit: Boolean = false,
    ) {
        val outdatedUpdates =
            downloadUpdates.filter { update ->
                downloads.any { download ->
                    download.downloadQueueItem.chapterId ==
                        update.downloadQueueItem.chapterId
                }
            }
        downloadUpdates.removeAll(outdatedUpdates.toSet())
        downloadUpdates.addAll(downloads)

        // There is a problem where too many immediate updates can cause the client to lag out (e.g., in case it has to
        // update the queue in the cache based on the updates).
        // This happens in case e.g., a source is broken and all its downloads error out basically immediately.
        // With each errored out download, a new one starts, which causes an immediate notification to the clients.
        // While the immediate notification functionality is no longer needed for the latest graphql download subscription,
        // it is still required for the deprecated version as well as the rest api subscription.
        if (gqlEmit) {
            val updates = getDownloadUpdates()

            downloadUpdates.clear()

            scope.launch {
                updatesFlow.emit(updates)
            }
        }

        if (immediate) {
            val status = getStatus()
            scope.launch {
                statusFlow.emit(status)
            }

            return
        }

        scope.launch {
            notifyFlow.emit(Unit)
        }
    }

    // Report queued/downloading chapters as available so Tsumiru on-device downloads fetch
    // pages instead of giving up while waiting on the server queue.
    fun isChapterPending(chapterId: Int): Boolean =
        downloadQueue.any {
            it.chapterId == chapterId && (it.state == Queued || it.state == Downloading)
        }

    fun getStatus(): DownloadStatus =
        DownloadStatus(
            if (downloaders.values.any { it.isActive }) {
                Status.Started
            } else {
                Status.Stopped
            },
            downloadQueue.toList(),
        )

    fun getOldStatus(status: DownloadStatus): OldDownloadStatus =
        OldDownloadStatus(
            status.status,
            run {
                val items = status.queue.filter { it.state != Pending }
                val mangaIds = items.map { it.mangaId }.toSet()
                val chapterIds = items.map { it.chapterId }.toSet()
                transaction {
                    val mangas =
                        MangaTable
                            .selectAll()
                            .where { MangaTable.id inList mangaIds }
                            .associateBy({ it[MangaTable.id].value }, { MangaTable.toDataClass(it) })
                    val chapters =
                        ChapterTable
                            .selectAll()
                            .where { ChapterTable.id inList chapterIds }
                            .associateBy({ it[ChapterTable.id].value }, { ChapterTable.toDataClass(it) })
                    items.mapNotNull {
                        DownloadChapter(
                            it.chapterIndex,
                            it.mangaId,
                            chapters[it.chapterId] ?: return@mapNotNull null,
                            mangas[it.mangaId] ?: return@mapNotNull null,
                            it.state,
                            it.progress,
                            it.tries,
                            it.errorMessage,
                        )
                    }
                }
            },
        )

    private fun getDownloadUpdates(addInitial: Boolean = false): DownloadUpdates =
        DownloadUpdates(
            if (downloaders.values.any { it.isActive }) {
                Status.Started
            } else {
                Status.Stopped
            },
            downloadUpdates.toList(),
            if (addInitial) downloadQueue.toList() else null,
        )

    private val downloaderWatch = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    init {
        scope.launch {
            while (true) {
                kotlinx.coroutines.delay(5_000)
                runCatching {
                    resumeExpiredPauses()
                    // Wakes sources whose park/cooldown expired while their downloader was stopped.
                    refreshDownloaders()
                }
            }
        }
        serverConfig.subscribeTo(serverConfig.maxSourcesInParallel, { maxSourcesInParallel ->
            val runningDownloaders = downloaders.values.filter { it.isActive }
            var downloadersToStop = runningDownloaders.size - maxSourcesInParallel

            logger.debug { "Max sources in parallel changed to $maxSourcesInParallel (running downloaders ${runningDownloaders.size})" }

            if (downloadersToStop > 0) {
                runningDownloaders.takeWhile {
                    it.stop()
                    --downloadersToStop > 0
                }
            } else {
                refreshDownloaders()
            }
        })

        scope.launch {
            downloaderWatch.sample(1.seconds).collect {
                resumeExpiredPauses()
                val activeSourceIds = downloaders.values.filter { it.isActive }.map { it.sourceId }.toSet()
                val coolingSourceIds = SourceRateLimit.snapshot().map { it.sourceId }.toSet()
                val pausedSourceIds = SourcePause.snapshot().map { it.sourceId }.toSet()
                val availableDownloads =
                    downloadQueue.filter {
                        it.state != Error && it.state != Pending
                    }
                val toStart =
                    selectSourcesToStart(
                        queuedSourceIds = availableDownloads.map { it.sourceId },
                        activeSourceIds = activeSourceIds,
                        coolingSourceIds = coolingSourceIds,
                        pausedSourceIds = pausedSourceIds,
                        maxParallel = serverConfig.maxSourcesInParallel.value,
                    )
                val occupiedSlots = activeSourceIds.count { it !in coolingSourceIds && it !in pausedSourceIds }
                logger.info {
                    "Running: $occupiedSlots, " +
                        "Queued: ${availableDownloads.count { it.sourceId !in coolingSourceIds && it.sourceId !in pausedSourceIds }}, " +
                        "Pending: ${downloadQueue.count { it.state == Pending }}, " +
                        "Failed: ${downloadQueue.count { it.state == Error }}"
                }

                if (toStart.isNotEmpty()) {
                    toStart.map { getDownloader(it) }.forEach { it.start() }
                    notifyAllClients()
                }
            }
        }
    }

    private fun refreshDownloaders() {
        scope.launch {
            downloaderWatch.emit(Unit)
        }
    }

    private fun getDownloader(sourceId: Long) =
        downloaders.getOrPut(sourceId) {
            Downloader(
                scope = scope,
                sourceId = sourceId,
                downloadQueue = downloadQueue,
                notifier = ::handleDownloadUpdate,
                onComplete = ::refreshDownloaders,
                onDownloadFinished = ::triggerSaveDownloadQueue,
            )
        }

    /**
     * Marks the given chapters as download-requested for [userId] and returns the chapter ids
     * that don't have a shared download on disk yet.
     */
    fun enqueue(
        userId: Int,
        chapterIds: List<Int>,
    ): List<Int> {
        if (chapterIds.isEmpty()) return emptyList()

        val chapterIds =
            transaction {
                val isDownloadedById =
                    ChapterTable
                        .select(ChapterTable.id, ChapterTable.isDownloaded)
                        .where { ChapterTable.id inList chapterIds }
                        .associate { it[ChapterTable.id].value to it[ChapterTable.isDownloaded] }

                // a client can still hold the ids of chapters that a chapter list refresh replaced, which must not fail the others
                val missingChapterIds = chapterIds.filter { it !in isDownloadedById }
                if (missingChapterIds.isNotEmpty()) {
                    logger.info { "Skipping the download of chapters that don't exist: $missingChapterIds" }
                }
                val existingChapterIds = chapterIds.filter { it in isDownloadedById }
                if (existingChapterIds.isEmpty()) return@transaction emptyList()

                ChapterUserTable.batchUpsert(existingChapterIds, ChapterUserTable.chapter, ChapterUserTable.user) { chapterId ->
                    this[ChapterUserTable.user] = userId
                    this[ChapterUserTable.chapter] = chapterId
                    this[ChapterUserTable.isDownloadRequested] = true
                }

                val archivedChapterIds = ArchiveBridge.archivedChapterIdSet()
                val chapterIdsToEnqueue =
                    existingChapterIds.filter { isDownloadedById[it] == false && it !in archivedChapterIds }.toSet()

                // the shared download or archive copy already exists, so it counts as downloaded for the user right away
                val chapterIdsAlreadyDownloaded =
                    existingChapterIds.filter { it !in chapterIdsToEnqueue && it !in archivedChapterIds }
                if (chapterIdsAlreadyDownloaded.isNotEmpty()) {
                    ChapterUserTable.update({
                        (ChapterUserTable.user eq userId) and
                            (ChapterUserTable.chapter inList chapterIdsAlreadyDownloaded)
                    }) {
                        it[ChapterUserTable.isDownloaded] = true
                    }
                }

                chapterIdsToEnqueue.toList()
            }

        enqueue(chapterIds)

        return chapterIds
    }

    fun enqueue(chapterIds: List<Int>) {
        if (chapterIds.isEmpty()) return

        val chapters =
            transaction {
                (ChapterTable innerJoin MangaTable)
                    .selectAll()
                    .where { ChapterTable.id inList chapterIds }
                    .orderBy(ChapterTable.manga)
                    .orderBy(ChapterTable.sourceOrder)
                    .toList()
            }

        val mangas =
            transaction {
                chapters
                    .distinctBy { chapter -> chapter[MangaTable.id] }
                    .map { MangaTable.toDataClass(it) }
                    .associateBy { it.id }
            }

        val inputPairs =
            transaction {
                chapters.map {
                    Pair(
                        // this should be safe because mangas is created above from chapters
                        mangas[it[ChapterTable.manga].value]!!,
                        ChapterTable.toDataClass(it),
                    )
                }
            }

        addMultipleToQueue(inputPairs)
    }

    private fun chapterIdentityKey(
        mangaId: Int,
        chapterNumber: Float,
        name: String,
        scanlator: String?,
    ): String = "$mangaId|$chapterNumber|${name.trim().lowercase()}|${scanlator?.trim()?.lowercase().orEmpty()}"

    /**
     * Tries to add multiple inputs to queue
     * If any of inputs was actually added to queue, starts the queue
     */
    private fun addMultipleToQueue(inputs: List<Pair<MangaDataClass, ChapterDataClass>>) {
        val size = downloadQueue.size
        val queueIds = downloadQueue.map { it.chapterId }
        val existingIdentities =
            if (queueIds.isEmpty()) {
                emptyMap()
            } else {
                transaction {
                    ChapterTable
                        .select(ChapterTable.id, ChapterTable.manga, ChapterTable.chapter_number, ChapterTable.name, ChapterTable.scanlator)
                        .where { ChapterTable.id inList queueIds }
                        .associate { row ->
                            row[ChapterTable.id].value to
                                chapterIdentityKey(
                                    row[ChapterTable.manga].value,
                                    row[ChapterTable.chapter_number],
                                    row[ChapterTable.name],
                                    row[ChapterTable.scanlator],
                                )
                        }
                }
            }
        val identityToQueueId = mutableMapOf<String, Int>()
        downloadQueue.forEach { item ->
            existingIdentities[item.chapterId]?.let { key -> identityToQueueId.putIfAbsent(key, item.chapterId) }
        }
        val accepted = mutableListOf<Pair<MangaDataClass, ChapterDataClass>>()
        val configuredCap = serverConfig.maxDownloadQueueSize.value
        val maxQueueItems = if (configuredCap > 0) configuredCap else Int.MAX_VALUE
        var activeCount = downloadQueue.count { it.state != Pending && it.state != Finished }
        for ((manga, chapter) in inputs) {
            val key = chapterIdentityKey(manga.id, chapter.chapterNumber, chapter.name, chapter.scanlator)
            val existingId = identityToQueueId[key]
            if (existingId != null && existingId != chapter.id) {
                logger.info { "Skipping duplicate queue chapter ${chapter.id} (already queued as $existingId): ${chapter.name}" }
                continue
            }
            if (existingId != chapter.id) {
                if (configuredCap > 0 && activeCount >= maxQueueItems) {
                    logger.info { "Queue backpressure cap $maxQueueItems reached; skipping chapter ${chapter.id}" }
                    continue
                }
                activeCount++
            }
            if (existingId == null) identityToQueueId[key] = chapter.id
            accepted.add(manga to chapter)
        }
        val addedChapters = accepted.mapNotNull { addToQueue(it.first, it.second) }
        if (addedChapters.isNotEmpty()) {
            start()
            notifyAllClients(
                false,
                addedChapters.mapIndexed { index, item ->
                    DownloadUpdate(
                        DownloadUpdateType.QUEUED,
                        item,
                        size + index,
                    )
                },
            )
            triggerSaveDownloadQueue()
        }
    }

    /**
     * Tries to add chapter to queue.
     * If chapter is added, returns the created DownloadChapter, otherwise returns null
     */
    private fun addToQueue(
        manga: MangaDataClass,
        chapter: ChapterDataClass,
    ): DownloadQueueItem? {
        val downloadChapter = downloadQueue.firstOrNull { it.chapterId == chapter.id }

        val addToQueue = downloadChapter == null
        if (addToQueue) {
            val newDownloadChapter =
                DownloadQueueItem(
                    chapter.id,
                    chapter.index,
                    manga.id,
                    manga.sourceId.toLong(),
                    downloadQueue.size,
                )
            downloadQueue.add(newDownloadChapter)
            logger.debug { "Added chapter ${chapter.id} to download queue ($newDownloadChapter)" }
            return newDownloadChapter
        }

        val retryDownload = downloadChapter.state == Error
        if (retryDownload) {
            logger.debug { "Chapter ${chapter.id} download failed, retry download ($downloadChapter)" }

            downloadChapter.state = Queued
            downloadChapter.progress = 0f
            downloadChapter.tries = 0
            downloadChapter.errorMessage = null
            downloadChapter.errorCode = null

            return downloadChapter
        }

        logger.debug { "Chapter ${chapter.id} already present in queue ($downloadChapter)" }
        return null
    }

    /**
     * Clears the download-requested intent of [userId] for the given chapters and removes
     * them from the shared queue only if no user has requested them anymore.
     * Returns the chapter ids that were actually removed from the queue.
     */
    fun dequeue(
        userId: Int,
        chapterIds: List<Int>,
    ): List<Int> {
        if (chapterIds.isEmpty()) return emptyList()

        val chapterIdsWithoutRequest =
            transaction {
                // clear the caller's download request
                ChapterUserTable.update({
                    (ChapterUserTable.user eq userId) and (ChapterUserTable.chapter inList chapterIds)
                }) {
                    it[ChapterUserTable.isDownloadRequested] = false
                }

                // keep the shared queue entry while any user still requests the chapter
                val requestedChapterIds =
                    ChapterUserTable
                        .select(ChapterUserTable.chapter)
                        .where {
                            (ChapterUserTable.chapter inList chapterIds) and
                                (ChapterUserTable.isDownloadRequested eq true)
                        }.map { it[ChapterUserTable.chapter].value }
                        .toSet()

                chapterIds.filter { it !in requestedChapterIds }
            }

        if (chapterIdsWithoutRequest.isEmpty()) return emptyList()

        return dequeue(downloadQueue.filter { it.chapterId in chapterIdsWithoutRequest }.toSet())
    }

    fun dequeue(chapterIds: List<Int>) {
        if (chapterIds.isEmpty()) return
        dequeue(downloadQueue.filter { it.chapterId in chapterIds }.toSet())
    }

    private fun dequeue(chapterDownloads: Set<DownloadQueueItem>): List<Int> {
        logger.debug { "dequeue ${chapterDownloads.size} chapters [${chapterDownloads.joinToString(separator = ", ") { "$it" }}]" }

        downloadQueue.removeAll(chapterDownloads)
        triggerSaveDownloadQueue()

        notifyAllClients(
            false,
            chapterDownloads.toList().map { DownloadUpdate(DownloadUpdateType.DEQUEUED, it, -1) },
        )

        return chapterDownloads.map { it.chapterId }
    }

    fun reorder(
        chapterIndex: Int,
        mangaId: Int,
        to: Int,
    ) {
        val download =
            downloadQueue.find { it.mangaId == mangaId && it.chapterIndex == chapterIndex }
                ?: return

        reorder(listOf(ChapterDownloadReorder(download.chapterId, to)))
    }

    fun reorder(
        chapterId: Int,
        to: Int,
    ) {
        reorder(listOf(ChapterDownloadReorder(chapterId, to)))
    }

    fun reorder(reorders: List<ChapterDownloadReorder>) {
        val updates =
            reorders.mapNotNull {
                val download = reorder(it) ?: return@mapNotNull null

                DownloadUpdate(DownloadUpdateType.POSITION, download, it.to)
            }

        notifyAllClients(false, updates)
        triggerSaveDownloadQueue()
    }

    private fun reorder(reorder: ChapterDownloadReorder): DownloadQueueItem? {
        val (chapterId, to) = reorder

        require(to >= 0) { "'to' must be over or equal to 0" }

        val activeItems = downloadQueue.filter { it.state != Pending }
        val download = activeItems.find { it.chapterId == chapterId } ?: return null
        val clampedTo = to.coerceAtMost((activeItems.size - 1).coerceAtLeast(0))

        logger.debug { "reorder download $download from ${downloadQueue.indexOf(download)} to $clampedTo" }

        downloadQueue.remove(download)
        val activeWithout = downloadQueue.filter { it.state != Pending }
        val anchor = activeWithout.getOrNull(clampedTo)
        val insertAt = if (anchor == null) downloadQueue.size else downloadQueue.indexOf(anchor)
        if (insertAt in 0..downloadQueue.size) {
            downloadQueue.add(insertAt, download)
        } else {
            downloadQueue.add(download)
        }

        return download
    }

    fun start() {
        logger.debug { "start" }

        refreshDownloaders()
    }

    suspend fun stop() {
        logger.debug { "stop" }

        coroutineScope {
            downloaders
                .map { (_, downloader) ->
                    async {
                        downloader.stop()
                    }
                }.awaitAll()
        }
        notifyAllClients()
    }

    suspend fun clear() {
        logger.debug { "clear" }

        stop()
        val activeItems = downloadQueue.filter { it.state != Pending }
        val removedDownloads = activeItems.map { DownloadUpdate(DownloadUpdateType.DEQUEUED, it, -1) }
        downloadQueue.removeAll(activeItems.toSet())
        triggerSaveDownloadQueue()
        notifyAllClients(false, removedDownloads)
    }

    // ---------- manual per-source pause / pending status (item 16) ----------

    fun pendingCountForSource(sourceId: Long): Int = downloadQueue.count { it.sourceId == sourceId && it.state == Pending }

    fun pendingCount(): Int = downloadQueue.count { it.state == Pending }

    fun pauseSource(
        sourceId: Long,
        durationDays: Int,
        setBy: String? = null,
        reason: String? = null,
    ): SourcePauseRecord {
        val record = SourcePause.pause(sourceId, durationDays, setBy, reason)
        val pausedItems = downloadQueue.filter { it.sourceId == sourceId && it.state != Finished && it.state != Pending }
        val updates = pausedItems.map { DownloadUpdate(DownloadUpdateType.DEQUEUED, it, -1) }
        downloaders[sourceId]?.let { downloader ->
            scope.launch {
                runCatching { downloader.stop() }
                refreshDownloaders()
            }
        }
        pausedItems.forEach {
            it.state = Pending
            it.progress = 0f
            it.errorMessage = null
            it.errorCode = null
        }
        if (pausedItems.isNotEmpty()) {
            notifyAllClients(false, updates)
            triggerSaveDownloadQueue()
        }
        refreshDownloaders()
        return record
    }

    fun resumeSource(sourceId: Long): Int {
        val removed = SourcePause.resume(sourceId)
        val resumed = restorePendingForSource(sourceId)
        if (resumed > 0 || removed) refreshDownloaders()
        return resumed
    }

    /** Manual retry for one chapter: clears source park/pause, requeues, starts now. */
    fun retryChapter(chapterId: Int): Boolean {
        val item = downloadQueue.firstOrNull { it.chapterId == chapterId } ?: return false
        val sourceId = item.sourceId
        SourceRateLimit.noteSuccess(sourceId)
        val paused = SourcePause.isPaused(sourceId)
        if (paused) {
            SourcePause.resume(sourceId)
            restorePendingForSource(sourceId)
        }
        item.state = Queued
        item.progress = 0f
        item.tries = 0
        item.errorMessage = null
        item.errorCode = null
        val active = downloadQueue.filter { it.state != Pending }
        notifyAllClients(false, listOf(DownloadUpdate(DownloadUpdateType.QUEUED, item, active.indexOf(item).coerceAtLeast(0))))
        triggerSaveDownloadQueue()
        refreshDownloaders()
        return true
    }

    private fun restorePendingForSource(sourceId: Long): Int {
        val resumed = downloadQueue.filter { it.sourceId == sourceId && it.state == Pending }
        if (resumed.isEmpty()) return 0
        resumed.forEach {
            it.state = Queued
            it.progress = 0f
            it.errorMessage = null
            it.errorCode = null
        }
        val active = downloadQueue.filter { it.state != Pending }
        val updates =
            resumed.map { item ->
                DownloadUpdate(DownloadUpdateType.QUEUED, item, active.indexOf(item).coerceAtLeast(0))
            }
        notifyAllClients(false, updates)
        triggerSaveDownloadQueue()
        return resumed.size
    }

    fun resumeExpiredPauses(): Int {
        val expired = SourcePause.releaseExpired()
        if (expired.isEmpty()) return 0
        var resumed = 0
        expired.forEach { sourceId ->
            val count = restorePendingForSource(sourceId)
            if (count > 0) {
                logger.info { "Auto-resumed ${count} pending chapters for source $sourceId" }
                resumed += count
            }
        }
        if (resumed > 0) refreshDownloaders()
        return resumed
    }

    private fun chapterCleanupKey(
        mangaId: Int,
        chapterNumber: Float,
        name: String,
    ): String = "$mangaId|$chapterNumber|${name.trim().lowercase()}"

    /** Removes duplicate queue rows sharing manga + chapter number/name (alternate scanlators collapsed). */
    fun dedupeQueue(): Int {
        val candidates = downloadQueue.filter { it.state != Finished && it.state != Pending }
        if (candidates.size < 2) return 0
        val ids = candidates.map { it.chapterId }
        val identities =
            transaction {
                ChapterTable
                    .select(ChapterTable.id, ChapterTable.manga, ChapterTable.chapter_number, ChapterTable.name, ChapterTable.scanlator)
                    .where { ChapterTable.id inList ids }
                    .associate { row ->
                        row[ChapterTable.id].value to
                            chapterCleanupKey(
                                row[ChapterTable.manga].value,
                                row[ChapterTable.chapter_number],
                                row[ChapterTable.name],
                            )
                    }
            }
        val priority = mapOf(Downloading to 4, Queued to 3, Error to 2)
        val keep = mutableMapOf<String, DownloadQueueItem>()
        val remove = mutableSetOf<DownloadQueueItem>()
        candidates.forEach { item ->
            val key = identities[item.chapterId] ?: return@forEach
            val current = keep[key]
            if (current == null) {
                keep[key] = item
            } else {
                val pNew = priority[item.state] ?: 0
                val pOld = priority[current.state] ?: 0
                if (pNew > pOld) {
                    remove.add(current)
                    keep[key] = item
                } else {
                    remove.add(item)
                }
            }
        }
        if (remove.isEmpty()) return 0
        val removedIds = dequeue(remove)
        logger.info { "Deduplicated ${removedIds.size} queue rows (manga/chapter/scanlator identity)" }
        return removedIds.size
    }
}
