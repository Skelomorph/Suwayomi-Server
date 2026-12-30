# Suwayomi Server Mod Release Workflow

Last updated: 2026-12-30 (fork release `v1.0.0-mod.3.1`).

Follow this checklist for every server mod release. Update the README **Fork tracking** table
(fork release, Docker image tag, upstream baseline, docs updated date), `CHANGELOG-mod.md` heading
date, and the `Last updated` line in this file/`UPGRADING.md` on every release.

## 1. Prepare the release

1. If rebasing on a new upstream Suwayomi-Server commit/image:
   - Update the `FROM ghcr.io/suwayomi/suwayomi-server@sha256:...` digest in `Dockerfile`.
   - Merge/rebase fork onto upstream and confirm all fork patches are still present:
     - `ArchiveBridge.kt` + `ChapterForDownload.restoreFromArchive`
     - `DownloadManager.isChapterPending` + `ChapterType.isDownloaded`
     - `JavalinSetup.PATH_PAGE_PATTERN` 503 page-error mapping
     - `KcefHelper.utf8Document` + `KcefWebViewProvider` (PR #2623)
     - `ModController.kt` + `ModDistribution.kt` + `GlobalAPI.kt` `/api/v1/mod` routes
     - `MangaController.pageRetrieve` distribution telemetry + `ArchiveBridge` restore telemetry
   - Optional host toolkit: `extras/archive-toolkit/` (`python3 -m unittest test_restore_headroom.py -v` where `cryptography` is installed)
2. Update `CHANGELOG-mod.md`, `README.md`, `UPGRADING.md` and default `config/server.conf` if needed.
3. Run checks:
   ```bash
   ./gradlew -Dorg.gradle.jvmargs=-Xmx4g :server:test :server:shadowJar --no-daemon
   ```
   Confirm the **fat jar** exists at `server/build/Suwayomi-Server-v<version>.jar`
   (do NOT use the thin `server/build/libs/server-1.0.jar`; it lacks dependencies and fails with
   `NoClassDefFoundError: kotlinx.coroutines.GlobalScope`).
   Verify jar markers (`jar tf`):
   `suwayomi/tachidesk/archive/ArchiveBridge.class`, `ModController.class`,
   `DownloadManager.class`, `ChapterType.class`, `JavalinSetup.class`, `kotlinx/coroutines/GlobalScope.class`.
4. Runtime-test the Docker toolkit where possible:
   - `docker compose config` / `docker compose up -d --build`, fresh volume should seed
     `data/server.conf`, WebUI 200, `/api/v1/mod/devices` 200 (auth NONE) or 401 (auth enabled).
   - Never run a full Docker build on a production homelab host if disk/RAM is tight; use CI or a
     test host.

## 2. Pre-release browser/runtime test gate

Do not push a release tag or publish assets until these checks pass for the exact commit being released.

### Docker / server runtime
- [ ] `./gradlew -Dorg.gradle.jvmargs=-Xmx4g :server:test :server:shadowJar --no-daemon` succeeds.
- [ ] Fat jar (`server/build/Suwayomi-Server-v<version>.jar`) exists and contains the markers (`ArchiveBridge`, `ModController`, `DownloadManager.isChapterPending`, `ChapterType`, `JavalinSetup`, `kotlinx.coroutines.GlobalScope`). Never deploy the thin `server/build/libs/server-1.0.jar`.
- [ ] Fresh-volume Docker runtime test: build image, start on a test port, confirm `data/server.conf` is seeded, `GET /` = 200, `GET /api/v1/mod/devices` = 200 with auth `NONE` (or 401 with auth enabled), no startup errors.
- [ ] For a running server/homelab deployment: verify `/opt/suwayomi/data/webUI/index.html` includes `/throttle-widget.js`, `/throttle-status.json` returns raw stats JSON, and `/downloads` returns 200.
- [ ] Distribution view check: `GET /api/v1/mod/distribution` returns `serverMod` + counters/recent events; `GET /api/v1/mod/devices?` (auth) shows compatibility block; open `/api/v1/mod/distribution?view=html` in a browser and verify the auto-refreshing page renders (pages/bytes/restore metrics + recent rows) without console errors.
- [ ] Optional archive toolkit: run `python3 -m unittest test_restore_headroom.py -v` in `extras/archive-toolkit` where `cryptography` is available.

### Backward compatibility checks (mandatory for every server change/release)
- [ ] **Replace-in-place compatibility:** upgrading from the previous Server Mod jar preserves existing data (`database.mv.db`, `server.conf`, downloads, backups, `mod-state.json`). New JSON/config fields must be additive with safe defaults; old `mod-state.json` must load unchanged.
- [ ] **API compatibility:** existing `/api/v1/mod` endpoints keep accepting previous client payloads (missing fields default); new fields are optional/additive. Old clients (or clients without mod support) continue working against the new server, and the new client degrades gracefully against an older server. Verify `serverMod`, heartbeat-only lists preservation, old full-list payload, and `DELETE` device route.
- [ ] **Config/toolkit compatibility:** existing `server.conf` keys and default behavior remain valid; Docker upgrades keep `data/` and `server.conf`; `scripts/update.sh` preserves data and previous image tag for rollback. Never require destructive DB/config changes in a minor release.
- [ ] **Jar/upstream compatibility:** replacing the patched startup jar in the pinned image still boots, passes guard markers/SHA checks, and preserves queue/library/archive state; record any upstream image digest change explicitly in `UPGRADING.md`/release notes.
- [ ] If a breaking change is unavoidable, bump the mod release major/minor appropriately, provide migration or fallback handling, and document it in `CHANGELOG-mod.md` and `UPGRADING.md`.

### Browser visual check (mandatory)
1. Open the server WebUI in a real browser at `/downloads`.
2. If the homelab Download stats widget is deployed, confirm the **Downloads & archive** card renders above the queue with live values: Downloaded total, Local chapters, Free space, Archive activity (Archived/Unarchived/Purged/Repurged), Cumulative history toggle, and queue/throttle footer; no clipped or overflowing text.
3. Verify the WebUI root and key page load without console errors introduced by the new jar.
4. Capture a screenshot of `/downloads` and include it in the release test record.

### Homelab deployment gate
- [ ] Backups taken: jar (`patched/tachidesk_latest.jar.pre-*`), `guard.expected.json.bak-*`, `docker-compose.yml.bak-*`.
- [ ] Host and container jar SHA256 match after deploy; guard rc=0; archive `/health` 200; `/api/v1/mod/devices` returns 401 with UI_LOGIN (or 200 with auth NONE).
- [ ] Record/update HomeLab `docs/status-notes.js` + `docs/changelog.md` and run `publish-status-changelog.ps1` (`VERIFY PASS`) for any monitored-service restart.

## 3. Publish to GitHub + GHCR

1. Commit on `master` and push:
   ```bash
   git add -A
   git update-index --chmod=+x scripts/install.sh scripts/update.sh docker/entrypoint.sh
   git commit -m "Mod v1: ..."
   git push origin master
   ```
2. Create and push a tag:
   ```bash
   git tag v1.0.0-mod.N
   git push origin v1.0.0-mod.N
   ```
3. GitHub Actions `Publish Docker image` builds the multi-stage Dockerfile and pushes:
   - `ghcr.io/skelomorph/suwayomi-server:v1.0.0-mod.N`
   - `ghcr.io/skelomorph/suwayomi-server:latest`
   Verify the workflow succeeds and test the image if possible
   (`docker manifest inspect ghcr.io/skelomorph/suwayomi-server:v1.0.0-mod.N`).
4. Create a GitHub release for the tag (e.g. title `Suwayomi Server Mod v1.0.0-mod.N`) and attach
   the built **fat jar** (e.g. `Suwayomi-Server-Mod-3.1.jar`). Generate the release body from only
   that version's changelog section (never pass `CHANGELOG-mod.md` directly as `--notes-file`):
   ```bash
   python3 scripts/release-notes.py v1.0.0-mod.N --changelog CHANGELOG-mod.md > release-notes.md
   gh release create v1.0.0-mod.N Suwayomi-Server-Mod-N.jar \
     --title "Suwayomi Server Mod v1.0.0-mod.N" --notes-file release-notes.md
   ```
   Keep `config/server.conf`, `docker-compose.yml`, `Dockerfile`, `UPGRADING.md` and `RELEASING.md`
   in the repo. Do not let upstream release workflows publish; they are restricted
   (`upstream-v*` only for `CI Publish`, release triggers removed from
   `Docker Build Stable`/`Publish to WinGet`).
5. Copy the fat jar and updated docs to your private deployment artifacts folder (outside this repo)
   and verify SHA256.

## 4. Private deployment verification (generic)

Private deployments may have their own jar mount, guard script and reverse proxy; verify generically:

1. Pre-flight/backup the existing jar, compose/config and any guard expectation.
2. Upload the fat jar; record `sha256sum`.
3. Stop service, install jar, update guard expectation if present, recreate the container.
4. Verify:
   - WebUI returns `200` at `http://<server-host>:<port>/`
   - host and container jar SHA256 match
   - optional guard check returns 0 and archive `/health` returns 200
   - `curl -o /dev/null -w '%{http_code}' http://<server-host>:<port>/api/v1/mod/devices` returns
     401 with UI_LOGIN (or 200 with auth NONE)
5. Record maintenance/restarts in your private status changelog and backup share if you maintain one.

## 5. Rollback
- Stop container, restore `docker-compose.yml.bak-*`, `tachidesk_latest.jar.pre-*`,
  `guard.expected.json.bak-*`, remove `guard.blocked`, then `docker compose up -d --force-recreate`.
- For image rollback: restore pinned image digest in compose; for data issues restore pre-upgrade
  backups.

## Definition of Done (mandatory)
- Build a requirement-to-evidence checklist for every backlog acceptance bullet; mark an item
  **partial** and open a follow-up item for any unchecked bullet instead of calling it complete.
- Every user-facing server page/panel must be linked from the normal WebUI navigation/menu, have a
  secure login/token flow, and be verified in a real browser screenshot showing the navigation path.
- Verify old client payloads and old state files against the new server; new fields must be additive.
- Do not claim completion from endpoint/unit tests alone; require real browser visual verification,
  Docker/runtime checks, and live health checks where applicable.
## Release cadence and test builds

- **Daily changes -> CI artifacts only:** branch pushes build the server `jar` artifact; no tag or release for routine testing. Artifacts require a GitHub login to download and expire (~90 days).
- **Nightly pre-release:** `.github/workflows/nightly-prerelease.yml` runs nightly (08:00 UTC), skips when HEAD matches the last `nightly-*` pre-release, otherwise publishes a `nightly-YYYYMMDD-<shortsha>` **pre-release** with the server fat JAR. Pre-releases are never GitHub Latest and must never update Docker `:latest`; the workflow keeps only the newest two nightly pre-releases.
- **Formal releases only when** approved, a critical/major bug fix cannot wait, or a whole batch of changes is ready. Formal releases use `v*` tags (`v1.0.0-mod.N`) with single-section release notes from `scripts/release-notes.py`; only formal releases may update Docker `:latest`. Keep an Unreleased/batch changelog section and bump the version only then.
- Hotfix tags are only for critical outage/regression/data-loss/security/unusable-release cases and must state why in the changelog.
- `nightly-*` tags and branch CI builds are test-only and must not trigger formal release or Docker `:latest` jobs.
