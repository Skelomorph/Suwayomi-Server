package suwayomi.tachidesk.manga.impl

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.local.LocalSource
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.reactivecircus.cache4k.Cache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import libcore.net.MimeUtils
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import suwayomi.tachidesk.archive.ArchiveBridge
import suwayomi.tachidesk.archive.ArchiveRestoreOutcome
import suwayomi.tachidesk.archive.ArchiveUnavailableException
import suwayomi.tachidesk.graphql.types.DownloadConversion
import suwayomi.tachidesk.manga.impl.chapter.updateChapterPersistence
import suwayomi.tachidesk.manga.impl.util.getChapterCachePath
import suwayomi.tachidesk.manga.impl.util.source.GetSource.getSourceOrNull
import suwayomi.tachidesk.manga.impl.util.storage.ImageResponse.getImageResponse
import suwayomi.tachidesk.manga.impl.util.storage.ImageUtil
import suwayomi.tachidesk.mod.ModDistribution
import suwayomi.tachidesk.mod.SourceGate
import suwayomi.tachidesk.mod.SourcePagePacing
import suwayomi.tachidesk.mod.SourceRateLimit
import suwayomi.tachidesk.manga.model.table.ChapterTable
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.manga.model.table.PageTable
import suwayomi.tachidesk.server.serverConfig
import suwayomi.tachidesk.server.settings.userConfig
import suwayomi.tachidesk.server.settings.value
import suwayomi.tachidesk.util.ConversionUtil
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.ImageWriter
import kotlin.time.Duration.Companion.minutes

object Page {
    private val logger = KotlinLogging.logger {}

    // Lazy archive restore lets server-to-device page pulls restore archived chapters
    // without going through the source download queue. One restore per chapter, capped globally.
    private val lazyRestoreLocks: Cache<Int, Mutex> =
        Cache
            .Builder<Int, Mutex>()
            .expireAfterAccess(10.minutes)
            .build()
    private val lazyRestorePermits = Semaphore(2)

    private suspend fun restoreArchivedChapterForPage(
        mangaId: Int,
        chapterId: Int,
        index: Int,
    ): Pair<InputStream, String>? {
        if (!ArchiveBridge.isEnabled()) return null
        val mutex = lazyRestoreLocks.get(chapterId) { Mutex() }
        return mutex.withLock {
            val refreshed =
                transaction {
                    ChapterTable.selectAll().where { ChapterTable.id eq chapterId }.first()
                }
            if (refreshed[ChapterTable.isDownloaded]) {
                val local = runCatching { ChapterDownloadHelper.getImage(mangaId, chapterId, index) }.getOrNull()
                if (local != null) return@withLock local
            }
            if (ArchiveBridge.isChapterArchived(chapterId) == false) return@withLock null
            val outcome =
                lazyRestorePermits.withPermit {
                    withContext(Dispatchers.IO) {
                        ArchiveBridge.restoreFromArchive(
                            chapterId = chapterId,
                            mangaId = mangaId,
                            chapterName = refreshed[ChapterTable.name],
                            scanlator = refreshed[ChapterTable.scanlator],
                        )
                    }
                }
            when (outcome) {
                ArchiveRestoreOutcome.RESTORED -> {
                    val pageCount = runCatching { ChapterDownloadHelper.getImageCount(mangaId, chapterId) }.getOrDefault(0)
                    updateChapterPersistence(
                        chapterId = chapterId,
                        isMarkedAsDownloaded = refreshed[ChapterTable.isDownloaded],
                        dbPageCount = refreshed[ChapterTable.pageCount],
                        downloadPageCount = pageCount,
                        logger = logger,
                    )
                    ChapterDownloadHelper.getImage(mangaId, chapterId, index)
                }
                ArchiveRestoreOutcome.UNAVAILABLE -> throw ArchiveUnavailableException()
                ArchiveRestoreOutcome.NOT_ARCHIVED -> null
            }
        }
    }

    /**
     * A page might have a imageUrl ready from the get go, or we might need to
     * go an extra step and call fetchImageUrl to get it.
     */
    suspend fun getTrueImageUrl(
        page: Page,
        source: HttpSource,
        chapterId: Int? = null,
        mangaId: Int? = null,
    ): String {
        if (SourceRateLimit.isCoolingDown(source.id)) throw HttpException(429)
        if (page.imageUrl == null) {
            try {
                page.imageUrl = SourceGate.withStallTimeout { source.getImageUrl(page) }
                SourceRateLimit.noteSuccess(source.id)
            } catch (e: Exception) {
                SourceRateLimit.noteThrowable(
                    source.id,
                    e,
                    chapterId = chapterId,
                    mangaId = mangaId,
                    stage = "page image URL",
                )
                throw e
            }
        }
        return page.imageUrl!!
    }

    suspend fun getPageImage(
        mangaId: Int,
        chapterId: Int? = null,
        chapterIndex: Int? = null,
        index: Int,
        progressFlow: ((StateFlow<Int>) -> Unit)? = null,
        onRoute: ((String) -> Unit)? = null,
    ): Pair<InputStream, String> {
        val mangaEntry = transaction { MangaTable.selectAll().where { MangaTable.id eq mangaId }.first() }
        val chapterEntry =
            transaction {
                if (chapterId != null) {
                    ChapterTable
                        .selectAll()
                        .where { ChapterTable.id eq chapterId }
                        .first()
                } else {
                    ChapterTable
                        .selectAll()
                        .where { ChapterTable.manga eq mangaId and (ChapterTable.sourceOrder eq chapterIndex!!) }
                        .first()
                }
            }
        val chapterId = chapterEntry[ChapterTable.id].value

        try {
            if (chapterEntry[ChapterTable.isDownloaded]) {
                val localImage = ChapterDownloadHelper.getImage(mangaId, chapterId, index)
                onRoute?.invoke(if (ModDistribution.wasArchiveRestored(chapterId)) "archive_restored" else "local")
                return localImage
            }
        } catch (_: Exception) {
            // ignore and fetch again
        }

        try {
            val restored = restoreArchivedChapterForPage(mangaId, chapterId, index)
            if (restored != null) {
                if (ModDistribution.wasArchiveRestored(chapterId)) {
                    onRoute?.invoke("archive_restored")
                }
                return restored
            }
        } catch (e: ArchiveUnavailableException) {
            throw e
        } catch (_: Exception) {
            // ignore and fall through to the regular page path
        }

        val pageEntry =
            transaction {
                PageTable
                    .selectAll()
                    .where { (PageTable.chapter eq chapterId) }
                    .orderBy(PageTable.index to SortOrder.ASC)
                    .limit(1)
                    .offset(index.toLong())
                    .first()
            }
        val tachiyomiPage =
            Page(
                pageEntry[PageTable.index],
                pageEntry[PageTable.url],
                pageEntry[PageTable.imageUrl],
            )
        progressFlow?.invoke(tachiyomiPage.progress)

        // we treat Local source differently
        if (mangaEntry[MangaTable.sourceReference] == LocalSource.ID) {
            // is of archive format
            if (LocalSource.pageCache.containsKey(chapterEntry[ChapterTable.url])) {
                val pageStream = LocalSource.pageCache[chapterEntry[ChapterTable.url]]!![index]
                onRoute?.invoke("local")
                return pageStream() to (ImageUtil.findImageType { pageStream() }?.mime ?: "image/jpeg")
            }

            // is of directory format
            val imageFile = File(tachiyomiPage.imageUrl!!)
            onRoute?.invoke("local")
            return imageFile.inputStream() to (ImageUtil.findImageType { imageFile.inputStream() }?.mime ?: "image/jpeg")
        }

        val source = getSourceOrNull(mangaEntry[MangaTable.sourceReference])!! as HttpSource

        // One shared per-source permit for image-url resolution + image fetch.
        return SourceGate.withSourcePermit(source.id) {
            if (SourceRateLimit.isCoolingDown(source.id)) throw HttpException(429)
            // Page pacing: at most ~2.5 online page requests/sec per source.
            SourcePagePacing.awaitTurn(source.id)

            if (pageEntry[PageTable.imageUrl] == null) {
                val trueImageUrl =
                    getTrueImageUrl(
                        tachiyomiPage,
                        source,
                        chapterId = chapterId,
                        mangaId = mangaId,
                    )
                transaction {
                    PageTable.update({ (PageTable.chapter eq chapterId) and (PageTable.index eq index) }) {
                        it[imageUrl] = trueImageUrl
                    }
                }
            }

            val fileName = getPageName(index, chapterEntry[ChapterTable.pageCount])
            val cacheSaveDir = getChapterCachePath(mangaId, chapterId)

            // Note: don't care about invalidating cache because OS cache is not permanent
            onRoute?.invoke("source_online")
            if (SourceRateLimit.isCoolingDown(source.id)) throw HttpException(429)
            try {
                getImageResponse(cacheSaveDir, fileName) {
                    source.getImage(tachiyomiPage)
                }.also { SourceRateLimit.noteSuccess(source.id) }
            } catch (e: Exception) {
                SourceRateLimit.noteThrowable(
                    source.id,
                    e,
                    chapterId = chapterId,
                    mangaId = mangaId,
                    stage = "page image",
                )
                throw e
            }
        }
    }

    suspend fun getPageImageServe(
        userId: Int,
        mangaId: Int,
        chapterIndex: Int,
        index: Int,
        format: String? = null,
        onRoute: ((String) -> Unit)? = null,
    ): Pair<InputStream, String> {
        val (inputStream, mime) =
            getPageImage(
                mangaId = mangaId,
                chapterIndex = chapterIndex,
                index = index,
                onRoute = onRoute,
            )
        val conversions = userConfig.serveConversions.value(userId)
        val defaultConversion = conversions["default"]
        val formatConversion = format?.let { DownloadConversion(target = it) }
        val conversion =
            formatConversion
                ?: conversions[mime]
                ?: defaultConversion
                ?: return inputStream to mime

        val converted =
            try {
                convertImageResponse(
                    image = inputStream,
                    mime = mime,
                    conversion = conversion,
                )
            } catch (e: Exception) {
                logger.error(e) { "Error while post-processing image" }
                // re-open cached image in case of an error, since conversion likely (partially) consumed the input stream
                // so it's likely not possible to serve it
                getPageImage(mangaId = mangaId, chapterIndex = chapterIndex, index = index)
            }
        return converted?.also { inputStream.close() } ?: (inputStream to mime)
    }

    suspend fun getPageImageDownload(
        mangaId: Int,
        chapterId: Int,
        index: Int,
        downloadCacheFolder: File,
        fileName: String,
        progressFlow: (StateFlow<Int>) -> Unit,
    ) {
        val (inputStream, mime) =
            getPageImage(
                mangaId = mangaId,
                chapterId = chapterId,
                index = index,
                progressFlow = progressFlow,
            )
        val conversions = serverConfig.downloadConversions.value
        if (conversions.isEmpty() || !downloadCacheFolder.exists()) {
            inputStream.close()
            return
        }
        val defaultConversion = conversions["default"]
        val conversion =
            conversions[mime]
                ?: defaultConversion
        if (conversion == null) {
            inputStream.close()
            return
        }

        try {
            val converted =
                try {
                    convertImageResponse(
                        image = inputStream,
                        mime = mime,
                        conversion = conversion,
                    )
                } catch (e: Exception) {
                    throw e
                } finally {
                    inputStream.close()
                }

            if (converted != null) {
                val (convertedStream, convertedMime) = converted
                val convertedExtension =
                    MimeUtils.guessExtensionFromMimeType(convertedMime)
                        ?: convertedMime.substringAfter('/')
                val convertedPage =
                    File(
                        downloadCacheFolder,
                        "$fileName.$convertedExtension",
                    )

                convertedPage.outputStream().use { outputStream ->
                    convertedStream.use { it.copyTo(outputStream) }
                }

                val extension =
                    MimeUtils.guessExtensionFromMimeType(mime)
                        ?: mime.substringAfter('/')
                if (extension != convertedExtension) {
                    File(
                        downloadCacheFolder,
                        "$fileName.$extension",
                    ).delete()
                }
            }
        } catch (e: Exception) {
            logger.warn(e) { "Error while post-processing image" }
        }
    }

    private suspend fun convertImageResponse(
        image: InputStream,
        mime: String,
        conversion: DownloadConversion,
    ): Pair<InputStream, String>? {
        // Apply HTTP post-process if configured (complementary with format conversion)
        if (ConversionUtil.isHttpPostProcess(conversion)) {
            try {
                val processedStream =
                    ConversionUtil
                        .imageHttpPostProcess(
                            inputStream = image,
                            mimeType = mime,
                            conversion = conversion,
                        )?.buffered()
                if (processedStream != null) {
                    val mime =
                        ImageUtil.findImageType(processedStream)?.mime
                            ?: "image/jpeg"

                    return processedStream to mime
                }
                throw Exception("HTTP-service did not return a usable stream")
            } catch (e: Exception) {
                // HTTP post-processing failed, continue with original image
                logger.warn(e) { "Error while post-processing image" }
                throw e
            }
        } else {
            if (mime == conversion.target) {
                return null
            }

            return convertToFormat(image, mime, conversion)
        }
    }

    private fun convertToFormat(
        inputStream: InputStream,
        sourceMimeType: String,
        target: DownloadConversion,
    ): Pair<InputStream, String>? {
        val outStream = ByteArrayOutputStream()
        val conversionWriter =
            getConversionWriter(
                target.target,
                target.compressionLevel,
            )
        if (conversionWriter == null) {
            logger.warn { "Conversion aborted: No reader for target format ${target.target}" }
            return null
        }

        val (writer, writerParams) = conversionWriter
        try {
            ImageIO.createImageOutputStream(outStream).use { o ->
                writer.setOutput(o)

                val inImage =
                    ConversionUtil.readImage(inputStream, sourceMimeType)
                        ?: throw NoSuchElementException("No conversion to ${target.target} possible")
                writer.write(null, IIOImage(inImage, null, null), writerParams)
            }
        } catch (e: Exception) {
            logger.warn(e) { "Conversion aborted ($sourceMimeType -> ${target.target})" }
            throw e
        } finally {
            writer.dispose()
        }
        val inStream = ByteArrayInputStream(outStream.toByteArray())
        return inStream.buffered() to target.target
    }

    private fun getConversionWriter(
        targetMime: String,
        compressionLevel: Double?,
    ): Pair<ImageWriter, ImageWriteParam>? {
        val writers = ImageIO.getImageWritersByMIMEType(targetMime)
        val writer =
            try {
                writers.next()
            } catch (_: NoSuchElementException) {
                return null
            }

        val writerParams = writer.defaultWriteParam
        compressionLevel?.let {
            writerParams.compressionMode = ImageWriteParam.MODE_EXPLICIT
            writerParams.compressionQuality = it.toFloat()
        }

        return writer to writerParams
    }

    /** converts 0 to "001" */
    fun getPageName(
        index: Int,
        pageCount: Int,
    ): String = String.format("%0${pageCount.toString().length.coerceAtLeast(3)}d", index + 1)
}
