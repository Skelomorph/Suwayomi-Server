package suwayomi.tachidesk.global.controller

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import io.github.oshai.kotlinlogging.KotlinLogging
import io.javalin.http.Context
import io.javalin.http.HttpStatus
import io.javalin.json.fromJsonString
import suwayomi.tachidesk.archive.ArchiveBridge
import suwayomi.tachidesk.manga.impl.download.DownloadManager
import suwayomi.tachidesk.mod.ModDistribution
import suwayomi.tachidesk.mod.SourcePause
import suwayomi.tachidesk.mod.SourceRateLimit
import suwayomi.tachidesk.server.ApplicationDirs
import suwayomi.tachidesk.server.JavalinSetup.Attribute
import suwayomi.tachidesk.server.JavalinSetup.getAttribute
import suwayomi.tachidesk.server.generated.BuildConfig
import suwayomi.tachidesk.server.user.requireUser
import suwayomi.tachidesk.server.user.requireUserWithBasicFallback
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.time.Duration
import java.time.Instant

/**
 * LOCAL MOD: server-side helpers for Tsumiru Mod clients.
 *  - POST /api/v1/mod/report: record a client failure report and optionally re-enqueue the chapter.
 *  - POST /api/v1/mod/devices/{deviceId}/sync: report downloaded/failed chapters and keep rules for cross-device sync.
 *  - POST /api/v1/mod/devices/{deviceId}/storage: report device storage usage.
 *  - GET  /api/v1/mod/devices: list known devices, merged downloaded chapters and merged keep rules for this user.
 *  - GET  /api/v1/mod/distribution: outbound page/archive activity for this user; ?view=html renders a page.
 *  - GET  /api/v1/mod/archive/status: archive availability/index status; when unavailable archived chapters wait instead of using sources.
 */
object ModController {
    const val MOD_VERSION = "1.0.0-mod.3.2"
    const val MOD_API_VERSION = 2
    val MOD_CAPABILITIES =
        listOf(
            "devices",
            "reports",
            "storage",
            "keepRules",
            "keepRuleRevisions",
            "heartbeat",
            "deltaSync",
            "deviceProgress",
            "distribution",
            "routeClassification",
            "archiveMetrics",
            "archiveStatus",
            "deviceRename",
            "sourcePacing",
            "sourcePause",
            "downloadQueueSummary",
            "queueDedupe",
        )
    private const val ONLINE_WINDOW_SECONDS = 300L
    private val logger = KotlinLogging.logger {}
    private val mapper = jacksonObjectMapper()
    private val stateLock = Any()

    data class ModServerInfo(
        val version: String = MOD_VERSION,
        val serverVersion: String = BuildConfig.VERSION,
        val apiVersion: Int = MOD_API_VERSION,
        val capabilities: List<String> = MOD_CAPABILITIES,
    )

    data class ModReportRequest(
        val deviceId: String = "unknown",
        val mangaId: Int? = null,
        val chapterId: Int? = null,
        val kind: String = "error",
        val message: String = "",
        val retry: Boolean = true,
    )

    data class ModReportResponse(
        val ok: Boolean = true,
        val retryScheduled: Boolean = false,
    )

    data class ModReportEntry(
        val deviceId: String = "unknown",
        val mangaId: Int? = null,
        val chapterId: Int? = null,
        val kind: String = "error",
        val message: String = "",
        val receivedAt: String = "",
        val retryScheduled: Boolean = false,
    )

    data class ModArchiveConfirmRequest(
        val chapterIds: List<Int> = emptyList(),
    )

    data class ModKeepRule(
        val mangaId: Int = 0,
        val rule: String = "off",
        val keepUnreadCount: Int = 3,
        val updatedAt: Long = 0,
        // Lamport-style client revision; newer revisions win even if device clocks differ.
        val revision: Long = 0,
    )

    data class ModDeviceSyncRequest(
        val name: String = "Device",
        // Nullable: a new client may omit unchanged lists on a heartbeat-only sync.
        val downloadedChapterIds: List<Int>? = null,
        val failedChapterIds: List<Int>? = null,
        val storageUsedBytes: Long? = null,
        val storageTotalBytes: Long? = null,
        val storageFreeBytes: Long? = null,
        val chapterCount: Int? = null,
        // Null means an older client omitted the field: preserve this device's previous rules.
        val keepRules: List<ModKeepRule>? = null,
        val stateHash: String? = null,
        val clientVersion: String? = null,
        val queuedChapterIds: List<Int>? = null,
        val downloadingChapterIds: List<Int>? = null,
        val currentChapterId: Int? = null,
        val currentChapterName: String? = null,
        val currentProgress: Double? = null,
        val lastError: String? = null,
    )

    data class ModStorageRequest(
        val name: String = "Device",
        val usedBytes: Long = 0,
        val totalBytes: Long = 0,
        val freeBytes: Long = 0,
        val chapterCount: Int = 0,
    )

    data class ModRenameRequest(
        val name: String = "",
    )

    data class ModDeviceState(
        val deviceId: String = "",
        val name: String = "Device",
        val downloadedChapterIds: List<Int> = emptyList(),
        val failedChapterIds: List<Int> = emptyList(),
        val updatedAt: String = "",
        val storageUsedBytes: Long? = null,
        val storageTotalBytes: Long? = null,
        val storageFreeBytes: Long? = null,
        val chapterCount: Int? = null,
        val keepRules: List<ModKeepRule> = emptyList(),
        val stateHash: String? = null,
        val clientVersion: String? = null,
        val queuedChapterIds: List<Int> = emptyList(),
        val downloadingChapterIds: List<Int> = emptyList(),
        val currentChapterId: Int? = null,
        val currentChapterName: String? = null,
        val currentProgress: Double? = null,
        val lastError: String? = null,
        val revision: Long = 0,
        val online: Boolean = false,
    )

    data class ModUserState(
        val devices: Map<String, ModDeviceState> = emptyMap(),
        val reports: List<ModReportEntry> = emptyList(),
        val revision: Long = 0,
    )

    data class ModState(
        val users: Map<String, ModUserState> = emptyMap(),
    )

    data class ModDevicesResponse(
        val serverMod: ModServerInfo = ModServerInfo(),
        val devices: List<ModDeviceState> = emptyList(),
        val mergedDownloadedChapterIds: List<Int> = emptyList(),
        val mergedFailedChapterIds: List<Int> = emptyList(),
        val mergedKeepRules: List<ModKeepRule> = emptyList(),
        val userRevision: Long = 0,
        val serverTime: String = "",
    )

    private val syncRateWindows = mutableMapOf<String, ArrayDeque<Long>>()
    private const val SYNC_RATE_LIMIT = 30
    private const val SYNC_RATE_WINDOW_MS = 60_000L

    private fun dataRoot(): File = File(Injekt.get<ApplicationDirs>().dataRoot)

    private fun legacyStateFile(): File = File(dataRoot(), "mod-state.json")

    private fun userStateFile(userId: Int): File = File(File(dataRoot(), "mod-state"), "user-$userId.json")

    private fun loadLegacyState(): ModState {
        try {
            val file = legacyStateFile()
            if (file.exists()) return mapper.readValue<ModState>(file.readText())
        } catch (e: Exception) {
            logger.warn(e) { "Mod: failed to read legacy mod-state.json" }
        }
        return ModState()
    }

    private fun writeUserState(userId: Int, user: ModUserState) {
        try {
            val file = userStateFile(userId)
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(mapper.writeValueAsString(user))
            if (!tmp.renameTo(file)) {
                file.writeText(tmp.readText())
                tmp.delete()
            }
        } catch (e: Exception) {
            logger.warn(e) { "Mod: failed to save user state $userId" }
        }
    }

    private fun loadUserState(userId: Int): ModUserState =
        synchronized(stateLock) {
            val file = userStateFile(userId)
            if (file.exists()) {
                try {
                    return@synchronized mapper.readValue<ModUserState>(file.readText())
                } catch (e: Exception) {
                    logger.warn(e) { "Mod: failed to read user state $userId; starting fresh" }
                    return@synchronized ModUserState()
                }
            }
            // One-way migration from the legacy all-users mod-state.json.
            val legacy = loadLegacyState().users[userId.toString()] ?: return@synchronized ModUserState()
            writeUserState(userId, legacy)
            legacy
        }

    private fun syncRateLimited(
        uid: Int,
        deviceId: String,
    ): Boolean =
        synchronized(syncRateWindows) {
            val now = System.currentTimeMillis()
            val key = "$uid:$deviceId"
            val window = syncRateWindows.getOrPut(key) { ArrayDeque() }
            while (window.isNotEmpty() && now - window.first() > SYNC_RATE_WINDOW_MS) window.removeFirst()
            if (window.size >= SYNC_RATE_LIMIT) {
                true
            } else {
                window.addLast(now)
                false
            }
        }

    private fun userId(ctx: Context): Int =
        ctx.getAttribute(Attribute.TachideskUser).let { user ->
            try {
                user.requireUserWithBasicFallback(ctx)
            } catch (_: Exception) {
                user.requireUser()
            }
        }

    private fun trimDevices(devices: Map<String, ModDeviceState>): Map<String, ModDeviceState> {
        if (devices.size <= 50) return devices
        return devices.values
            .sortedByDescending { it.updatedAt }
            .take(50)
            .associateBy { it.deviceId }
    }

    private fun updateUser(
        userId: Int,
        transform: (ModUserState) -> ModUserState,
    ): ModUserState =
        synchronized(stateLock) {
            val current = loadUserState(userId)
            val transformed = transform(current)
            val next = transformed.copy(devices = trimDevices(transformed.devices))
            writeUserState(userId, next)
            next
        }

    private val allowedKeepRules = setOf("off", "nUnread", "allUnread", "all")

    /** Drops malformed entries, keeps the newest copy per manga, and bounds the list. */
    private fun sanitizeKeepRules(entries: List<ModKeepRule>): List<ModKeepRule> =
        entries
            .asSequence()
            .filter { it.mangaId > 0 && it.rule in allowedKeepRules }
            .map {
                ModKeepRule(
                    mangaId = it.mangaId,
                    rule = it.rule,
                    keepUnreadCount = it.keepUnreadCount.coerceIn(1, 1000),
                    updatedAt = it.updatedAt.coerceAtLeast(0),
                    revision = it.revision.coerceAtLeast(0),
                )
            }
            .groupBy { it.mangaId }
            .mapNotNull { (_, copies) ->
                copies.maxWithOrNull(compareBy<ModKeepRule> { it.revision }.thenBy { it.updatedAt })
            }
            .sortedBy { it.mangaId }
            .take(5000)

    private fun isNewerKeepRule(
        candidate: ModKeepRule,
        current: ModKeepRule,
    ): Boolean {
        if (candidate.revision != current.revision && (candidate.revision > 0 || current.revision > 0)) {
            return candidate.revision > current.revision
        }
        if (candidate.updatedAt != current.updatedAt) return candidate.updatedAt > current.updatedAt
        return candidate.rule != "off" && current.rule == "off"
    }

    private fun mergeKeepRules(devices: Collection<ModDeviceState>): List<ModKeepRule> {
        val best = mutableMapOf<Int, ModKeepRule>()
        for (device in devices) {
            for (candidate in device.keepRules) {
                val current = best[candidate.mangaId]
                if (current == null || isNewerKeepRule(candidate, current)) {
                    best[candidate.mangaId] = candidate
                }
            }
        }
        return best.values.sortedBy { it.mangaId }
    }

    private fun readArchiveMetrics(): Map<String, Any?> {
        val file = File(dataRoot(), "archive-metrics.json")
        if (!file.exists()) return emptyMap()
        return try {
            mapper.readValue<Map<String, Any?>>(file.readText())
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun isOnline(updatedAt: String): Boolean =
        try {
            updatedAt.isNotBlank() &&
                Duration.between(Instant.parse(updatedAt), Instant.now()).seconds <= ONLINE_WINDOW_SECONDS
        } catch (_: Exception) {
            false
        }

    private fun devicesResponse(user: ModUserState): ModDevicesResponse {
        val devices = user.devices.values.sortedByDescending { it.updatedAt }.map { it.copy(online = isOnline(it.updatedAt)) }
        return ModDevicesResponse(
            serverMod = ModServerInfo(),
            devices = devices,
            mergedDownloadedChapterIds = devices.flatMap { it.downloadedChapterIds }.distinct().sorted(),
            mergedFailedChapterIds = devices.flatMap { it.failedChapterIds }.distinct().sorted(),
            mergedKeepRules = mergeKeepRules(devices),
            userRevision = user.revision,
            serverTime = Instant.now().toString(),
        )
    }

    private fun sanitizeIds(ids: List<Int>?): List<Int>? = ids?.distinct()?.filter { it > 0 }?.sorted()?.take(50000)

    private fun sanitizeProgress(progress: Double?): Double? = progress?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)

    fun report(ctx: Context) {
        val uid = userId(ctx)
        val req =
            try {
                ctx.jsonMapper().fromJsonString<ModReportRequest>(ctx.body())
            } catch (e: Exception) {
                ctx.status(HttpStatus.BAD_REQUEST).json(mapOf("ok" to false, "error" to "invalid json"))
                return
            }
        var scheduled = false
        if (req.retry && req.chapterId != null) {
            try {
                val enqueued = DownloadManager.enqueue(uid, listOf(req.chapterId))
                scheduled = enqueued.isNotEmpty()
            } catch (e: Exception) {
                logger.warn(e) { "Mod: failed to enqueue retry for chapter ${req.chapterId}" }
            }
        }
        val entry =
            ModReportEntry(
                deviceId = req.deviceId.take(128),
                mangaId = req.mangaId,
                chapterId = req.chapterId,
                kind = req.kind.take(64),
                message = req.message.take(500),
                receivedAt = java.time.Instant.now().toString(),
                retryScheduled = scheduled,
            )
        updateUser(uid) { user ->
            user.copy(reports = (user.reports + entry).takeLast(200))
        }
        ctx.json(ModReportResponse(ok = true, retryScheduled = scheduled))
    }

    fun syncDevice(ctx: Context) {
        val uid = userId(ctx)
        val deviceId = ctx.pathParam("deviceId").take(128)
        if (syncRateLimited(uid, deviceId)) {
            ctx.header("Retry-After", "60")
            ctx.status(HttpStatus.TOO_MANY_REQUESTS).json(mapOf("ok" to false, "error" to "rate limited", "retryAfterSeconds" to 60))
            return
        }
        val req =
            try {
                ctx.jsonMapper().fromJsonString<ModDeviceSyncRequest>(ctx.body())
            } catch (e: Exception) {
                ctx.status(HttpStatus.BAD_REQUEST).json(mapOf("ok" to false, "error" to "invalid json"))
                return
            }
        val nowInstant = Instant.now()
        val now = nowInstant.toString()
        var changed = false
        val user =
            updateUser(uid) { current ->
                val prev = current.devices[deviceId]
                val incomingDownloaded = sanitizeIds(req.downloadedChapterIds)
                val incomingFailed = sanitizeIds(req.failedChapterIds)
                val listsProvided = incomingDownloaded != null || incomingFailed != null
                // Heartbeat-only syncs may omit lists; only accept them when the hash matches.
                val downloaded = incomingDownloaded ?: prev?.downloadedChapterIds ?: emptyList()
                val failed = incomingFailed ?: prev?.failedChapterIds ?: emptyList()
                val acceptedStateHash =
                    if (listsProvided) {
                        req.stateHash?.take(128)
                    } else {
                        prev?.stateHash
                    }
                val device =
                    ModDeviceState(
                        deviceId = deviceId,
                        name = req.name.take(100).ifBlank { prev?.name ?: "Device" },
                        downloadedChapterIds = downloaded,
                        failedChapterIds = failed,
                        updatedAt = now,
                        storageUsedBytes = req.storageUsedBytes?.coerceAtLeast(0) ?: prev?.storageUsedBytes,
                        storageTotalBytes = req.storageTotalBytes?.coerceAtLeast(0) ?: prev?.storageTotalBytes,
                        storageFreeBytes = req.storageFreeBytes?.coerceAtLeast(0) ?: prev?.storageFreeBytes,
                        chapterCount = req.chapterCount?.coerceAtLeast(0) ?: prev?.chapterCount,
                        keepRules = req.keepRules?.let(::sanitizeKeepRules) ?: prev?.keepRules ?: emptyList(),
                        stateHash = acceptedStateHash,
                        clientVersion = req.clientVersion?.take(64) ?: prev?.clientVersion,
                        queuedChapterIds = sanitizeIds(req.queuedChapterIds) ?: prev?.queuedChapterIds ?: emptyList(),
                        downloadingChapterIds = sanitizeIds(req.downloadingChapterIds) ?: prev?.downloadingChapterIds ?: emptyList(),
                        currentChapterId = req.currentChapterId ?: prev?.currentChapterId,
                        currentChapterName = req.currentChapterName?.take(200) ?: prev?.currentChapterName,
                        currentProgress = sanitizeProgress(req.currentProgress) ?: prev?.currentProgress,
                        lastError = req.lastError?.trim()?.take(300) ?: if (failed.isEmpty()) null else prev?.lastError,
                        revision = prev?.revision ?: 0,
                    )
                val comparablePrev = prev?.copy(updatedAt = "", online = false, revision = 0)
                val comparableNext = device.copy(updatedAt = "", online = false, revision = 0)
                changed = comparablePrev != comparableNext
                val nextDevice = device.copy(revision = if (changed) (prev?.revision ?: 0) + 1 else (prev?.revision ?: 1))
                current.copy(
                    devices = current.devices + (deviceId to nextDevice),
                    revision = if (changed) current.revision + 1 else current.revision,
                )
            }
        ctx.json(devicesResponse(user))
    }

    fun renameDevice(ctx: Context) {
        val uid = userId(ctx)
        val deviceId = ctx.pathParam("deviceId").take(128)
        val req =
            try {
                ctx.jsonMapper().fromJsonString<ModRenameRequest>(ctx.body())
            } catch (_: Exception) {
                ctx.status(HttpStatus.BAD_REQUEST).json(mapOf("ok" to false, "error" to "invalid json"))
                return
            }
        val name = req.name.trim().take(100)
        if (name.isEmpty()) {
            ctx.status(HttpStatus.BAD_REQUEST).json(mapOf("ok" to false, "error" to "name required"))
            return
        }
        val user =
            updateUser(uid) { current ->
                val prev = current.devices[deviceId] ?: return@updateUser current
                if (prev.name == name) return@updateUser current
                current.copy(
                    devices = current.devices + (deviceId to prev.copy(name = name, updatedAt = Instant.now().toString(), revision = prev.revision + 1)),
                    revision = current.revision + 1,
                )
            }
        ctx.json(devicesResponse(user))
    }

    fun deleteDevice(ctx: Context) {
        val uid = userId(ctx)
        val deviceId = ctx.pathParam("deviceId").take(128)
        val user =
            updateUser(uid) { current ->
                if (!current.devices.containsKey(deviceId)) return@updateUser current
                current.copy(
                    devices = current.devices - deviceId,
                    revision = current.revision + 1,
                )
            }
        ctx.json(devicesResponse(user))
    }

    data class ModPauseSourceRequest(
        val days: Int = 1,
        val reason: String? = null,
    )

    fun sources(ctx: Context) {
        userId(ctx)
        ctx.json(sourceStatesResponse())
    }

    fun pauseSource(ctx: Context) {
        val uid = userId(ctx)
        val sourceId = ctx.pathParam("sourceId").toLongOrNull()
        if (sourceId == null) {
            ctx.status(HttpStatus.BAD_REQUEST).json(mapOf("ok" to false, "error" to "invalid sourceId"))
            return
        }
        val req =
            try {
                ctx.jsonMapper().fromJsonString<ModPauseSourceRequest>(ctx.body().ifBlank { "{}" })
            } catch (_: Exception) {
                ModPauseSourceRequest()
            }
        val record = DownloadManager.pauseSource(sourceId, req.days.coerceIn(1, 30), setBy = "user:$uid", reason = req.reason)
        ctx.json(
            mapOf(
                "ok" to true,
                "sourceId" to sourceId.toString(),
                "pausedUntilMs" to record.pausedUntilMs,
                "pendingCount" to DownloadManager.pendingCountForSource(sourceId),
            ),
        )
    }

    fun resumeSource(ctx: Context) {
        val uid = userId(ctx)
        val sourceId = ctx.pathParam("sourceId").toLongOrNull()
        if (sourceId == null) {
            ctx.status(HttpStatus.BAD_REQUEST).json(mapOf("ok" to false, "error" to "invalid sourceId"))
            return
        }
        val resumed = DownloadManager.resumeSource(sourceId)
        ctx.json(mapOf("ok" to true, "sourceId" to sourceId.toString(), "resumedCount" to resumed))
    }

    fun dedupeQueue(ctx: Context) {
        userId(ctx)
        ctx.json(mapOf("ok" to true, "removed" to DownloadManager.dedupeQueue()))
    }

    private fun sourceStatesResponse(): List<Map<String, Any?>> {
        DownloadManager.resumeExpiredPauses()
        val pauses = SourcePause.snapshot().associateBy { it.sourceId }
        val parks = SourceRateLimit.snapshot().associateBy { it.sourceId }
        val ids = (pauses.keys + parks.keys).sorted()
        return ids.map { sourceId ->
            val pause = pauses[sourceId]
            val park = parks[sourceId]
            val name =
                runCatching {
                    kotlinx.coroutines.runBlocking {
                        suwayomi.tachidesk.manga.impl.util.source.GetSource.getSourceOrNull(sourceId)?.name
                    }
                }.getOrNull()
            mapOf(
                "sourceId" to sourceId.toString(),
                "sourceName" to name,
                "paused" to (pause != null),
                "pausedAt" to pause?.let { Instant.ofEpochMilli(it.pausedAtMs).toString() },
                "pausedUntil" to pause?.let { Instant.ofEpochMilli(it.pausedUntilMs).toString() },
                "pausedUntilMs" to pause?.pausedUntilMs,
                "pendingCount" to DownloadManager.pendingCountForSource(sourceId),
                "setBy" to pause?.setBy,
                "reason" to pause?.reason,
                "parked" to (park != null),
                "parkStatus" to park?.status,
                "parkKind" to park?.kind,
                "parkErrorCode" to park?.errorCode,
                "parkUntil" to park?.let { Instant.ofEpochMilli(it.untilMs).toString() },
                "parkUntilMs" to park?.untilMs,
                "parkMessage" to park?.message,
            )
        }
    }

    fun archiveStatus(ctx: Context) {
        userId(ctx)
        ctx.json(ArchiveBridge.archiveStatus())
    }

    /** Device confirmation that archive-restored chapters are downloaded to the device. */
    fun confirmArchiveChapters(ctx: Context) {
        userId(ctx)
        val req =
            try {
                ctx.jsonMapper().fromJsonString<ModArchiveConfirmRequest>(ctx.body())
            } catch (e: Exception) {
                ctx.status(HttpStatus.BAD_REQUEST).json(mapOf("ok" to false, "error" to "invalid json"))
                return
            }
        val ids = req.chapterIds.filter { it > 0 }.distinct().take(100)
        if (!ArchiveBridge.confirmDeviceDownloads(ids)) {
            ctx.header("Retry-After", "30")
            ctx.status(HttpStatus.SERVICE_UNAVAILABLE).json(mapOf("ok" to false, "error" to "archive unavailable"))
            return
        }
        ctx.json(mapOf("ok" to true, "confirmed" to ids))
    }

    /** Archived chapter ids so clients can pull archived chapters straight from the server. */
    fun archiveChapters(ctx: Context) {
        userId(ctx)
        val status = ArchiveBridge.archiveStatus()
        val enabled = status["enabled"] == true
        val ids = ArchiveBridge.archivedChapterIds()
        ctx.json(
            linkedMapOf(
                "enabled" to enabled,
                "available" to (status["available"] == true),
                "indexAvailable" to (ids != null),
                "chapterIds" to (ids ?: emptyList<Int>()),
            ),
        )
    }

    fun distribution(ctx: Context) {
        val uid = userId(ctx)
        val userState = loadUserState(uid)
        val snapshot =
            linkedMapOf<String, Any?>(
                "serverMod" to ModServerInfo(),
                "distribution" to ModDistribution.snapshot(uid),
                "devices" to devicesResponse(userState).devices,
                "archiveCache" to readArchiveMetrics(),
                "archiveStatus" to ArchiveBridge.archiveStatus(),
                "sources" to sourceStatesResponse(),
            )
        if (ctx.queryParam("view") == "html") {
            val embedded = mapper.writeValueAsString(snapshot).replace("</", "<\\/")
            ctx.contentType("text/html; charset=utf-8")
            ctx.result(distributionPageHtml(embedded))
            return
        }
        ctx.json(snapshot)
    }

    private fun distributionPageHtml(initialJson: String): String =
        """
        <!doctype html>
        <html lang="en">
        <head>
        <meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <title>Suwayomi Mod Distribution</title>
        <style>
          body{font-family:system-ui,Segoe UI,Roboto,sans-serif;background:#12141a;color:#e7e9ee;margin:0;padding:20px}
          h1{font-size:20px;margin:0 0 4px} h2{font-size:15px;margin:22px 0 8px;color:#c9cedb} .muted{color:#9aa0ad;font-size:13px}
          .cards{display:flex;gap:12px;flex-wrap:wrap;margin:18px 0}
          .card{background:#1c202a;border:1px solid #2b3140;border-radius:10px;padding:12px 16px;min-width:140px}
          .card b{display:block;font-size:22px;margin-top:4px}
          .devices{display:flex;gap:12px;flex-wrap:wrap}
          .device{background:#1c202a;border:1px solid #2b3140;border-radius:10px;padding:12px 14px;min-width:240px}
          .device b{display:block;margin-bottom:6px} .device div{font-size:13px;color:#c9cedb;line-height:1.5}
          .chip{font-size:11px;border-radius:999px;padding:2px 8px;margin-left:6px}
          .chip.on{background:#1f4d2b;color:#8be28b}.chip.off{background:#4d1f1f;color:#ff8b8b}
          table{width:100%;border-collapse:collapse;font-size:13px;background:#1c202a;border-radius:10px;overflow:hidden}
          th,td{padding:8px 10px;border-bottom:1px solid #2b3140;text-align:left;white-space:nowrap}
          th{color:#9aa0ad;font-weight:600;background:#171a22}
          .bad{color:#ff8b8b}.ok{color:#8be28b}.warn{color:#ffd166}
        </style>
        </head>
        <body>
          <h1>Suwayomi Mod Distribution</h1>
          <div class="muted" id="meta">Loading...</div>
          <div class="cards" id="cards"></div>
          <h2>Devices</h2>
          <div class="devices" id="devices"></div>
          <h2>Sources</h2>
          <div class="devices" id="sources"></div>
          <h2>Active page transfers</h2>
          <table><thead><tr><th>Started</th><th>Device</th><th>Manga</th><th>Chapter / Page</th><th>Route</th><th>Elapsed</th></tr></thead><tbody id="active"></tbody></table>
          <h2>Recent sends &amp; archive activity</h2>
          <table><thead><tr><th>Time</th><th>Kind</th><th>Device</th><th>Manga</th><th>Chapter / Page</th><th>Route</th><th>Status</th><th>Bytes</th><th>Ms</th><th>Detail</th></tr></thead><tbody id="rows"></tbody></table>
          <script>
            let data = $initialJson;
            const esc = (v) => String(v ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
            const fmtBytes = (n) => { n = Number(n) || 0; const u = ['B','KiB','MiB','GiB','TiB']; let i = 0; while (n >= 1024 && i < u.length - 1) { n /= 1024; i++; } return n.toFixed(i ? 1 : 0) + ' ' + u[i]; };
            const deviceName = (e) => e.deviceName || e.deviceId || (e.kind === 'archive_restore' ? 'Server queue' : 'Unknown device');
            const routeLabel = (r) => ({local:'Local', archive_restored:'Archive restored', source_online:'Source online'}[r] || (r || '—'));
            function render() {
              const d = data.distribution || {}; const c = d.counters || {}; const cache = data.archiveCache || {};
              document.getElementById('meta').textContent = 'Server mod ' + (data.serverMod?.version || '?') + ' · API ' + (data.serverMod?.apiVersion || '?') + ' · server ' + (data.serverMod?.serverVersion || '?') + ' · updated ' + (d.serverTime || '');
              document.getElementById('cards').innerHTML = [
                ['Pages served', c.pagesServed], ['Data served', fmtBytes(c.bytesServed)], ['Page errors', c.pageErrors],
                ['Local pages', c.localPages], ['Archive-restored pages', c.archiveRestoredPages], ['Source-online pages', c.sourceOnlinePages],
                ['Archive restores', c.archiveRestores], ['Restore misses', c.archiveRestoreMisses], ['Restore errors', c.archiveRestoreErrors],
                ['Cache evictions', cache.evictionsTotal], ['Cache evicted', fmtBytes(cache.evictedBytesTotal)], ['Cache free', cache.freeBytes != null ? fmtBytes(cache.freeBytes) : '—']
              ].map(([k,v]) => '<div class="card"><span class="muted">'+esc(k)+'</span><b>'+esc(v ?? 0)+'</b></div>').join('');
              const devices = data.devices || [];
              document.getElementById('devices').innerHTML = devices.length ? devices.map(dev => {
                const lines = [
                  'Downloaded ' + (dev.downloadedChapterIds || []).length + ' · Queued ' + (dev.queuedChapterIds || []).length + ' · Downloading ' + (dev.downloadingChapterIds || []).length + ' · Failed ' + (dev.failedChapterIds || []).length,
                  dev.currentChapterName ? 'Current: ' + dev.currentChapterName + (typeof dev.currentProgress === 'number' ? ' (' + Math.round(dev.currentProgress * 100) + '%)' : '') : null,
                  typeof dev.storageUsedBytes === 'number' ? 'Storage: ' + fmtBytes(dev.storageUsedBytes) + (typeof dev.storageFreeBytes === 'number' ? ' used · ' + fmtBytes(dev.storageFreeBytes) + ' free' : ' used') : null,
                  dev.clientVersion ? 'Client: ' + dev.clientVersion : null,
                  dev.updatedAt ? 'Last seen: ' + dev.updatedAt : null
                ].filter(Boolean).map(esc).join('<br>');
                return '<div class="device"><b>' + esc(dev.name || 'Device') + '<span class="chip ' + (dev.online === true ? 'on' : 'off') + '">' + (dev.online === true ? 'Online' : 'Offline') + '</span></b><div>' + lines + '</div></div>';
              }).join('') : '<div class="muted">No devices have synced their state yet.</div>';
              const active = d.active || [];
              const sources = data.sources || [];
              document.getElementById('sources').innerHTML = sources.length ? sources.map(s => {
                const lines = [];
                if (s.paused) lines.push('Paused' + (s.pausedUntil ? ' until ' + s.pausedUntil : '') + ' · ' + (s.pendingCount || 0) + ' pending' + (s.reason ? ' · ' + s.reason : ''));
                if (s.parked) lines.push('Parked: ' + (s.parkKind || '') + (s.parkStatus ? ' HTTP ' + s.parkStatus : '') + (s.parkUntil ? ' until ' + s.parkUntil : '') + (s.parkMessage ? ' · ' + s.parkMessage : ''));
                return '<div class="device"><b>' + esc(s.sourceName || ('Source ' + s.sourceId)) + '</b><div>' + lines.filter(Boolean).map(esc).join('<br>') + '</div></div>';
              }).join('') : '<div class="muted">No paused or parked sources.</div>';
              document.getElementById('active').innerHTML = active.map(a => '<tr><td>'+esc(a.startedAt)+'</td><td>'+esc(deviceName(a))+'</td><td>'+esc(a.mangaId ?? '-')+'</td><td>'+esc((a.chapterIndex ?? '-') + ' / ' + (a.pageIndex ?? '-'))+'</td><td>'+esc(routeLabel(a.route))+'</td><td>'+esc(a.elapsedMs ?? 0)+' ms</td></tr>').join('') || '<tr><td colspan="6" class="muted">No page transfers in flight right now.</td></tr>';
              document.getElementById('rows').innerHTML = (d.recent || []).slice().reverse().map(e => '<tr><td>'+esc(e.at)+'</td><td>'+esc(e.kind === 'page' ? 'Page send' : 'Archive restore')+'</td><td>'+esc(deviceName(e))+'</td><td>'+esc(e.mangaId ?? '-')+'</td><td>'+esc(e.chapterId ?? ((e.chapterIndex ?? '-') + ' / ' + (e.pageIndex ?? '-')))+'</td><td>'+esc(routeLabel(e.route))+'</td><td class="'+(e.status === 'served' || e.status === 'restored' ? 'ok' : (e.status === 'not_archived' ? 'warn' : 'bad'))+'">'+esc(e.status)+'</td><td>'+esc(e.kind === 'page' ? fmtBytes(e.bytes) : '—')+'</td><td>'+esc(e.durationMs ?? 0)+'</td><td>'+esc(e.detail || '')+'</td></tr>').join('') || '<tr><td colspan="10" class="muted">No activity yet</td></tr>';
            }
            async function refresh() {
              try {
                const tok = new URLSearchParams(location.search).get('token');
                const r = await fetch('distribution' + (tok ? '?token=' + encodeURIComponent(tok) : ''), {credentials: 'same-origin'});
                if (r.ok) data = await r.json();
              } catch (_) {}
              render();
            }
            render(); setInterval(refresh, 3000);
          </script>
        </body>
        </html>
        """.trimIndent()

    fun storage(ctx: Context) {
        val uid = userId(ctx)
        val deviceId = ctx.pathParam("deviceId").take(128)
        val req =
            try {
                ctx.jsonMapper().fromJsonString<ModStorageRequest>(ctx.body())
            } catch (e: Exception) {
                ctx.status(HttpStatus.BAD_REQUEST).json(mapOf("ok" to false, "error" to "invalid json"))
                return
            }
        val now = Instant.now().toString()
        var changed = false
        val user =
            updateUser(uid) { current ->
                val prev = current.devices[deviceId]
                val device =
                    ModDeviceState(
                        deviceId = deviceId,
                        name = req.name.take(100).ifBlank { prev?.name ?: "Device" },
                        downloadedChapterIds = prev?.downloadedChapterIds ?: emptyList(),
                        failedChapterIds = prev?.failedChapterIds ?: emptyList(),
                        updatedAt = now,
                        storageUsedBytes = req.usedBytes.coerceAtLeast(0),
                        storageTotalBytes = req.totalBytes.coerceAtLeast(0),
                        storageFreeBytes = req.freeBytes.coerceAtLeast(0),
                        chapterCount = req.chapterCount.coerceAtLeast(0),
                        keepRules = prev?.keepRules ?: emptyList(),
                        stateHash = prev?.stateHash,
                        clientVersion = prev?.clientVersion,
                        queuedChapterIds = prev?.queuedChapterIds ?: emptyList(),
                        downloadingChapterIds = prev?.downloadingChapterIds ?: emptyList(),
                        currentChapterId = prev?.currentChapterId,
                        currentChapterName = prev?.currentChapterName,
                        currentProgress = prev?.currentProgress,
                        lastError = prev?.lastError,
                        revision = prev?.revision ?: 0,
                    )
                changed = prev == null ||
                    prev.copy(updatedAt = "", online = false, revision = 0) !=
                    device.copy(updatedAt = "", online = false, revision = 0)
                val nextDevice = device.copy(revision = if (changed) (prev?.revision ?: 0) + 1 else (prev?.revision ?: 1))
                current.copy(
                    devices = current.devices + (deviceId to nextDevice),
                    revision = if (changed) current.revision + 1 else current.revision,
                )
            }
        ctx.json(devicesResponse(user))
    }

    fun devices(ctx: Context) {
        val uid = userId(ctx)
        val user = loadUserState(uid)
        ctx.json(devicesResponse(user))
    }
}
