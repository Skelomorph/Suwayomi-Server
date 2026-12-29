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
import suwayomi.tachidesk.manga.impl.download.DownloadManager
import suwayomi.tachidesk.server.ApplicationDirs
import suwayomi.tachidesk.server.JavalinSetup.Attribute
import suwayomi.tachidesk.server.JavalinSetup.getAttribute
import suwayomi.tachidesk.server.user.requireUser
import suwayomi.tachidesk.server.user.requireUserWithBasicFallback
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File

/**
 * LOCAL MOD: server-side helpers for Tsumiru Mod clients.
 *  - POST /api/v1/mod/report: record a client failure report and optionally re-enqueue the chapter.
 *  - POST /api/v1/mod/devices/{deviceId}/sync: report downloaded/failed chapters and keep rules for cross-device sync.
 *  - POST /api/v1/mod/devices/{deviceId}/storage: report device storage usage.
 *  - GET  /api/v1/mod/devices: list known devices, merged downloaded chapters and merged keep rules for this user.
 */
object ModController {
    private val logger = KotlinLogging.logger {}
    private val mapper = jacksonObjectMapper()
    private val stateLock = Any()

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

    data class ModKeepRule(
        val mangaId: Int = 0,
        val rule: String = "off",
        val keepUnreadCount: Int = 3,
        val updatedAt: Long = 0,
    )

    data class ModDeviceSyncRequest(
        val name: String = "Device",
        val downloadedChapterIds: List<Int> = emptyList(),
        val failedChapterIds: List<Int> = emptyList(),
        val storageUsedBytes: Long? = null,
        val storageTotalBytes: Long? = null,
        val storageFreeBytes: Long? = null,
        val chapterCount: Int? = null,
        // Null means an older client omitted the field: preserve this device's previous rules.
        val keepRules: List<ModKeepRule>? = null,
    )

    data class ModStorageRequest(
        val name: String = "Device",
        val usedBytes: Long = 0,
        val totalBytes: Long = 0,
        val freeBytes: Long = 0,
        val chapterCount: Int = 0,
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
    )

    data class ModUserState(
        val devices: Map<String, ModDeviceState> = emptyMap(),
        val reports: List<ModReportEntry> = emptyList(),
    )

    data class ModState(
        val users: Map<String, ModUserState> = emptyMap(),
    )

    data class ModDevicesResponse(
        val devices: List<ModDeviceState> = emptyList(),
        val mergedDownloadedChapterIds: List<Int> = emptyList(),
        val mergedFailedChapterIds: List<Int> = emptyList(),
        val mergedKeepRules: List<ModKeepRule> = emptyList(),
    )

    private fun stateFile(): File = File(Injekt.get<ApplicationDirs>().dataRoot, "mod-state.json")

    private fun loadState(): ModState =
        synchronized(stateLock) {
            try {
                val file = stateFile()
                if (file.exists()) {
                    mapper.readValue<ModState>(file.readText())
                } else {
                    ModState()
                }
            } catch (e: Exception) {
                logger.warn(e) { "Mod: failed to read mod-state.json; starting fresh" }
                ModState()
            }
        }

    private fun saveState(state: ModState) {
        synchronized(stateLock) {
            try {
                val file = stateFile()
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, "mod-state.json.tmp")
                tmp.writeText(mapper.writeValueAsString(state))
                if (!tmp.renameTo(file)) {
                    file.writeText(tmp.readText())
                    tmp.delete()
                }
            } catch (e: Exception) {
                logger.warn(e) { "Mod: failed to save mod-state.json" }
            }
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
            val state = loadState()
            val current = state.users[userId.toString()] ?: ModUserState()
            val transformed = transform(current)
            val next = transformed.copy(devices = trimDevices(transformed.devices))
            val users = state.users.toMutableMap()
            users[userId.toString()] = next
            saveState(state.copy(users = users))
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
                )
            }
            .groupBy { it.mangaId }
            .mapNotNull { (_, copies) -> copies.maxByOrNull { it.updatedAt } }
            .sortedBy { it.mangaId }
            .take(5000)

    private fun mergeKeepRules(devices: Collection<ModDeviceState>): List<ModKeepRule> {
        val best = mutableMapOf<Int, ModKeepRule>()
        for (device in devices) {
            for (candidate in device.keepRules) {
                val current = best[candidate.mangaId]
                if (current == null ||
                    candidate.updatedAt > current.updatedAt ||
                    (candidate.updatedAt == current.updatedAt && candidate.rule != "off" && current.rule == "off")
                ) {
                    best[candidate.mangaId] = candidate
                }
            }
        }
        return best.values.sortedBy { it.mangaId }
    }

    private fun devicesResponse(user: ModUserState): ModDevicesResponse {
        val devices = user.devices.values.sortedByDescending { it.updatedAt }
        return ModDevicesResponse(
            devices = devices,
            mergedDownloadedChapterIds = devices.flatMap { it.downloadedChapterIds }.distinct().sorted(),
            mergedFailedChapterIds = devices.flatMap { it.failedChapterIds }.distinct().sorted(),
            mergedKeepRules = mergeKeepRules(devices),
        )
    }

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
        val req =
            try {
                ctx.jsonMapper().fromJsonString<ModDeviceSyncRequest>(ctx.body())
            } catch (e: Exception) {
                ctx.status(HttpStatus.BAD_REQUEST).json(mapOf("ok" to false, "error" to "invalid json"))
                return
            }
        val now = java.time.Instant.now().toString()
        val user =
            updateUser(uid) { current ->
                val prev = current.devices[deviceId]
                val device =
                    ModDeviceState(
                        deviceId = deviceId,
                        name = req.name.take(100),
                        downloadedChapterIds = req.downloadedChapterIds.distinct().sorted().take(50000),
                        failedChapterIds = req.failedChapterIds.distinct().sorted().take(50000),
                        updatedAt = now,
                        storageUsedBytes = req.storageUsedBytes?.coerceAtLeast(0) ?: prev?.storageUsedBytes,
                        storageTotalBytes = req.storageTotalBytes?.coerceAtLeast(0) ?: prev?.storageTotalBytes,
                        storageFreeBytes = req.storageFreeBytes?.coerceAtLeast(0) ?: prev?.storageFreeBytes,
                        chapterCount = req.chapterCount?.coerceAtLeast(0) ?: prev?.chapterCount,
                        keepRules = req.keepRules?.let(::sanitizeKeepRules) ?: prev?.keepRules ?: emptyList(),
                    )
                current.copy(devices = current.devices + (deviceId to device))
            }
        ctx.json(devicesResponse(user))
    }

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
        val now = java.time.Instant.now().toString()
        val user =
            updateUser(uid) { current ->
                val prev = current.devices[deviceId]
                val device =
                    ModDeviceState(
                        deviceId = deviceId,
                        name = req.name.take(100),
                        downloadedChapterIds = prev?.downloadedChapterIds ?: emptyList(),
                        failedChapterIds = prev?.failedChapterIds ?: emptyList(),
                        updatedAt = now,
                        storageUsedBytes = req.usedBytes.coerceAtLeast(0),
                        storageTotalBytes = req.totalBytes.coerceAtLeast(0),
                        storageFreeBytes = req.freeBytes.coerceAtLeast(0),
                        chapterCount = req.chapterCount.coerceAtLeast(0),
                        keepRules = prev?.keepRules ?: emptyList(),
                    )
                current.copy(devices = current.devices + (deviceId to device))
            }
        ctx.json(devicesResponse(user))
    }

    fun devices(ctx: Context) {
        val uid = userId(ctx)
        val state = loadState()
        val user = state.users[uid.toString()] ?: ModUserState()
        ctx.json(devicesResponse(user))
    }
}
