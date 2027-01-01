package suwayomi.tachidesk.global

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import io.javalin.apibuilder.ApiBuilder.delete
import io.javalin.apibuilder.ApiBuilder.get
import io.javalin.apibuilder.ApiBuilder.path
import io.javalin.apibuilder.ApiBuilder.post
import io.javalin.apibuilder.ApiBuilder.ws
import suwayomi.tachidesk.global.controller.ModController
import suwayomi.tachidesk.global.controller.SettingsController
import suwayomi.tachidesk.global.controller.WebViewController

object GlobalAPI {
    fun defineEndpoints() {
        path("settings") {
            get("about", SettingsController.about)
        }
        path("webview") {
            get("", WebViewController.webview)
            ws("", WebViewController::webviewWS)
        }
        path("mod") {
            post("report", ModController::report)
            get("distribution", ModController::distribution)
            get("archive/status", ModController::archiveStatus)
            get("archive/chapters", ModController::archiveChapters)
            post("archive/confirm", ModController::confirmArchiveChapters)
            path("sources") {
                get("", ModController::sources)
                post("{sourceId}/pause", ModController::pauseSource)
                post("{sourceId}/resume", ModController::resumeSource)
                post("{sourceId}/retry", ModController::retrySource)
                post("{sourceId}/skip", ModController::skipAndRetrySource)
            }
            post("queue/dedupe", ModController::dedupeQueue)
            post("resync", ModController::forceResync)
            post("settings", ModController::updateServerSettings)
            path("devices") {
                get("", ModController::devices)
                post("{deviceId}/sync", ModController::syncDevice)
                post("{deviceId}/storage", ModController::storage)
                post("{deviceId}/rename", ModController::renameDevice)
                delete("{deviceId}", ModController::deleteDevice)
            }
        }
    }
}
