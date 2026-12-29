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
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import suwayomi.tachidesk.global.controller.ModController
import suwayomi.tachidesk.mod.ModDistribution
import suwayomi.tachidesk.server.ApplicationDirs
import suwayomi.tachidesk.server.JavalinSetup.Attribute
import suwayomi.tachidesk.server.user.UserType
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModControllerTest {
    private lateinit var app: Javalin
    private lateinit var dataRoot: File
    private val client = OkHttpClient()
    private val json = "application/json".toMediaType()

    @BeforeEach
    fun setUp() {
        dataRoot = Files.createTempDirectory("tsumiru-mod-test").toFile()
        startKoin {
            modules(
                module {
                    single { ApplicationDirs(dataRoot = dataRoot.absolutePath) }
                },
            )
        }
        app =
            Javalin
                .create { config ->
                    config.routes.before { ctx ->
                        ctx.attribute(Attribute.TachideskUser.name, UserType.Admin(1))
                    }
                    config.routes.post("/api/v1/mod/report", ModController::report)
                    config.routes.get("/api/v1/mod/distribution", ModController::distribution)
                    config.routes.get("/api/v1/mod/devices", ModController::devices)
                    config.routes.post("/api/v1/mod/devices/{deviceId}/sync", ModController::syncDevice)
                    config.routes.post("/api/v1/mod/devices/{deviceId}/storage", ModController::storage)
                    config.routes.delete("/api/v1/mod/devices/{deviceId}", ModController::deleteDevice)
                }.start("127.0.0.1", 0)
    }

    @AfterEach
    fun tearDown() {
        app.stop()
        runCatching { stopKoin() }
        dataRoot.deleteRecursively()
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

        val stateFile = File(dataRoot, "mod-state.json")
        assertTrue(stateFile.exists())
        assertTrue(stateFile.readText().contains("\"message\":\"boom\""))
    }

    @Test
    fun `invalid json is rejected`() {
        val (code, body) = post("/api/v1/mod/devices/phone-1/sync", "{not json")
        assertEquals(400, code)
        assertTrue(body.contains("\"ok\":false"))
        assertFalse(File(dataRoot, "mod-state.json").exists())
    }
}
