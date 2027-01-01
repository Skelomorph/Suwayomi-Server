# Suwayomi Server Mod Changelog

Unofficial community mod of [Suwayomi-Server](https://github.com/Suwayomi/Suwayomi-Server).
Pairs with **Tsumiru Mod**: https://github.com/Skelomorph/Suwayomi-Tsumiru

## Server Mod 3.3 - `v1.0.0-mod.3.3` - 2027-01-01

Backlog review: all completed items are archived; #23 (self-hosted runner / GitHub Actions hardening) remains deferred/on hold by user per `HomeLab/docs/suwayomi-backlog.md`. No open in-scope backlog items.

### New Features
- **Archive index v2**: the mirror index carries archived series ids (`mangaIds`) and a chapter-to-series mapping (`chapterManga`) alongside chapter ids; `/api/v1/mod/archive/status` and `/api/v1/mod/archive/chapters` expose `indexedSeries`/`mangaIds`, and the archive health endpoint reports indexed series count.
- **Archived chapters count as downloads on the server**: chapter user/legacy downloaded state, manga and library download counts, chapter download conditions/filters, REST chapter `downloaded`, and download queue checks include archived chapters; reading or device-downloading an archived chapter restores the CBZ on demand, and queued requests for archived chapters no longer re-fetch from online sources.
- **Server controls**: the admin **Server controls** panel/settings and admin endpoint update the server download queue cap (default unlimited), parallel sources, active series and chapters per device, pending chapters per series, and device queue size without restarting; limits are enforced by the server and clients cannot override them.
- **Force resync**: an administrator can trigger a full resync from the Distribution page (or `POST /api/v1/mod/resync`); all devices on the account reapply keep rules, send full device state, and rebuild download requests on their next sync.
- **Native Blocked sources troubleshooting**: the admin Distribution page shows failure count, next retry, failing chapter, stage, exception, root cause and top stack frames for parked sources, with **Clear park & retry** and **Skip failing chapter & retry** (`POST /api/v1/mod/sources/{sourceId}/retry` and `/skip`); `/api/v1/mod/sources` JSON carries the same diagnostics for clients.
- **Archive fast path**: archived chapters go directly to devices without waiting in the source download queue; lazy page restore serves pages on demand; restored copies are cleaned up after device confirmation via `POST /api/v1/mod/archive/confirm`; `/api/v1/mod/archive/chapters` exposes archived ids.

### Improvements
- **Active server download rows** keep page counts current so clients can show page progress and percentage.
- **Archive outage resilience**: local index/status mirrors make archive outages wait instead of falling back to online sources, with status visible to clients and monitoring.
- **Queue-friendly behavior**: archived/queued requests avoid unnecessary online fetches, parked/rate-limited sources no longer occupy download slots, and queue summary refresh and paused-source state reporting are fixed.

### Changes
- **Default parallel source downloads raised to 10**, while keeping one chapter per series per source, one image at a time, and existing source pauses to avoid rate limits; editable in the admin Server controls panel.
- **Unified source retry schedule**: blocked, rate-limited, and timed-out sources all retry after 5 minutes, 15 minutes, 30 minutes, 1 hour, 4 hours, then 12 hours (cap); upstream `Retry-After` hints no longer override the schedule.
- **Automatic library update interval** now defaults to 4 hours (minimum 1 hour).
- The old hidden environment-only queue limit was replaced by the WebUI setting, defaulting to unlimited.

### Bug Fixes
- **Fast sources / page burst protection**: fast sources could download several pages per second and trigger rate limits or bans; online source pages are now spaced at least 400 ms apart per source (about 2.5 pages/sec max), still one image at a time; archive-restored and local pages are unaffected.
- **Corrupt local chapter archives**: a corrupt or truncated local chapter archive is now a per-chapter error (`Local chapter archive is corrupt or truncated`) instead of parking the whole source as a 5xx outage.
- **Duplicate downloads and queue ordering** fixed; progress no longer flickers between chapters; paused-source/parked state reporting fixed.
- Version bumped to `1.0.0-mod.3.3`.
## Server Mod 3.2 - `v1.0.0-mod.3.2` - 2026-12-31

- [Feature] Lightweight download queue summary for fast Active Server refresh.
- [Feature] Per-source pacing and stall protection: one series at a time per source, short pause between chapters, longer pause when switching series, and stalled downloads moved back in the queue.
- [Feature] Blocked or rate-limited sources are parked with clear reasons and do not block healthy sources.
- [Feature] Manual source pause/resume with selectable duration and automatic expiry.
- [Improvement] Queue summary data is exposed for dashboards and clients.
- [Bug] Downloads no longer get stuck when queue order does not match the active series.
- [Bug] Parked or paused sources no longer take parallel download slots.
- [Bug] Active Server no longer briefly appears empty between chapters.
- [Bug] Bulk queue requests no longer time out when duplicates or already-queued chapters are included.

## Server Mod 3.1 - `v1.0.0-mod.3.1` - 2026-12-30

- [Bug] Rate-limited sources now cool down immediately instead of burning retries.
- [Bug] Archive misses are cached briefly to avoid repeated checks and source fallbacks.
- [Improvement] Improved large-queue disk safety and archive restore pacing.

## Server Mod 3 - `v1.0.0-mod.3.0` - 2026-12-29

- [Feature] Transfer source breakdown distinguishes local files, archive restores, and online source pages.
- [Feature] Archive cache usage and cleanup are visible on the Distribution page.
- [Feature] Better device sync: keep-rule edits merge correctly across clock differences, stale device records are cleaned up, and device sync is protected against excessive polling.
- [Feature] Device rename and last-error display in device state.
- [Improvement] Refreshed standalone Distribution page with devices, active transfers, source status, and recent activity.

## Server Mod 2.1 - `v1.0.0-mod.2.1` - 2026-12-29

- [Bug] Distribution page now uses the existing WebUI session without a second sign-in.
- [Improvement] Improved activity attribution when device headers are missing.
- [Improvement] Expanded Distribution cards and tables for devices, transfers, storage, and archive activity.

## Server Mod 2 - `v1.0.0-mod.2` - 2026-12-29

- [Feature] Compatibility information lets clients detect supported features and remain compatible with older servers.
- [Feature] Lighter device sync: progress, current chapter, storage, and queued/downloading state are reported; unchanged devices can send lightweight updates.
- [Feature] Distribution activity page showing devices, active transfers, source status, archive activity, and recent sends.
- [Improvement] Archive restore headroom management keeps a full downloads volume from blocking normal serving.
- [Compatibility] Full feature set with Client Mod 3.0; legacy sync with 2.x; basic sync/keep rules with 1.1; stock clients remain usable.

## Server Mod 1.1 - `v1.0.0-mod.1.1` - 2026-12-29

- [Bug] Keep rules now sync between devices with the newest edit winning and removed rules respected.
- [Bug] Older clients that do not send keep rules no longer erase existing rules.

## Server Mod 1 - `v1.0.0-mod.1` - 2026-12-28

- [Feature] Server mod integration for device download state, storage reporting, cross-device chapter state, and shared keep rules.
- [Feature] Queue-friendly downloads: chapters waiting on the server or temporary source failures remain queued and resumable.
- [Feature] Archive-first restore option can restore missing chapters from an optional local archive before using online sources.
- [Feature] Docker install and update toolkit with persistent data, configuration seed, and rollback notes.
- [Note] Existing Suwayomi data directories remain compatible.
- [Note] No personal data or credentials belong in the repository.
