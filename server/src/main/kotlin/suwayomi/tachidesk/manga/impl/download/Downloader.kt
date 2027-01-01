package suwayomi.tachidesk.manga.impl.download

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

import eu.kanade.tachiyomi.source.local.LocalSource
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import suwayomi.tachidesk.manga.impl.ChapterDownloadHelper
import suwayomi.tachidesk.manga.impl.chapter.getChapterDownloadReadyById
import suwayomi.tachidesk.manga.impl.download.model.DownloadQueueItem
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Downloading
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Error
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Finished
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Pending
import suwayomi.tachidesk.manga.impl.download.model.DownloadState.Queued
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdate
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdateType
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdateType.ERROR
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdateType.FINISHED
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdateType.PAUSED
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdateType.POSITION
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdateType.PROGRESS
import suwayomi.tachidesk.manga.impl.download.model.DownloadUpdateType.STOPPED
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.ChapterUserTable
import suwayomi.tachidesk.archive.ARCHIVE_UNAVAILABLE_ERROR_CODE
import suwayomi.tachidesk.archive.ARCHIVE_UNAVAILABLE_MESSAGE
import suwayomi.tachidesk.archive.ArchiveUnavailableException
import suwayomi.tachidesk.mod.SourcePause
import suwayomi.tachidesk.mod.SourceRateLimit
import suwayomi.tachidesk.mod.SourcePacing
import suwayomi.tachidesk.mod.SourceStallException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Returns the first queued/downloading row of [download]'s series. Series scheduling
 * must not be rejected just because a different series sits earlier in the source queue.
 */
internal fun firstCandidateInSeries(
    candidates: List<DownloadQueueItem>,
    download: DownloadQueueItem,
): DownloadQueueItem? = candidates.firstOrNull { it.mangaId == download.mangaId }

class Downloader(
    private val scope: CoroutineScope,
    val sourceId: Long,
    private val downloadQueue: CopyOnWriteArrayList<DownloadQueueItem>,
    private val notifier: (immediate: Boolean, download: DownloadUpdate?) -> Unit,
    private val onComplete: () -> Unit,
    private val onDownloadFinished: () -> Unit,
    private val chapterPauseMs: Long = CHAPTER_PAUSE_MS,
    private val seriesPauseMs: Long = SERIES_PAUSE_MS,
) {
    companion object {
        const val CHAPTER_PAUSE_MS = 5_000L
        const val SERIES_PAUSE_MS = 60_000L
        const val ARCHIVE_RETRY_MS = 10_000L
    }

    private val logger = KotlinLogging.logger("${Downloader::class.java.name} source($sourceId)")

    private var job: Job? = null

    class StopDownloadException : Exception("Cancelled download")

    class PauseDownloadException : Exception("Pause download")

    class EmptyChapterException : Exception("Chapter does not have any pages to download")

    private fun notify(
        immediate: Boolean,
        update: DownloadUpdate? = null,
    ) {
        if (update?.downloadQueueItem?.state == Pending) return
        val isDownloadCanceled = !downloadQueue.contains(update?.downloadQueueItem)
        if (isDownloadCanceled && update?.type != DownloadUpdateType.DEQUEUED) {
            return
        }

        notifier(immediate, update)
    }

    private fun notify(
        immediate: Boolean,
        type: DownloadUpdateType,
        download: DownloadQueueItem?,
    ) {
        notify(immediate, download?.let { DownloadUpdate(type, download, downloadQueue.indexOf(download)) })
    }

    private suspend fun step(
        type: DownloadUpdateType,
        download: DownloadQueueItem?,
        immediate: Boolean,
    ) {
        if (SourcePause.isPaused(sourceId)) throw PauseDownloadException()
        notify(immediate, type, download)
        currentCoroutineContext().ensureActive()
        val candidates =
            downloadQueue.filter {
                it.sourceId == sourceId && (it.state == Queued || it.state == Downloading)
            }
        if (download != null) {
            if (download !in downloadQueue) throw StopDownloadException()
            // Series scheduling allows continuing the current series even when another
            // series has earlier queue rows. Only re-check order inside this series.
            val firstInSeries = firstCandidateInSeries(candidates, download)
            if (firstInSeries != download) {
                if (download.state == Pending || SourcePause.isPaused(sourceId)) throw PauseDownloadException()
                throw PauseDownloadException()
            }
        }
    }

    val isActive
        get() = job?.isActive == true

    fun start() {
        if (!isActive) {
            job =
                scope
                    .launch {
                        run()
                    }.also { job ->
                        job.invokeOnCompletion {
                            if (it !is CancellationException) {
                                logger.debug { "completed" }
                                onComplete()
                            }
                        }
                    }
            logger.debug { "started" }
            notify(false)
        }
    }

    suspend fun stop() {
        job?.cancelAndJoin()
        logger.debug { "stopped" }
    }

    private fun finishDownload(
        logger: KLogger,
        download: DownloadQueueItem,
    ) {
        notify(true, FINISHED, download)
        downloadQueue -= download
        onDownloadFinished()
        logger.debug { "finished" }
    }

    private suspend fun run() {
        val pacing = SourcePacing(chapterPauseMs, seriesPauseMs)
        while (downloadQueue.isNotEmpty() && currentCoroutineContext().isActive) {
            if (SourcePause.isPaused(sourceId)) {
                logger.debug { "source $sourceId is manually paused; stopping downloader" }
                break
            }
            val cooldown = SourceRateLimit.remainingMs(sourceId)
            if (cooldown > 0) {
                logger.info {
                    "source($sourceId) parked for ${cooldown}ms: ${SourceRateLimit.errorMessageFor(sourceId) ?: "backoff"}"
                }
                // Release this parallel slot while parked; DownloadManager schedules it again
                // when the cooldown expires instead of sleeping in a scarce downloader slot.
                break
            }
            val candidates =
                downloadQueue.filter {
                    it.sourceId == sourceId && (it.state == Queued || it.state == Downloading)
                }
            if (candidates.isEmpty()) break

            // One series per source at a time: finish the current series before switching.
            var download = pacing.currentSeriesId?.let { seriesId -> candidates.firstOrNull { it.mangaId == seriesId } }
            val wait =
                if (download == null) {
                    val nextSeries = candidates.first().mangaId
                    val pacingWait = pacing.delayBeforeSeries(nextSeries)
                    download = candidates.first { it.mangaId == nextSeries }
                    pacingWait
                } else {
                    pacing.delayBeforeNextChapter()
                }

            val logContext = "${logger.name} - downloadChapter($download)"
            val downloadLogger = KotlinLogging.logger(logContext)

            // Skip local source downloads
            if (sourceId == LocalSource.ID) {
                finishDownload(downloadLogger, download)
                continue
            }

            downloadLogger.debug { "start" }

            if (download.state == Finished) {
                finishDownload(downloadLogger, download)
                break
            }

            try {
                // Keep the selected chapter visible in Active Server during the 5 s/60 s
                // per-source pacing wait; pause/cancel during the wait is handled below.
                download.state = Downloading
                download.errorMessage = null
                download.errorCode = null
                notify(false, PROGRESS, download)
                if (wait > 0) delay(wait)
                step(PROGRESS, download, true)

                val chapter = getChapterDownloadReadyById(0, download.chapterId)

                if (chapter.pageCount <= 0) {
                    throw EmptyChapterException()
                }

                download.pageCount = chapter.pageCount

                ChapterDownloadHelper.download(download.mangaId, download.chapterId, download, scope) { downloadChapter, immediate ->
                    step(PROGRESS, downloadChapter, immediate)
                }
                download.state = Finished
                transaction {
                    // Mark it as downloaded for those who requested it
                    val requestingUserIds =
                        ChapterUserTable
                            .select(ChapterUserTable.user)
                            .where {
                                (ChapterUserTable.chapter eq download.chapterId) and
                                    (ChapterUserTable.isDownloadRequested eq true)
                            }.map { it[ChapterUserTable.user].value }

                    if (requestingUserIds.isNotEmpty()) {
                        ChapterTable.update({ (ChapterTable.id eq download.chapterId) }) {
                            it[isDownloaded] = true
                        }

                        ChapterUserTable.update(
                            {
                                (ChapterUserTable.chapter eq download.chapterId) and
                                    (ChapterUserTable.user inList requestingUserIds)
                            },
                        ) {
                            it[ChapterUserTable.isDownloaded] = true
                        }
                    }
                }
                finishDownload(downloadLogger, download)
                SourceRateLimit.noteSuccess(sourceId)
                pacing.recordChapterFinished()
            } catch (e: CancellationException) {
                downloadLogger.debug { "Downloader was stopped" }
                if (download.state == Downloading) {
                    download.state = if (SourcePause.isPaused(sourceId)) Pending else Queued
                }
                if (download.state != Pending) notify(false, STOPPED, download)
                throw e
            } catch (e: PauseDownloadException) {
                downloadLogger.debug { "paused" }
                val paused = SourcePause.isPaused(sourceId)
                download.state = if (paused) Pending else Queued
                if (!paused) {
                    notify(false, PAUSED, download)
                    delay(50)
                }
                if (paused) break
            } catch (e: StopDownloadException) {
                downloadLogger.debug { "Download was dequeued" }
            } catch (e: SourceStallException) {
                // 20 s zero activity: move the chapter to the end and immediately continue.
                downloadLogger.warn { "stalled: ${e.message}; moving chapter ${download.chapterId} to end of queue" }
                download.state = Queued
                download.progress = 0f
                download.errorCode = SourceRateLimit.Kind.STALLED.code
                download.errorMessage = SourceRateLimit.describe(SourceRateLimit.Kind.STALLED, 0)
                if (downloadQueue.remove(download)) {
                    downloadQueue.add(download)
                }
                notify(false, POSITION, download)
            } catch (e: ArchiveUnavailableException) {
                // Archived chapter with archive down: stay queued/waiting with a clear error
                // instead of falling back to the online source or marking the chapter failed.
                downloadLogger.warn { "archive unavailable; waiting (no source fallback): ${e.message}" }
                download.state = Queued
                download.progress = 0f
                download.tries = 0
                download.errorCode = ARCHIVE_UNAVAILABLE_ERROR_CODE
                download.errorMessage = ARCHIVE_UNAVAILABLE_MESSAGE
                notify(false, PROGRESS, download)
                delay(ARCHIVE_RETRY_MS)
            } catch (e: EmptyChapterException) {
                downloadLogger.warn(e) { "failed due to empty chapter" }
                download.errorCode = SourceRateLimit.Kind.MISSING.code
                download.errorMessage = SourceRateLimit.describe(SourceRateLimit.Kind.MISSING, 0)
                download.state = Error
                notify(false, ERROR, download)
                pacing.recordChapterFinished()
            } catch (e: Exception) {
                if (SourcePause.isPaused(sourceId)) {
                    download.state = Pending
                    break
                }
                val failure = SourceRateLimit.classify(e)
                if (!failure.park) {
                    downloadLogger.warn(e) { "failed due to" }
                    download.errorCode = failure.kind.code
                    download.errorMessage = SourceRateLimit.describe(failure.kind, 0)
                    download.state = Error
                    notify(false, ERROR, download)
                    pacing.recordChapterFinished()
                } else {
                    SourceRateLimit.noteThrowable(
                        sourceId,
                        e,
                        chapterId = download.chapterId,
                        mangaId = download.mangaId,
                        stage = "chapter download",
                    )
                    val message =
                        SourceRateLimit.errorMessageFor(sourceId)
                            ?: SourceRateLimit.describe(
                                failure.kind,
                                System.currentTimeMillis() + SourceRateLimit.baseWaitMs(failure.kind, 1, failure.retryAfterMs),
                                failure.retryAfterMs,
                            )
                    downloadLogger.warn { "parked source ($message): ${e.message}" }
                    download.tries++
                    download.state = Queued
                    download.progress = 0f
                    download.errorCode = failure.kind.code
                    download.errorMessage = message
                    notify(false, PROGRESS, download)
                }
            }
        }
    }
}
