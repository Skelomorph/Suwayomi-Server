# Suwayomi Server Mod Changelog

Unofficial community mod of [Suwayomi-Server](https://github.com/Suwayomi/Suwayomi-Server).
Pairs with **Tsumiru Mod**: https://github.com/Skelomorph/Suwayomi-Tsumiru

## Unreleased (branch test build; no formal release during freeze)

Backlog review: #25 archive-outage resilience completed and verified; remaining resilience follow-ups recorded as #26-#29 in `HomeLab/docs/suwayomi-backlog.md`; #14 and #23 remain deferred.

- **Server-to-device archive fast path:** new `GET /api/v1/mod/archive/chapters` (auth) returns archived chapter ids for device planners; `Page.getPageImage` lazily restores an archived chapter from the archive service on page request (per-chapter lock, global restore semaphore 2, marks the chapter downloaded via `updateChapterPersistence`, reports `archive_restored` route) so devices can pull archived chapters without the source download queue; archive unavailable/restore failures return the existing 503 + `Retry-After: 30` (`ArchiveUnavailableException`) instead of falling back to sources.
- **Device confirmation cleanup:** new `POST /api/v1/mod/archive/confirm` (`{chapterIds:[...]}`, auth) forwards to the archive service `/confirm`, which purges restored server copies (verifying the archive still holds the chapter and the file is unchanged since restore, batched Suwayomi API delete, cached login token) immediately after a device confirms the chapter is downloaded; cache index/restored metadata by mtime. Host `archive_downloads.py` also treats any synced device's downloaded list as confirmation as a fallback for older clients.
- **Archive outage resilience (#25):** `ArchiveBridge` reads a compact local chapter-index mirror (`mod-state/archive-index.json`) and guard status (`mod-state/archive-status.json`), reports `available/indexedChapters/fallbackBlocked`, and returns `UNAVAILABLE` for indexed chapters when the archive mount/service is down; `ChapterForDownload` throws `ArchiveUnavailableException` instead of falling back to online sources; `Downloader` keeps the chapter queued/waiting with `ARCHIVE_UNAVAILABLE` and retries every 10 s; REST maps it to 503 + `Retry-After`; new `GET /api/v1/mod/archive/status` (auth) and `archiveStatus` in `/api/v1/mod/distribution`; capability `archiveStatus`.
- **Library update default:** `server.globalUpdateInterval` default changed from 12h to **4h** (minimum lowered from 6h to 1h); live `server.conf` updated to 4h; client automatic-update toggle default changed from 12h to 4h.
- **Tests:** new `ArchiveBridgeTest` (status/index/HTTP restore/404/500/no-fallback) and `ModControllerTest` route/distribution coverage; full server suite 653/653 passed.

## Server Mod 3.2 - `v1.0.0-mod.3.2` - 2026-12-31

Backlog review: #22 duplicate-identity enqueue timeout fixed and verified; #14 (MangaFire phone-hotspot egress) and #23 (runner/CI hardening) remain deferred by user per `HomeLab/docs/suwayomi-backlog.md`.

### New Features
- **Lightweight queue summary**: new `downloadQueueSummary` GraphQL query returns the downloader state, total queue count, pending count, paused sources, and only the actively downloading items (`DownloadType`), letting Active Server refresh without transferring the full queue.
- **Per-source pacing & stall guard (items 13/14):** shared per-source gate (1 in-flight permit across downloader + on-demand page serving + page-list metadata), one series per source with 5 s chapter pause / 60 s series-switch pause, 20 s zero-activity stall watchdog (`StallGuardedInputStream`) that moves stalled chapters to the end of the queue while allowing slow-but-progressing transfers, error-class specific persistent backoff (`source-cooldown.json`), structured error code/message on queue rows, `Retry-After` on 503/cooldown responses, ±15% jitter, configurable `SUWAYOMI_MOD_MAX_QUEUE` backpressure, enqueue dedupe by manga + chapter number/name + scanlator, dedupe mutation/REST.
- **Manual per-source pause (item 16):** persisted `<dataRoot>/mod-state/source-pause.json` (1–30 days, early resume, auto-expiry); paused chapters move to internal Pending state hidden from old-client queue/summary responses and preserved in order; GraphQL pause/resume mutations; REST `/api/v1/mod/sources`, `/pause`, `/resume`; `downloadQueueSummary` pending/paused/parked fields; throttle/retry scripts and widget/Distribution expose paused/parked/pending state; `retryDownloadChapter` manual retry clears source park/pause.
- **Per-source pacing/tests + parked summary (items 1–3/7a):** `SourcePacing` encapsulates per-source 5 s chapter / 60 s series-switch pauses; `SourceControlTest` covers pacing independence, shared gate concurrency, and pause file reload after restart; `downloadQueueSummary` now returns `parkedSources` (sourceId/name/status/kind/errorCode/message/until/untilMs) so clients can display blocked sources and avoid auto-enqueueing them.
- **Host toolkit:** `throttle_downloads.py` (source parks/paused/pending/stalled status), `retry_failed_downloads.py` (skips parked/paused sources), new `extras/archive-toolkit/retry_failed_downloads.py`; widget shows source status/pending/parked.
- **CI:** `mod-tests.yml` runs server mod unit tests on push; `nightly-prerelease.yml` publishes `nightly-YYYYMMDD-<sha>` pre-releases with the JAR when `master` changed since the last nightly; never updates Docker `:latest`. `build_push.yml` trimmed to Gradle-wrapper validation + `Build Jar` artifacts (removed upstream jlink/bundle/preview-release jobs and the unavailable macOS Intel runner target).

### Bug Fixes
- **Stuck Active Server / downloader spin:** series scheduling now checks queue order within the current series instead of against the first item of the whole source queue; prevents a `PauseDownloadException` retry loop when another series is earlier in the queue (which left a chapter toggling as DOWNLOADING in Active Server and burning CPU). Added `SourceControlTest` regression test; also added a short pause backoff on repeated non-paused pause exceptions.
- **Parked sources consuming parallel download slots:** parked/cooling and manually paused sources are now excluded from `availableDownloads` and from the `maxSourcesInParallel` slot budget; a parked downloader stops instead of sleeping in its slot and is rescheduled by a 5 s refresh ticker when its cooldown expires. Added `selectSourcesToStart` regression test so up to 4 non-parked sources can download concurrently.
- **Active Server blank between chapters:** the selected chapter is now marked `DOWNLOADING` (with a client update) before the 5 s/60 s per-source pacing delay, so Active Server keeps showing the current chapter instead of flickering empty while the downloader waits between chapters; pause/cancel during the delay is handled by the existing catch logic.
- **Duplicate-identity enqueue 30 s timeout:** `enqueueChapterDownloads`/`enqueueChapterDownload` no longer wait for a queue update after enqueue; they return `DownloadStatus(DownloadManager.getStatus())` immediately after synchronous enqueue, so duplicate-identity/cap-skipped chapter IDs no longer cause `TimeoutCancellationException`. Added `DownloadMutationTest` regression coverage for duplicate single/batch enqueue.
- **Test harness / CI filter:** `ModControllerTest` now provides the `App()`/`Application` Koin binding so full-suite `DownloadManager` initialization succeeds, and the `Mod Unit Tests` workflow filter was corrected to the real `suwayomi.tachidesk.global.ModControllerTest` package. `ChapterTest` page-list mock now stubs `Source.id` required by the shared source gate.

## Server Mod 3.1 - `v1.0.0-mod.3.1` - 2026-12-30

### Bug Fixes
- **Upstream rate-limit fail-fast**: `SourceRateLimit` records per-source cooldown on HTTP 403/429/521-524, rejects page/page-list requests with 503 immediately while cooling down, and writes `source-cooldown.json` for the host throttle. `Downloader` parks the source during cooldown and no longer burns retries while rate limited.
- **Archive negative cache**: `ArchiveBridge` caches 404 not-archived results for 5 minutes per chapter, avoiding thousands of repeated restore misses/source fallbacks.
- **Large-queue pacing / disk safety**: host `throttle_downloads.py` adds disk hysteresis (`stop <=500 MB free`, restart only `>=1536 MB free` and `<=5.5 GiB used`), pauses during source cooldown, and periodically evicts restored-only cache copies when free space is tight. `archive_downloads.py` skips only actively queued/downloading chapters and lets restored cache copies archive/purge after the restore keep window even if still queued.
- Server mod version `1.0.0-mod.3.1`; tests `SourceRateLimitTest` + `ModControllerTest` pass.

## Server Mod 3 - `v1.0.0-mod.3.0` - 2026-12-29

### New Features
- **Transfer route classification**: page events, active transfers, and counters now expose `local`, `archive_restored`, and `source_online` routes (`localPages`, `archiveRestoredPages`, `sourceOnlinePages`, plus `route` on active/recent rows). Archive restores mark the chapter so local page serving reports `archive_restored`.
- **Archive restore-cache metrics**: the optional archive service writes restore/eviction totals and free bytes to `SUWAYOMI_ARCHIVE_METRICS`; `/api/v1/mod/distribution` exposes them as `archiveCache` and the WebUI Distribution page shows cache evictions/evicted bytes/free space.
- **Server state hardening**: per-user state files under `mod-state/user-<id>.json` with one-way migration from legacy `mod-state.json` and atomic writes; per-device sync rate limit (30/60s) returning HTTP 429 with `Retry-After: 60`; keep-rule **revision** (Lamport-style) merged ahead of timestamps so clock skew cannot flip rule order (including `off` tombstones). New capabilities: `keepRuleRevisions`, `routeClassification`, `archiveMetrics`, `deviceRename`.
- **Device rename + last error**: `POST /api/v1/mod/devices/{deviceId}/rename` updates a device name/revision; sync payloads may include `lastError`, returned to clients and shown on device cards.
- **Standalone distribution page refresh**: `?view=html` now renders devices, active transfers, route labels, archive cache metrics, and the 10-column recent activity table (same data as the in-WebUI overlay). Optional toolkit docs explain installing the WebUI widget/menu link and configuring metrics.

### Tests
- `ModControllerTest` 12/12 passed (per-user migration, rate limit/Retry-After, revision/tombstone clock-skew, rename, route counters).
- `extras/archive-toolkit/test_restore_headroom.py` 3/3 passed on `nc-new` (headroom eviction + metrics counters).

## Server Mod 2.1 — `v1.0.0-mod.2.1` — 2026-12-29

### Bug Fixes
- **Distribution UI integration**: fixed the Suwayomi WebUI widget link (correct MUI label/icon, no broken badge clone) and replaced the standalone signed-in page with an in-WebUI **Distribution** page using the WebUI's existing auth session automatically (no second sign-in).
- **Active transfer + device telemetry**: page transfers are now tracked while in flight (`active`) with device headers, completed/errored events include browser/client fallback labels when no Tsumiru device header is present, archive restores are labelled as server-queue activity, and `/api/v1/mod/distribution` includes the user's device sync state (`devices`) and active transfers for the WebUI page.
- Distribution page shows cards (active transfers, devices online, pages/bytes, errors, archive restores/misses), per-device online/queued/downloading/current progress/storage, active transfers table, and recent sends/archive activity table.
- Widget/toolkit copy updated in `extras/archive-toolkit/throttle-widget.js`.

## Server Mod 2 — `v1.0.0-mod.2` — 2026-12-29

### New Features
- **Compatibility handshake**: `/api/v1/mod` device responses now include a `serverMod` block (`version`, `serverVersion`, `apiVersion: 2`, `capabilities`: devices, reports, storage, keepRules, heartbeat, deltaSync, deviceProgress, distribution). Clients can display compatibility and gate features; old clients ignore the extra fields.
- **Progress heartbeat & delta sync**: device sync accepts optional `clientVersion`, `stateHash`, `queuedChapterIds`, `downloadingChapterIds`, `currentChapterId/Name/Progress`; nullable downloaded/failed lists allow lightweight heartbeat-only syncs while preserving previous lists (new clients only omit lists after the server advertises `deltaSync`). Device state adds `revision`, `online`, client version and progress; user state adds `revision`. `DELETE /api/v1/mod/devices/{deviceId}` removes stale device records.
- **Distribution activity telemetry + page**: outbound page serving (`MangaController.pageRetrieve`) and archive restore attempts (`ArchiveBridge`) are recorded in a bounded ring buffer/counters; `GET /api/v1/mod/distribution` returns JSON and `?view=html` renders an auto-refreshing **Suwayomi Mod Distribution** page (per-device attribution via `X-Tsumiru-Device-Id` / `X-Tsumiru-Device-Name` headers, bytes, duration, errors, archive restore outcomes).
- **Optional archive toolkit carry-over** (`extras/archive-toolkit/`): sanitized archive service/common/download/restore/verify scripts, throttle + Downloads WebUI widget, and a standard-library headroom regression test. Includes restore-cache headroom eviction (`ensure_restore_headroom`: evict oldest restored-only cache copies to keep a 512 MiB reserve, 503 on insufficient space) so distribution is not blocked by a full downloads volume; fresh/downloading files are never evicted.
- `ModControllerTest` expanded for compatibility block, heartbeat/delta payloads, old-client full lists, and distribution activity.

### Compatibility
| Server mod | Client mod | Behavior |
| --- | --- | --- |
| 2 (API 2) | 3.0 (API 2) | Full: compatibility block, heartbeat/delta, progress, distribution attribution |
| 2 (API 2) | 2.1/2.2 | Full legacy device/keep-rule sync (full lists) |
| 1.1 | 3.0 | Devices/keep-rule sync via legacy `mergedKeepRules`; delta/heartbeat disabled safely |
| 1.0 / stock | 3.0 | Devices-only legacy or quiet unavailable; app stays usable |

## Server Mod 1.1 — `v1.0.0-mod.1.1` — 2026-12-29

### Bug Fixes
- **Cross-device keep-rule sync**: device sync accepts optional `keepRules` (`mangaId`, `rule`, `keepUnreadCount`, `updatedAt`) and returns `mergedKeepRules` (newest edit per series wins, with `off` tombstones). Older clients that omit the field keep their previous rules, and storage reports do not erase them.

## Server Mod 1 — `v1.0.0-mod.1` — 2026-12-28 (based on upstream `c10e0a66` / preview v2.4.2539)

Docker image: `ghcr.io/skelomorph/suwayomi-server:v1.0.0-mod.1` and `:latest`.

### New Features
- **Mod REST API** (`/api/v1/mod`):
  - `POST /api/v1/mod/report` — store client failure reports and optionally trigger a server-side retry by re-enqueueing the chapter via `DownloadManager`.
  - `POST /api/v1/mod/devices/{deviceId}/sync` — per-device downloaded/failed chapter IDs + storage fields; returns merged chapter IDs for cross-device download sync.
  - `POST /api/v1/mod/devices/{deviceId}/storage` — per-device storage usage report.
  - `GET /api/v1/mod/devices` — list known devices and merged chapter state for the authenticated user.
- Per-user state persisted in `mod-state.json` under the server data root; existing authentication modes reused.
- **Queue-visible download state**: `DownloadManager.isChapterPending` + `ChapterType.isDownloaded` report queued/downloading chapters as available to clients.
- **Queue-friendly source errors**: chapter page fetch failures return HTTP 503 instead of 424 (`JavalinSetup.sourceFailed`), keeping client chapters queued/resumable.
- **Comix UTF-8 WebView fix** (upstream PR #2623): `loadDataWithBaseURL` pages are UTF-8 with a BOM (`KcefHelper.utf8Document` / `KcefWebViewProvider`).
- **Optional archive-first restore hook**: `archive/ArchiveBridge.kt` + `ChapterForDownload.asDownloadReady()` restore missing CBZs from an external archive service (`SUWAYOMI_ARCHIVE_URL` / `SUWAYOMI_ARCHIVE_TOKEN`) before hitting the online source; disabled when unset.
- **Docker install toolkit**: multi-stage `Dockerfile` pinned to the matching official image, `docker-compose.yml` (data volume, seeded default config, FlareSolverr service, pinned network, optional archive env), default `config/server.conf`, self-seeding entrypoint, `.env.example`, and `scripts/install.sh` / `scripts/update.sh`. (GHCR image: `ghcr.io/skelomorph/suwayomi-server`).
- **Upgrade path**: `UPGRADING.md` documents same-fork updates, backup/rollback via `update.sh`, and upstream rebase + base-image digest updates.

### Behavior / API notes
- `POST /api/v1/mod/report` returns `retryScheduled=true` only when `DownloadManager.enqueue` actually queued the chapter.
- Device state is capped at 50 devices per user (oldest by `updatedAt` trimmed) and chapter ID lists/input strings are bounded.
- All state updates are performed under a single lock to avoid lost writes.
- Default config sets headless-friendly values (`systemTrayEnabled=false`, `initialOpenInBrowserEnabled=false`, `downloadAsCbz=true`); set `server.authMode` before public exposure.

### Install / Upgrade Notes
- Quick start: `git clone https://github.com/Skelomorph/Suwayomi-Server.git && cd Suwayomi-Server && ./scripts/install.sh` (or `docker compose up -d --build`).
- Update: `git pull --ff-only && ./scripts/update.sh` (backs up config/data metadata, tags previous image for rollback, rebuilds, and waits for WebUI 200).
- Existing Suwayomi data directories are compatible; the mod adds `mod-state.json`.
- No personal data, credentials, or user-specific URLs belong in this repository.
