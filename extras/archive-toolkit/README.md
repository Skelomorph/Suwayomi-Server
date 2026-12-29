# Optional Archive Toolkit (homelab carry-over)

Sanitized, optional host-side tools carried over from the homelab deployment so the
public server fork keeps the same robustness fixes. **Do not commit secrets** (`archive.key`,
`archive.token`, `archive.env`, `purge.env`, credentials) to this repository or to shared storage.

## Included

- `archive_common.py`, `archive_service.py`, `archive_downloads.py`, `archive_restore.py`,
  `verify_archive.py` — opaque encrypted archive service/restore path used by the server jar's
  optional `SUWAYOMI_ARCHIVE_URL` / `SUWAYOMI_ARCHIVE_TOKEN` hook.
- **Restore-cache headroom eviction** (`archive_common.ensure_restore_headroom` +
  `archive_service.py`): before writing a restored chapter, evicts the oldest already-archived
  restored-only copies (only files matching `archive-restored.json` timestamps; fresh/downloading
  files are untouched) until the new chapter plus `SUWAYOMI_RESTORE_MIN_FREE_MB` (default 512)
  fits. Returns HTTP 503 instead of 500 when space still cannot be made. This prevents a device
  syncing a large keep list from filling the downloads volume and blocking distribution while the
  server downloader is paused by a disk guard.
- `throttle_downloads.py` — optional downloader throttle/disk guard and WebUI status writer.
- `reconcile_webui_widget.py` + `throttle-widget.js` — optional "Downloads & archive" WebUI widget
  (polls `/throttle-status.json`).
- `test_restore_headroom.py` — standard-library unittest regression for headroom eviction.

## Configuration (environment variables)

| Variable | Default in public copy | Purpose |
| --- | --- | --- |
| `SUWAYOMI_API` | `http://127.0.0.1:4567` | Suwayomi API base |
| `SUWAYOMI_DOWNLOADS` | `/opt/suwayomi/data/downloads/mangas` | Downloads/mangas directory |
| `SUWAYOMI_ARCHIVE_ROOT` | `/var/lib/suwayomi-archive` | Opaque encrypted archive packs root |
| `SUWAYOMI_ARCHIVE_KEY` | `/opt/suwayomi/archive.key` | Base64 32-byte AES key (host-only secret) |
| `SUWAYOMI_ARCHIVE_INDEX` | `/opt/suwayomi/archive-index.json` | Archive index (host-only) |
| `SUWAYOMI_ARCHIVE_RESTORED` | `/opt/suwayomi/archive-restored.json` | Restored-cache metadata |
| `SUWAYOMI_ARCHIVE_STATE_LOCK` | `/opt/suwayomi/archive-state.lock` | Shared state lock |
| `SUWAYOMI_ENV` | `/opt/suwayomi/purge.env` | Optional credentials file for throttle/archive scripts |

Run the regression test with:

```bash
cd extras/archive-toolkit
python3 -m unittest test_restore_headroom.py -v
```

## Intentionally homelab-specific (not included)

Backup/log-encryption jobs, `suwayomi_guard.py`, host cron/systemd wiring, and any service
tokens/keys/paths are deployment-specific; configure them outside the repository as documented in
your deployment runbook. The server jar itself contains the generic hooks (`ArchiveBridge`,
queue-visible downloads, 503 page-error mapping, UTF-8 fix, `/api/v1/mod`). The homelab deployment
notes live in the private HomeLab working copy, not here.
