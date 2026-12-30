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
import suwayomi.tachidesk.mod.SourcePause
import suwayomi.tachidesk.mod.SourceRateLimit
import suwayomi.tachidesk.mod.SourceStallException
import java.util.concurrent.CopyOnWriteArrayList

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
        if (download != null && download != candidates.firstOrNull()) {
            if (download in downloadQueue) {
                if (download.state == Pending || SourcePause.isPaused(sourceId)) throw PauseDownloadException()
                throw PauseDownloadException()
            } else {
                throw StopDownloadException()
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
        var currentSeriesId: Int? = null
        var pauseBeforeNext = 0L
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
                delay(cooldown)
                continue
            }
            val candidates =
                downloadQueue.filter {
                    it.sourceId == sourceId && (it.state == Queued || it.state == Downloading)
                }
            if (candidates.isEmpty()) break

            // One series per source at a time: finish the current series before switching.
            var switchedSeries = false
            var download = currentSeriesId?.let { seriesId -> candidates.firstOrNull { it.mangaId == seriesId } }
            if (download == null) {
                val nextSeries = candidates.first().mangaId
                switchedSeries = currentSeriesId != null && currentSeriesId != nextSeries
                if (switchedSeries) {
                    delay(seriesPauseMs)
                } else if (pauseBeforeNext > 0) {
                    delay(pauseBeforeNext)
                }
                currentSeriesId = nextSeries
                download = candidates.first { it.mangaId == nextSeries }
            } else if (pauseBeforeNext > 0) {
                delay(pauseBeforeNext)
            }
            pauseBeforeNext = 0L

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
                download.state = Downloading
                download.errorMessage = null
                download.errorCode = null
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
                pauseBeforeNext = chapterPauseMs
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
                if (!paused) notify(false, PAUSED, download)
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
            } catch (e: EmptyChapterException) {
                downloadLogger.warn(e) { "failed due to empty chapter" }
                download.errorCode = SourceRateLimit.Kind.MISSING.code
                download.errorMessage = SourceRateLimit.describe(SourceRateLimit.Kind.MISSING, 0)
                download.state = Error
                notify(false, ERROR, download)
                pauseBeforeNext = chapterPauseMs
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
                    pauseBeforeNext = chapterPauseMs
                } else {
                    SourceRateLimit.noteThrowable(sourceId, e)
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
