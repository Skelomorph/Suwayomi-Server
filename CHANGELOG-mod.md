# Suwayomi Server Mod Changelog

Unofficial community mod of [Suwayomi-Server](https://github.com/Suwayomi/Suwayomi-Server).
Pairs with **Tsumiru Mod**: https://github.com/Skelomorph/Suwayomi-Tsumiru

## Server Mod 3.3 - `v1.0.0-mod.3.3` - 2027-01-01

- [Release] Backlog review: no open in-scope items; HomeLab backlog item #23 (self-hosted runner / GitHub Actions hardening) remains deferred/on hold, and completed items are archived.
- [Feature] Archive rows and series indexing: the archive mirror index now carries archived series ids (`mangaIds`) and chapter-to-series mapping (`chapterManga`) in addition to chapter ids; `/api/v1/mod/archive/status` and `/api/v1/mod/archive/chapters` expose `indexedSeries`/`mangaIds`, and the health endpoint reports indexed series count.
- [Feature] Archived chapters are treated as downloaded on the server: chapter user/legacy downloaded state, manga and library download counts, chapter download conditions/filters, REST chapter `downloaded`, and download queue checks all include archived chapters. Reading or device-downloading an archived chapter restores it from the archive on demand, and queued requests for archived chapters no longer re-fetch from online sources.
- [Feature] Server-controlled limits in the admin **Server controls** panel on the Distribution page (and server settings): administrators can cap the server download queue (default unlimited), parallel sources, active series and chapters per device, pending chapters per series, and the device queue size. Limits are enforced by the server; clients cannot override them.
- [Feature] Admin-only Server controls endpoint updates queue, source, and client limits without restarting the server.
- [Feature] Force resync for an account: an administrator can trigger a full resync from the Distribution page. All devices linked to that account reapply keep rules, send full device state, and rebuild download requests on their next sync.
- [Improvement] Active server download rows keep page counts current so clients can show both page progress and percentage.
- [Change] Default parallel source downloads increased to 10, while keeping one chapter per series per source, one image at a time, and existing source pauses to avoid rate limits. Editable from the admin Server controls panel.
- [Bug] Fast sources could download several pages per second and trigger rate limits or bans; online source pages are now spaced at least 400 ms apart per source (about 2.5 pages/sec max), still one image at a time. Archive-restored and local pages are unaffected.
- [Change] Blocked, rate-limited, and timed-out sources now all retry on the same schedule: 5 minutes, 15 minutes, 30 minutes, 1 hour, 4 hours, then 12 hours (cap). Upstream Retry-After hints no longer override the schedule.
- [Feature] Native **Blocked sources troubleshooting** on the server admin Distribution page: parked sources show failure count, next retry, failing chapter, stage, exception, root cause and top stack frames, with **Clear park & retry** and **Skip failing chapter & retry** actions (`POST /api/v1/mod/sources/{sourceId}/retry` and `/skip`); the `/api/v1/mod/sources` JSON carries the same diagnostics for clients.
- [Bug] A corrupt or truncated local chapter archive is now classified as a per-chapter error (`Local chapter archive is corrupt or truncated`) instead of parking the whole source as a 5xx outage.
- [Change] The old hidden environment-only queue limit was replaced by the WebUI setting, defaulting to unlimited.
- [Feature] Archive fast path: archived chapters are sent directly to devices without waiting in the source download queue, and restored copies are cleaned up after device confirmation.
- [Improvement] Archive outages wait instead of falling back to online sources, with status visible to clients and monitoring.
- [Bug] Duplicate downloads and queue ordering issues fixed.
- [Bug] Parked or rate-limited sources no longer occupy download slots.
- [Bug] Progress no longer flickers between chapters.
- [Bug] Queue summary refresh and paused-source state reporting fixed.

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
