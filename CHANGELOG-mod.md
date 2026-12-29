# Suwayomi Server Mod Changelog

Unofficial community mod of [Suwayomi-Server](https://github.com/Suwayomi/Suwayomi-Server).
Pairs with **Tsumiru Mod**: https://github.com/Skelomorph/Suwayomi-Tsumiru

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
