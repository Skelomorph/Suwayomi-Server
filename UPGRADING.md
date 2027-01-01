# Upgrading Suwayomi Server Mod

Last updated: 2027-01-01 (fork release `v1.0.0-mod.3.3`).

This fork carries all server-side customizations in source (no post-build class splicing required):

- Mod REST API: `ModController.kt` + `ModDistribution.kt` + `GlobalAPI.kt` (`/api/v1/mod/...`, compatibility block, heartbeat/delta sync, distribution view)
- Queue-visible downloads: `DownloadManager.kt` (`isChapterPending`), `ChapterType.kt` (`isDownloaded`)
- Queue-friendly page errors: `JavalinSetup.kt` (`sourceFailed` -> 503 for chapter page fetches)
- Comix UTF-8 fix (PR #2623): `AndroidCompat/.../KcefHelper.kt` + `KcefWebViewProvider.kt`
- Optional archive-first hook: `archive/ArchiveBridge.kt` + `manga/impl/chapter/ChapterForDownload.kt` (records telemetry)
- Outbound transfer telemetry: `manga/controller/MangaController.kt` page responses
- Optional host toolkit carry-over: `extras/archive-toolkit/` (sanitized archive service, restore headroom eviction, throttle, WebUI widget, regression test; see its README)

## Same-fork upgrade

```bash
git pull --ff-only
./scripts/update.sh
```

`update.sh` backs up config, `data/server.conf`, metadata of `data/` (excluding downloads/webUI/extensions/cache) and tags the previous image as `suwayomi-server-mod:backup-<timestamp>`, then rebuilds/recreates with `docker compose up -d --build --pull` and checks the WebUI.

Rollback:

```bash
docker compose down
docker tag suwayomi-server-mod:backup-<timestamp> suwayomi-server-mod:local
docker compose up -d --no-build
```

Data backups (`data/backups/*.tachibk`) are created by Suwayomi's scheduled backup; export one before major upgrades.

## Upgrading to a newer upstream Suwayomi-Server

1. **Pre-flight**
   - Back up `config/server.conf`, the data directory (at least `server.conf`, `database.mv.db`, `backups/`), and export a library backup from the WebUI.
   - Note the current base image digest from `Dockerfile` and the current jar SHA256.
2. **Rebase/merge the fork onto the new upstream commit**
   - Fetch upstream `Suwayomi/Suwayomi-Server` and merge/rebase your fork branch.
   - Re-check the patch points listed above still contain their markers:
     - `grep -R "restoreFromArchive" server/src/main/kotlin/suwayomi/tachidesk/manga/impl/chapter/ChapterForDownload.kt`
     - `grep -R "isChapterPending" server/src/main/kotlin/suwayomi/tachidesk/`
     - `grep -R "PATH_PAGE_PATTERN" server/src/main/kotlin/suwayomi/tachidesk/server/JavalinSetup.kt`
     - `grep -R "utf8Document" AndroidCompat/src/main/java/xyz/nulldev/androidcompat/webkit/`
     - `ls server/src/main/kotlin/suwayomi/tachidesk/archive/ArchiveBridge.kt`
   - If upstream merged PR #2623, the UTF-8 fix may be dropped; keep the archive hook, queue-visible/503 patch and Mod API.
3. **Update the official base image digest**
   - Update the `FROM ghcr.io/suwayomi/suwayomi-server@sha256:...` digest in `Dockerfile` to the matching upstream image release.
4. **Build and test**
   ```bash
   ./gradlew -Dorg.gradle.jvmargs=-Xmx4g -Pkotlin.compiler.execution.strategy=in-process :server:test --no-daemon
   ./gradlew -Dorg.gradle.jvmargs=-Xmx4g :server:shadowJar --no-daemon
   # confirm the fat jar: server/build/Suwayomi-Server-v<version>.jar
   # (never deploy the thin server/build/libs/server-1.0.jar)
   docker compose build
   ```
5. **Deploy**
   ```bash
   ./scripts/update.sh
   ```
   Verify: WebUI 200, library/queue preserved, `/api/v1/mod/devices` responds (401 without auth in authenticated modes), logs show no startup errors, and if archive hook is configured, `SUWAYOMI_ARCHIVE_URL/health` is reachable.
6. **Rollback** using the previous image tag and `config/`/`data/` backups from `scripts/update.sh`.

## Homelab-specific migration note

A homelab deployment that previously produced a patched jar by splicing classes can replace its patched jar with the jar built from this fork; the source hooks above include the archive-first hook, Comix UTF-8 fix and queue-visible/503 patch. Keep your external archive service configured via `SUWAYOMI_ARCHIVE_URL` / `SUWAYOMI_ARCHIVE_TOKEN`, and update any external guard expected SHA256 after replacing the jar.
