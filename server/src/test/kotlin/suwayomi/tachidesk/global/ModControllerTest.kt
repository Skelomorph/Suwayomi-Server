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
                    config.routes.get("/api/v1/mod/devices", ModController::devices)
                    config.routes.post("/api/v1/mod/devices/{deviceId}/sync", ModController::syncDevice)
                    config.routes.post("/api/v1/mod/devices/{deviceId}/storage", ModController::storage)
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
