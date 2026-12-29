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
import suwayomi.tachidesk.mod.ModDistribution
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
 */
object ModController {
    const val MOD_VERSION = "1.0.0-mod.2.1"
    const val MOD_API_VERSION = 2
    val MOD_CAPABILITIES =
        listOf(
            "devices",
            "reports",
            "storage",
            "keepRules",
            "heartbeat",
            "deltaSync",
            "deviceProgress",
            "distribution",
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

    data class ModKeepRule(
        val mangaId: Int = 0,
        val rule: String = "off",
        val keepUnreadCount: Int = 3,
        val updatedAt: Long = 0,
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
        val stateHash: String? = null,
        val clientVersion: String? = null,
        val queuedChapterIds: List<Int> = emptyList(),
        val downloadingChapterIds: List<Int> = emptyList(),
        val currentChapterId: Int? = null,
        val currentChapterName: String? = null,
        val currentProgress: Double? = null,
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

    fun distribution(ctx: Context) {
        val uid = userId(ctx)
        val userState = loadState().users[uid.toString()] ?: ModUserState()
        val snapshot =
            linkedMapOf<String, Any?>(
                "serverMod" to ModServerInfo(),
                "distribution" to ModDistribution.snapshot(uid),
                "devices" to devicesResponse(userState).devices,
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
          h1{font-size:20px;margin:0 0 4px} .muted{color:#9aa0ad;font-size:13px}
          .cards{display:flex;gap:12px;flex-wrap:wrap;margin:18px 0}
          .card{background:#1c202a;border:1px solid #2b3140;border-radius:10px;padding:12px 16px;min-width:140px}
          .card b{display:block;font-size:22px;margin-top:4px}
          table{width:100%;border-collapse:collapse;font-size:13px;background:#1c202a;border-radius:10px;overflow:hidden}
          th,td{padding:8px 10px;border-bottom:1px solid #2b3140;text-align:left;white-space:nowrap}
          th{color:#9aa0ad;font-weight:600;background:#171a22}
          .bad{color:#ff8b8b}.ok{color:#8be28b}
        </style>
        </head>
        <body>
          <h1>Suwayomi Mod Distribution</h1>
          <div class="muted" id="meta">Loading...</div>
          <div class="cards" id="cards"></div>
          <table><thead><tr><th>Time</th><th>Kind</th><th>Device</th><th>Manga</th><th>Chapter / Page</th><th>Status</th><th>Bytes</th><th>Ms</th><th>Detail</th></tr></thead><tbody id="rows"></tbody></table>
          <script>
            let data = $initialJson;
            const esc = (v) => String(v ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
            function render() {
              const d = data.distribution || {}; const c = d.counters || {};
              document.getElementById('meta').textContent = 'Server mod ' + (data.serverMod?.version || '?') + ' · API ' + (data.serverMod?.apiVersion || '?') + ' · server ' + (data.serverMod?.serverVersion || '?') + ' · updated ' + (d.serverTime || '');
              document.getElementById('cards').innerHTML = [
                ['Pages served', c.pagesServed], ['Bytes served', c.bytesServed], ['Page errors', c.pageErrors],
                ['Archive restores', c.archiveRestores], ['Restore errors', c.archiveRestoreErrors], ['Restore misses', c.archiveRestoreMisses]
              ].map(([k,v]) => '<div class="card"><span class="muted">'+esc(k)+'</span><b>'+esc(v ?? 0)+'</b></div>').join('');
              document.getElementById('rows').innerHTML = (d.recent || []).slice().reverse().map(e => '<tr><td>'+esc(e.at)+'</td><td>'+esc(e.kind)+'</td><td>'+esc(e.deviceName || e.deviceId || '-')+'</td><td>'+esc(e.mangaId ?? '-')+'</td><td>'+esc((e.chapterIndex ?? '-') + ' / ' + (e.pageIndex ?? '-'))+'</td><td class="'+(e.status === 'served' || e.status === 'restored' ? 'ok' : 'bad')+'">'+esc(e.status)+'</td><td>'+esc(e.bytes ?? 0)+'</td><td>'+esc(e.durationMs ?? 0)+'</td><td>'+esc(e.detail || '')+'</td></tr>').join('') || '<tr><td colspan="9" class="muted">No activity yet</td></tr>';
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
        val state = loadState()
        val user = state.users[uid.toString()] ?: ModUserState()
        ctx.json(devicesResponse(user))
    }
}
