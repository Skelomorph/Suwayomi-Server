# Suwayomi Server Mod Changelog

Unofficial community mod of [Suwayomi-Server](https://github.com/Suwayomi/Suwayomi-Server).
Pairs with **Tsumiru Mod**: https://github.com/Skelomorph/Suwayomi-Tsumiru

## Server Mod 3.3 - `v1.0.0-mod.3.3` - 2027-01-01

### New Features
- **Archive index v2 and server-side archive downloads**: the archive index now includes series ids and a chapter-to-series mapping; `/api/v1/mod/archive/status` and `/archive/chapters` expose indexed chapters and series. Archived chapters count as downloaded on the server (chapter state, manga/library counts, chapter filters, REST `downloaded`, queue checks); reading or device pulls restore from the archive on demand without online source fetches.
- **Server controls and force resync**: admin **Server controls** (and endpoint) update the download queue cap, parallel sources, device series/chapter limits, pending per series and device queue size without restart; admins can trigger a full device resync so devices reapply keep rules and rebuild download requests.
- **Blocked sources troubleshooting**: the Distribution page and `/api/v1/mod/sources` show failing chapter, stage, exception, root cause and stack frames with **Clear park & retry** and **Skip failing chapter & retry** actions.
- **Archive fast path**: archived chapters go straight to devices without the source queue, with lazy page restore, device-confirmed cleanup (`/api/v1/mod/archive/confirm`) and `/archive/chapters`.

### Changes
- Default parallel source downloads raised to 10; online source pages are spaced at least 400 ms apart (about 2.5 pages/sec max per source); archive-restored and local pages are unaffected.
- Unified retry schedule for blocked, rate-limited and timed-out sources: 5m → 15m → 30m → 1h → 4h → 12h cap; `Retry-After` no longer overrides it.
- Automatic library updates now default to every 4 hours (minimum 1 hour).
- Old environment-only queue limit replaced by the WebUI setting (default unlimited).

### Improvements
- Active server download rows keep page counts current for page progress and percentage.
- Archive outages wait with visible status instead of falling back to online sources.
- Parked and rate-limited sources no longer occupy download slots; progress no longer flickers between chapters; duplicate downloads, queue ordering, paused-source and queue-summary reporting fixed.

### Bug Fixes
- Fixed fast-source page bursts with per-source 400 ms page spacing.
- Corrupt or truncated local CBZ files are now a per-chapter error (`Local chapter archive is corrupt or truncated`) instead of parking the whole source as a 5xx outage.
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
