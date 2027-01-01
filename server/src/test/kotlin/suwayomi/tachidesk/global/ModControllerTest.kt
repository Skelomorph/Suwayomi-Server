/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package suwayomi.tachidesk.global

import io.javalin.Javalin
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.koin.core.context.GlobalContext
import suwayomi.tachidesk.global.controller.ModController
import suwayomi.tachidesk.mod.ModDistribution
import suwayomi.tachidesk.server.ApplicationDirs
import suwayomi.tachidesk.server.JavalinSetup.Attribute
import suwayomi.tachidesk.server.user.UserType
import suwayomi.tachidesk.test.ApplicationTest
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModControllerTest : ApplicationTest() {
    private lateinit var app: Javalin
    private lateinit var dataRoot: File
    private val client = OkHttpClient()
    private val json = "application/json".toMediaType()

    @BeforeEach
    fun setUp() {
        dataRoot = File(GlobalContext.get().get<ApplicationDirs>().dataRoot)
        File(dataRoot, "mod-state").deleteRecursively()
        File(dataRoot, "mod-state.json").delete()
        app =
            Javalin
                .create { config ->
                    config.routes.before { ctx ->
                        ctx.attribute(Attribute.TachideskUser.name, UserType.Admin(1))
                    }
                    config.routes.post("/api/v1/mod/report", ModController::report)
                    config.routes.get("/api/v1/mod/distribution", ModController::distribution)
                    config.routes.get("/api/v1/mod/archive/status", ModController::archiveStatus)
                    config.routes.get("/api/v1/mod/devices", ModController::devices)
                    config.routes.post("/api/v1/mod/devices/{deviceId}/sync", ModController::syncDevice)
                    config.routes.post("/api/v1/mod/resync", ModController::forceResync)
                    config.routes.post("/api/v1/mod/settings", ModController::updateServerSettings)
                    config.routes.post("/api/v1/mod/devices/{deviceId}/storage", ModController::storage)
                    config.routes.post("/api/v1/mod/devices/{deviceId}/rename", ModController::renameDevice)
                    config.routes.delete("/api/v1/mod/devices/{deviceId}", ModController::deleteDevice)
                }.start("127.0.0.1", 0)
    }

    @AfterEach
    fun tearDown() {
        app.stop()
        File(dataRoot, "mod-state").deleteRecursively()
        File(dataRoot, "mod-state.json").delete()
    }

    private fun post(path: String, body: String): Pair<Int, String> {
        val request =
            Request
                .Builder()
                .url("http://127.0.0.1:${app.port()}$path")
                .post(body.toRequestBody(json))
                .build()
        return client.newCall(request).execute().use { it.code to it.body.string() }
    }

    private fun get(path: String): Pair<Int, String> {
        val request = Request.Builder().url("http://127.0.0.1:${app.port()}$path").get().build()
        return client.newCall(request).execute().use { it.code to it.body.string() }
    }

    @Test
    fun `archive status endpoint and distribution expose archive state`() {
        val (code, body) = get("/api/v1/mod/archive/status")
        assertEquals(200, code)
        assertTrue(body.contains("\"available\""))
        assertTrue(body.contains("\"fallbackBlocked\""))
        assertTrue(body.contains("\"indexAvailable\""))

        val (distCode, distBody) = get("/api/v1/mod/distribution")
        assertEquals(200, distCode)
        assertTrue(distBody.contains("\"archiveStatus\""))
        assertTrue(distBody.contains("\"fallbackBlocked\":false"))
        assertTrue(distBody.contains("\"indexedChapters\":null"))
    }

    @Test
    fun `sync merges chapter ids per device and returns merged state`() {
        val (syncCode, syncBody) =
            post(
                "/api/v1/mod/devices/phone-1/sync",
                """{"name":"Phone","downloadedChapterIds":[3,1,2,2],"failedChapterIds":[5],"storageUsedBytes":123,"chapterCount":3}""",
            )
        assertEquals(200, syncCode)
        assertTrue(syncBody.contains("\"deviceId\":\"phone-1\""))
        assertTrue(syncBody.contains("\"downloadedChapterIds\":[1,2,3]"))
        assertTrue(syncBody.contains("\"mergedDownloadedChapterIds\":[1,2,3]"))
        assertTrue(syncBody.contains("\"serverMod\""))
        assertTrue(syncBody.contains("\"apiVersion\":2"))
        assertTrue(syncBody.contains("\"deltaSync\""))

        val (storageCode, storageBody) =
            post(
                "/api/v1/mod/devices/tablet-2/storage",
                """{"name":"Tablet","usedBytes":50,"totalBytes":1000,"freeBytes":950,"chapterCount":2}""",
            )
        assertEquals(200, storageCode)
        assertTrue(storageBody.contains("\"deviceId\":\"tablet-2\""))
        assertTrue(storageBody.contains("\"storageUsedBytes\":50"))
        assertTrue(storageBody.contains("\"deviceId\":\"phone-1\""))

        val (listCode, listBody) = get("/api/v1/mod/devices")
        assertEquals(200, listCode)
        assertTrue(listBody.contains("\"mergedDownloadedChapterIds\":[1,2,3]"))
        assertTrue(listBody.contains("\"mergedFailedChapterIds\":[5]"))
    }

    @Test
    fun `keep rules merge by newest timestamp and old clients preserve them`() {
        val (phoneCode, phoneBody) =
            post(
                "/api/v1/mod/devices/phone-1/sync",
                """{"name":"Phone","keepRules":[{"mangaId":10,"rule":"nUnread","keepUnreadCount":5,"updatedAt":100},{"mangaId":11,"rule":"all","keepUnreadCount":3,"updatedAt":100},{"mangaId":12,"rule":"bogus","keepUnreadCount":3,"updatedAt":999}]}""",
            )
        assertEquals(200, phoneCode)
        assertTrue(phoneBody.contains("\"mangaId\":10"))
        assertTrue(phoneBody.contains("\"rule\":\"nUnread\""))

        val (tabletCode, tabletBody) =
            post(
                "/api/v1/mod/devices/tablet-2/sync",
                """{"name":"Tablet","keepRules":[{"mangaId":10,"rule":"allUnread","keepUnreadCount":7,"updatedAt":200},{"mangaId":11,"rule":"all","keepUnreadCount":3,"updatedAt":100}]}""",
            )
        assertEquals(200, tabletCode)
        assertTrue(tabletBody.contains("\"mangaId\":10"))
        assertTrue(tabletBody.contains("\"rule\":\"allUnread\""))
        assertTrue(tabletBody.contains("\"keepUnreadCount\":7"))
        assertFalse(tabletBody.contains("bogus"))

        // An old client omits keepRules entirely; the device's previous rules must remain.
        val (oldClientCode, oldClientBody) =
            post(
                "/api/v1/mod/devices/phone-1/sync",
                """{"name":"Phone","downloadedChapterIds":[1]}""",
            )
        assertEquals(200, oldClientCode)
        assertTrue(oldClientBody.contains("\"mangaId\":11"))
        assertTrue(oldClientBody.contains("\"rule\":\"allUnread\""))

        // Storage reports must not erase rules either.
        val (storageCode, storageBody) =
            post(
                "/api/v1/mod/devices/phone-1/storage",
                """{"name":"Phone","usedBytes":10,"totalBytes":100,"freeBytes":90,"chapterCount":1}""",
            )
        assertEquals(200, storageCode)
        assertTrue(storageBody.contains("\"mangaId\":11"))

        val (listCode, listBody) = get("/api/v1/mod/devices")
        assertEquals(200, listCode)
        assertTrue(listBody.contains("\"mergedKeepRules\""))
        assertTrue(listBody.contains("\"mangaId\":11"))
    }

    @Test
    fun `heartbeat fields and delta heartbeat preserve previous chapter lists`() {
        val (firstCode, firstBody) =
            post(
                "/api/v1/mod/devices/phone-1/sync",
                """{"name":"Phone","downloadedChapterIds":[1,2,3],"failedChapterIds":[9],"stateHash":"hash-a","clientVersion":"1.8.0-mod.2.2","queuedChapterIds":[4,5],"downloadingChapterIds":[6],"currentChapterId":6,"currentChapterName":"Chapter 6","currentProgress":0.5,"storageUsedBytes":100,"storageTotalBytes":1000,"storageFreeBytes":900}""",
            )
        assertEquals(200, firstCode)
        assertTrue(firstBody.contains("\"clientVersion\":\"1.8.0-mod.2.2\""))
        assertTrue(firstBody.contains("\"currentProgress\":0.5"))
        assertTrue(firstBody.contains("\"queuedChapterIds\":[4,5]"))
        assertTrue(firstBody.contains("\"downloadingChapterIds\":[6]"))
        assertTrue(firstBody.contains("\"revision\":1"))

        // Heartbeat-only: omit lists, keep same stateHash and progress updates.
        val (secondCode, secondBody) =
            post(
                "/api/v1/mod/devices/phone-1/sync",
                """{"name":"Phone","stateHash":"hash-a","currentProgress":0.75,"downloadedChapterIds":null,"failedChapterIds":null}""",
            )
        assertEquals(200, secondCode)
        assertTrue(secondBody.contains("\"downloadedChapterIds\":[1,2,3]"))
        assertTrue(secondBody.contains("\"failedChapterIds\":[9]"))
        assertTrue(secondBody.contains("\"currentProgress\":0.75"))
        assertTrue(secondBody.contains("\"revision\":2"))

        // Old client payload still replaces lists and omits new fields safely.
        val (oldCode, oldBody) =
            post("/api/v1/mod/devices/phone-1/sync", """{"name":"Phone","downloadedChapterIds":[7]}""")
        assertEquals(200, oldCode)
        assertTrue(oldBody.contains("\"downloadedChapterIds\":[7]"))
        assertTrue(oldBody.contains("\"mergedDownloadedChapterIds\":[7]"))
    }

    @Test
    fun `distribution endpoint exposes bounded activity`() {
        ModDistribution.recordPageServed(
            userId = 1,
            deviceId = "phone-1",
            deviceName = "Phone",
            mangaId = 10,
            chapterIndex = 2,
            pageIndex = 0,
            bytes = 1234,
            durationMs = 12,
            ok = true,
        )
        val (code, body) = get("/api/v1/mod/distribution")
        assertEquals(200, code)
        assertTrue(body.contains("\"pagesServed\":1"))
        assertTrue(body.contains("\"bytesServed\":1234"))
        assertTrue(body.contains("\"deviceName\":\"Phone\""))
        assertTrue(body.contains("\"serverMod\""))
    }

    @Test
    fun `report stores entry without retrying when retry is false`() {
        val (code, body) =
            post(
                "/api/v1/mod/report",
                """{"deviceId":"phone-1","mangaId":10,"chapterId":3,"kind":"download","message":"boom","retry":false}""",
            )
        assertEquals(200, code)
        assertTrue(body.contains("\"ok\":true"))
        assertTrue(body.contains("\"retryScheduled\":false"))

        val stateFile = File(dataRoot, "mod-state/user-1.json")
        assertTrue(stateFile.exists())
        assertTrue(stateFile.readText().contains("\"message\":\"boom\""))
        assertFalse(File(dataRoot, "mod-state.json").exists())
    }

    @Test
    fun `legacy mod-state migrates to per-user state file`() {
        val legacy = File(dataRoot, "mod-state.json")
        legacy.writeText(
            """{"users":{"1":{"devices":{"old-1":{"deviceId":"old-1","name":"Old Device","downloadedChapterIds":[5],"failedChapterIds":[],"updatedAt":"2026-12-29T00:00:00Z"}},"reports":[],"revision":1}}}""",
        )
        val (code, body) = get("/api/v1/mod/devices")
        assertEquals(200, code)
        assertTrue(body.contains("\"deviceId\":\"old-1\""))
        assertTrue(File(dataRoot, "mod-state/user-1.json").exists())
    }

    @Test
    fun `rate limit returns 429 with Retry-After`() {
        var limitedCode = 0
        var retryAfter = ""
        var limitedBody = ""
        for (i in 1..31) {
            val request =
                Request
                    .Builder()
                    .url("http://127.0.0.1:${app.port()}/api/v1/mod/devices/rate-phone/sync")
                    .post("""{"name":"Rate","downloadedChapterIds":[$i]}""".toRequestBody(json))
                    .build()
            client.newCall(request).execute().use { resp ->
                if (resp.code == 429) {
                    limitedCode = resp.code
                    retryAfter = resp.header("Retry-After") ?: ""
                    limitedBody = resp.body.string()
                }
            }
        }
        assertEquals(429, limitedCode)
        assertEquals("60", retryAfter)
        assertTrue(limitedBody.contains("rate limited"))
    }

    @Test
    fun `keep rule revision wins over clock skew`() {
        post(
            "/api/v1/mod/devices/clock-a/sync",
            """{"name":"A","keepRules":[{"mangaId":42,"rule":"allUnread","keepUnreadCount":3,"updatedAt":9999999999999,"revision":1}]}""",
        )
        val (code, body) =
            post(
                "/api/v1/mod/devices/clock-b/sync",
                """{"name":"B","keepRules":[{"mangaId":42,"rule":"all","keepUnreadCount":3,"updatedAt":1000,"revision":2}]}""",
            )
        assertEquals(200, code)
        assertTrue(body.contains("\"mangaId\":42"))
        assertTrue(body.contains("\"rule\":\"all\""))
        assertTrue(body.contains("\"revision\":2"))
    }

    @Test
    fun `rename device updates name and revision`() {
        post("/api/v1/mod/devices/phone-1/sync", """{"name":"Phone","downloadedChapterIds":[1]}""")
        val (code, body) = post("/api/v1/mod/devices/phone-1/rename", """{"name":"  Living Room Tablet  "}""")
        assertEquals(200, code)
        assertTrue(body.contains("\"name\":\"Living Room Tablet\""))
        assertTrue(body.contains("\"revision\":2"))
        val (badCode, badBody) = post("/api/v1/mod/devices/phone-1/rename", """{"name":"   "}""")
        assertEquals(400, badCode)
        assertTrue(badBody.contains("name required"))
    }

    @Test
    fun `route classification counters and active transfer route are exposed`() {
        val transferId =
            ModDistribution.beginPage(
                userId = 1,
                deviceId = "phone-1",
                deviceName = "Phone",
                mangaId = 7,
                chapterIndex = 3,
                pageIndex = 1,
            )
        ModDistribution.setPageRoute(transferId, "source_online")
        val (activeCode, activeBody) = get("/api/v1/mod/distribution")
        assertEquals(200, activeCode)
        assertTrue(activeBody.contains("\"route\":\"source_online\""))
        ModDistribution.finishPage(transferId, 100, 5, ok = true, route = "source_online")
        ModDistribution.recordPageServed(
            userId = 1,
            deviceId = "phone-1",
            deviceName = "Phone",
            mangaId = 7,
            chapterIndex = 3,
            pageIndex = 2,
            bytes = 200,
            durationMs = 4,
            ok = true,
            route = "archive_restored",
        )
        ModDistribution.recordPageServed(
            userId = 1,
            deviceId = "phone-1",
            deviceName = "Phone",
            mangaId = 7,
            chapterIndex = 3,
            pageIndex = 3,
            bytes = 50,
            durationMs = 1,
            ok = true,
            route = "local",
        )
        val (code, body) = get("/api/v1/mod/distribution")
        assertEquals(200, code)
        assertTrue(body.contains("\"sourceOnlinePages\":1"))
        assertTrue(body.contains("\"archiveRestoredPages\":1"))
        assertTrue(body.contains("\"localPages\":"))
    }

    @Test
    fun `keep rule tombstone revision beats newer clock timestamp`() {
        post(
            "/api/v1/mod/devices/tomb-a/sync",
            """{"name":"A","keepRules":[{"mangaId":9,"rule":"all","keepUnreadCount":3,"updatedAt":100,"revision":1}]}""",
        )
        val (code, body) =
            post(
                "/api/v1/mod/devices/tomb-b/sync",
                """{"name":"B","keepRules":[{"mangaId":9,"rule":"off","keepUnreadCount":3,"updatedAt":1,"revision":2}]}""",
            )
        assertEquals(200, code)
        assertTrue(body.contains("\"mangaId\":9"))
        assertTrue(body.contains("\"rule\":\"off\""))
        assertTrue(body.contains("\"revision\":2"))
    }

    @Test
    fun `force resync increments generation and exposes client limits`() {
        val (syncCode, syncBody) =
            post(
                "/api/v1/mod/devices/phone-1/sync",
                """{"name":"Phone"}""",
            )
        assertEquals(200, syncCode)
        assertTrue(syncBody.contains("\"resyncGeneration\":0"))
        assertTrue(syncBody.contains("\"clientLimits\""))
        assertTrue(syncBody.contains("\"maxActiveSeries\":4"))
        assertTrue(syncBody.contains("\"chaptersPerSeries\":2"))
        assertTrue(syncBody.contains("\"pendingPerSeries\":3"))
        assertTrue(syncBody.contains("\"queueMaxChapters\":50"))

        val (code, body) = post("/api/v1/mod/resync", "")
        assertEquals(200, code)
        assertTrue(body.contains("\"ok\":true"))
        assertTrue(body.contains("\"resyncGeneration\":1"))

        val (sync2Code, sync2Body) =
            post(
                "/api/v1/mod/devices/phone-1/sync",
                """{"name":"Phone"}""",
            )
        assertEquals(200, sync2Code)
        assertTrue(sync2Body.contains("\"resyncGeneration\":1"))
        assertTrue(sync2Body.contains("\"resyncRequestedAt\""))

        val (distCode, distBody) = get("/api/v1/mod/distribution")
        assertEquals(200, distCode)
        assertTrue(distBody.contains("\"forceResync\""))
        assertTrue(distBody.contains("\"generation\":1"))
    }

    @Test
    fun `admin can update server limits and invalid values are rejected`() {
        val (code, body) =
            post(
                "/api/v1/mod/settings",
                """{"maxDownloadQueueSize":1500,"maxSourcesInParallel":11,"clientMaxActiveSeries":5,"clientChaptersPerSeries":3,"clientPendingPerSeries":4,"clientQueueMaxChapters":60}""",
            )
        assertEquals(200, code)
        assertTrue(body.contains("\"ok\":true"))
        assertTrue(body.contains("\"maxDownloadQueueSize\":1500"))
        assertTrue(body.contains("\"maxSourcesInParallel\":11"))
        assertTrue(body.contains("\"clientMaxActiveSeries\":5"))
        assertTrue(body.contains("\"clientQueueMaxChapters\":60"))

        val (syncCode, syncBody) =
            post(
                "/api/v1/mod/devices/phone-1/sync",
                """{"name":"Phone"}""",
            )
        assertEquals(200, syncCode)
        assertTrue(syncBody.contains("\"maxActiveSeries\":5"))
        assertTrue(syncBody.contains("\"queueMaxChapters\":60"))

        val (badCode, badBody) = post("/api/v1/mod/settings", """{"maxSourcesInParallel":99}""")
        assertEquals(400, badCode)
        assertTrue(badBody.contains("\"ok\":false"))

        val (resetCode, _) =
            post(
                "/api/v1/mod/settings",
                """{"maxDownloadQueueSize":0,"maxSourcesInParallel":10,"clientMaxActiveSeries":4,"clientChaptersPerSeries":2,"clientPendingPerSeries":3,"clientQueueMaxChapters":50}""",
            )
        assertEquals(200, resetCode)
    }

    @Test
    fun `force resync rejects non-admin users`() {
        val nonAdminApp =
            Javalin
                .create { config ->
                    config.routes.before { ctx ->
                        ctx.attribute(Attribute.TachideskUser.name, UserType.User(2, emptyList()))
                    }
                    config.routes.post("/api/v1/mod/resync", ModController::forceResync)
                }.start("127.0.0.1", 0)
        try {
            val request =
                Request
                    .Builder()
                    .url("http://127.0.0.1:${nonAdminApp.port()}/api/v1/mod/resync")
                    .post("".toRequestBody(json))
                    .build()
            client.newCall(request).execute().use {
                assertEquals(403, it.code)
                assertTrue(it.body.string().contains("admin only"))
            }
        } finally {
            nonAdminApp.stop()
        }
    }

    @Test
    fun `invalid json is rejected`() {
        val (code, body) = post("/api/v1/mod/devices/phone-1/sync", "{not json")
        assertEquals(400, code)
        assertTrue(body.contains("\"ok\":false"))
        assertFalse(File(dataRoot, "mod-state/user-1.json").exists())
        assertFalse(File(dataRoot, "mod-state.json").exists())
    }
}
