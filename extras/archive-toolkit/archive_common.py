#!/usr/bin/env python3
"""Shared helpers for Suwayomi opaque encrypted archive packs.

Layout on Y: /mnt/medserver/Ventoy/Software Configs/AI/Suwayomi-Archive:
  <source-hash>/p0001.dat, p0002.dat, ...   (opaque HMAC-derived dir, <=512 MiB packs)

Each pack is a sequence of independent records:
  [4-byte big-endian payload_len][12-byte nonce][AES-256-GCM ciphertext+tag]
Plaintext of each record: [4-byte header_len][JSON header][CBZ bytes].
No source/manga/chapter names or filenames are ever written in plaintext on Y:.

Index (chapter -> pack/offset/length/metadata) and restored-state live only on nc-new
root-only; an index can be rebuilt by scanning packs with the key (see archive_restore.py
--rebuild-index).
"""
import base64
import fcntl
import hashlib
import hmac
import json
import os
import stat
import struct
import time
from contextlib import contextmanager
from datetime import datetime, timedelta

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

API = os.environ.get("SUWAYOMI_API", "http://192.168.0.15:4567")
DOWNLOADS = os.environ.get("SUWAYOMI_DOWNLOADS", "/opt/suwayomi/data/downloads/mangas")
ENVFILE = os.environ.get("SUWAYOMI_ENV", "/opt/suwayomi/purge.env")
ARCHIVE_ROOT = os.environ.get(
    "SUWAYOMI_ARCHIVE_ROOT",
    "/mnt/medserver/Ventoy/Software Configs/AI/Suwayomi-Archive",
)
KEY_FILE = os.environ.get("SUWAYOMI_ARCHIVE_KEY", "/opt/suwayomi/archive.key")
INDEX_FILE = os.environ.get("SUWAYOMI_ARCHIVE_INDEX", "/opt/suwayomi/archive-index.json")
RESTORED_FILE = os.environ.get("SUWAYOMI_ARCHIVE_RESTORED", "/opt/suwayomi/archive-restored.json")
METRICS_FILE = os.environ.get("SUWAYOMI_ARCHIVE_METRICS", "/opt/suwayomi/data/archive-metrics.json")
STATS_FILE = os.environ.get("SUWAYOMI_ARCHIVE_STATS", "/opt/suwayomi/archive-stats.json")
STATE_LOCK = os.environ.get("SUWAYOMI_ARCHIVE_STATE_LOCK", "/opt/suwayomi/archive-state.lock")
PACK_MAX_BYTES = int(os.environ.get("SUWAYOMI_ARCHIVE_PACK_MAX", str(512 * 1024 * 1024)))
SUPPORTED_INDEX_VERSION = 2
RESET_HOUR = int(os.environ.get("SUWAYOMI_RESET_HOUR", "22"))
STATS_KEYS = ("archived_added", "purged", "unarchived", "repurged", "downloaded")


def log(msg):
    print(time.strftime("%Y-%m-%d %H:%M:%S"), msg, flush=True)


def load_key(path=None):
    path = path or KEY_FILE
    with open(path, "r", encoding="utf-8") as f:
        raw = f.read().strip()
    key = base64.b64decode(raw)
    if len(key) != 32:
        raise RuntimeError("archive key must be 32 bytes base64")
    return key


def load_env():
    user = os.environ.get("SUWAYOMI_USER", "")
    pw = os.environ.get("SUWAYOMI_PASS", "")
    if (not user or not pw) and os.path.exists(ENVFILE):
        with open(ENVFILE, "r", encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if line.startswith("SUWAYOMI_USER="):
                    user = line.split("=", 1)[1].strip().strip('"').strip("'")
                elif line.startswith("SUWAYOMI_PASS="):
                    pw = line.split("=", 1)[1].strip().strip('"').strip("'")
    if not user or not pw:
        raise RuntimeError("Missing Suwayomi credentials (SUWAYOMI_USER/SUWAYOMI_PASS)")
    return user, pw


def load_json(path, default):
    for _ in range(3):
        try:
            with open(path, "r", encoding="utf-8") as f:
                return json.load(f)
        except FileNotFoundError:
            return default
        except (OSError, ValueError):
            time.sleep(0.05)
    return default


def save_json_atomic(path, obj, mode=0o600):
    tmp = "%s.tmp.%d" % (path, os.getpid())
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(obj, f, indent=2, sort_keys=True)
        f.write("\n")
    os.chmod(tmp, mode)
    os.replace(tmp, path)


@contextmanager
def state_lock():
    with open(STATE_LOCK, "a+") as f:
        fcntl.flock(f, fcntl.LOCK_EX)
        try:
            yield
        finally:
            fcntl.flock(f, fcntl.LOCK_UN)


def update_restored(mutator):
    with state_lock():
        restored = load_json(RESTORED_FILE, {})
        mutator(restored)
        save_json_atomic(RESTORED_FILE, restored)
        return restored


def update_archive_metrics(mutator):
    """Atomically update host-side archive cache metrics exposed by the server distribution view."""
    with state_lock():
        metrics = load_json(METRICS_FILE, {})
        if not isinstance(metrics, dict):
            metrics = {}
        for key in ("evictionsTotal", "evictedChaptersTotal", "evictedBytesTotal", "restoresTotal"):
            metrics[key] = int(metrics.get(key, 0) or 0)
        mutator(metrics)
        metrics["updatedAt"] = int(time.time())
        save_json_atomic(METRICS_FILE, metrics, mode=0o644)
        return metrics


def ensure_download_dirs(dest, uid=1000, gid=1000):
    """Create restored-file parent dirs owned by the Suwayomi user (uid 1000).

    The archive service runs as root while the Suwayomi container runs as uid 1000;
    root-owned 0755 dirs under DOWNLOADS make Suwayomi's File.mkdirs()/createNewFile()
    fail with 'No such file or directory' / 'Permission denied' for new chapters.
    """
    parent = os.path.dirname(dest)
    os.makedirs(parent, exist_ok=True)
    base = os.path.abspath(DOWNLOADS)
    cur = os.path.abspath(parent)
    while cur != base and cur.startswith(base + os.sep):
        try:
            st = os.stat(cur)
            if st.st_uid != uid or st.st_gid != gid:
                os.chown(cur, uid, gid)
        except OSError:
            pass
        cur = os.path.dirname(cur)


def _free_bytes(path):
    """Free bytes on the filesystem containing path (walks up to an existing parent)."""
    probe = os.path.abspath(path)
    while not os.path.exists(probe):
        parent = os.path.dirname(probe)
        if parent == probe:
            break
        probe = parent
    st = os.statvfs(probe)
    return st.f_bavail * st.f_frsize


def ensure_restore_headroom(
    dest,
    needed_bytes,
    min_free_bytes=None,
    exclude_rel=None,
):
    """Evict oldest restored-only cache copies until dest has room for a restore.

    Restored copies are already safely archived and are only a local cache; deleting
    them prevents a device pulling a large keep list from filling the volume and
    blocking further restores/distribution while the downloader is paused. Only files
    matching the restored-state timestamp are evicted; fresh downloads are never touched.
    Returns free bytes on the downloads filesystem after eviction.
    """
    needed = max(0, int(needed_bytes or 0))
    if min_free_bytes is None:
        min_free_bytes = int(os.environ.get("SUWAYOMI_RESTORE_MIN_FREE_MB", "512")) * 1024 * 1024
    reserve = max(0, int(min_free_bytes))
    if _free_bytes(dest) >= needed + reserve:
        return _free_bytes(dest)

    restored = load_json(RESTORED_FILE, {})
    candidates = sorted(
        (
            (float(meta.get("restored_at", 0) or 0), rel, meta)
            for rel, meta in restored.items()
            if rel != exclude_rel
        ),
        key=lambda item: item[0],
    )
    removed = []
    freed = 0
    for restored_at, rel, meta in candidates:
        if _free_bytes(dest) >= needed + reserve:
            break
        if rel.startswith("/") or ".." in rel.split("/"):
            continue
        fp = os.path.join(DOWNLOADS, rel)
        try:
            if not os.path.isfile(fp):
                continue
            st = os.lstat(fp)
            if not stat.S_ISREG(st.st_mode) or st.st_size == 0:
                continue
            # Do not delete a newer local file that replaced the restored cache copy.
            if st.st_mtime > float(meta.get("restored_at", 0) or 0) + 5:
                continue
            os.remove(fp)
            removed.append(rel)
            freed += st.st_size
        except FileNotFoundError:
            # Archive cron may have purged it concurrently; just drop stale metadata.
            removed.append(rel)
        except OSError:
            continue

    if removed:
        drop = set(removed)

        def _drop(d):
            for rel in drop:
                d.pop(rel, None)

        update_restored(_drop)
        free_now = _free_bytes(dest)

        def _metrics(m):
            m["evictionsTotal"] = int(m.get("evictionsTotal", 0)) + 1
            m["evictedChaptersTotal"] = int(m.get("evictedChaptersTotal", 0)) + len(removed)
            m["evictedBytesTotal"] = int(m.get("evictedBytesTotal", 0)) + freed
            m["lastEvictionAt"] = int(time.time())
            m["lastEvictedCount"] = len(removed)
            m["lastEvictedBytes"] = freed
            m["freeBytes"] = free_now
            m["reserveBytes"] = reserve

        update_archive_metrics(_metrics)
        log(
            "restore cache evicted %d restored chapter(s) (%.1f MiB) for headroom; free=%.1f MiB"
            % (len(removed), freed / 1048576.0, free_now / 1048576.0)
        )
    return _free_bytes(dest)


def throttle_day_key(ts=None):
    """Key of the throttle day (resets at RESET_HOUR local, default 22:00) containing ts."""
    dt = datetime.fromtimestamp(time.time() if ts is None else ts).astimezone()
    boundary = dt.replace(hour=RESET_HOUR, minute=0, second=0, microsecond=0)
    if dt < boundary:
        boundary -= timedelta(days=1)
    return boundary.strftime("%Y-%m-%d")


def today_key():
    return throttle_day_key()


def load_stats():
    raw = load_json(STATS_FILE, {})
    if not isinstance(raw, dict):
        raw = {}
    counters = raw.get("counters") if isinstance(raw.get("counters"), dict) else {}
    daily = raw.get("daily") if isinstance(raw.get("daily"), dict) else {}
    stats = {"version": 1, "counters": {}, "daily": daily, "updated_at": raw.get("updated_at", 0)}
    for k in STATS_KEYS:
        stats["counters"][k] = int(counters.get(k, 0) or 0)
    return stats


def bump_stats(deltas, day=None):
    """Atomically add event counts to totals and a day's bucket in archive-stats.json."""
    clean = {k: int(v) for k, v in (deltas or {}).items() if k in STATS_KEYS and int(v or 0) != 0}
    if not clean:
        return None
    with state_lock():
        stats = load_stats()
        day = day or today_key()
        bucket = stats["daily"].setdefault(day, {})
        for k, v in clean.items():
            stats["counters"][k] = int(stats["counters"].get(k, 0)) + v
            bucket[k] = int(bucket.get(k, 0)) + v
        stats["updated_at"] = int(time.time())
        # keep ~10 years of daily buckets (supports 5y/10y cumulative history)
        for old_day in sorted(stats["daily"].keys())[:-3650]:
            stats["daily"].pop(old_day, None)
        save_json_atomic(STATS_FILE, stats)
        return stats


def source_hash(key, source_dir_name):
    return hmac.new(key, ("source:" + source_dir_name).encode("utf-8"), hashlib.sha256).hexdigest()[:16]


def pack_rel_path(source_hash_value, pack_name):
    return "%s/%s" % (source_hash_value, pack_name)


def sha256_file(path, bufsize=4 * 1024 * 1024):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            chunk = f.read(bufsize)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def build_record(key, header, file_bytes):
    header_bytes = json.dumps(header, separators=(",", ":"), ensure_ascii=False, sort_keys=True).encode("utf-8")
    plaintext = struct.pack(">I", len(header_bytes)) + header_bytes + file_bytes
    nonce = os.urandom(12)
    ct = AESGCM(key).encrypt(nonce, plaintext, None)
    payload = nonce + ct
    return struct.pack(">I", len(payload)) + payload


def parse_record_bytes(key, raw):
    if len(raw) < 4:
        raise ValueError("record too short")
    payload_len = struct.unpack(">I", raw[:4])[0]
    if payload_len != len(raw) - 4 or payload_len < 12 + 16:
        raise ValueError("record length mismatch")
    payload = raw[4:]
    nonce = payload[:12]
    ct = payload[12:]
    plaintext = AESGCM(key).decrypt(nonce, ct, None)
    if len(plaintext) < 4:
        raise ValueError("plain record too short")
    hlen = struct.unpack(">I", plaintext[:4])[0]
    if 4 + hlen > len(plaintext):
        raise ValueError("header length invalid")
    header = json.loads(plaintext[4:4 + hlen].decode("utf-8"))
    file_bytes = plaintext[4 + hlen:]
    return header, file_bytes


def read_record_from_pack(key, pack_abs, offset, length):
    with open(pack_abs, "rb") as f:
        f.seek(offset)
        raw = f.read(length)
    if len(raw) != length:
        raise ValueError("short read from pack %s @%d (wanted %d got %d)" % (pack_abs, offset, length, len(raw)))
    return parse_record_bytes(key, raw)


def choose_pack_path(key, source_dir_name, record_len, max_bytes=None):
    max_bytes = PACK_MAX_BYTES if max_bytes is None else max_bytes
    sh = source_hash(key, source_dir_name)
    sdir = os.path.join(ARCHIVE_ROOT, sh)
    os.makedirs(sdir, exist_ok=True)
    existing = sorted(fn for fn in os.listdir(sdir) if fn.startswith("p") and fn.endswith(".dat"))
    chosen = None
    if existing:
        last = existing[-1]
        last_path = os.path.join(sdir, last)
        try:
            if os.path.getsize(last_path) + record_len <= max_bytes:
                chosen = last
        except OSError:
            chosen = last
    if chosen is None:
        seq = 1
        if existing:
            try:
                seq = int(existing[-1][1:-4]) + 1
            except ValueError:
                seq = len(existing) + 1
        chosen = "p%04d.dat" % seq
    return pack_rel_path(sh, chosen), os.path.join(sdir, chosen)


def append_record_verified(pack_abs, record):
    os.makedirs(os.path.dirname(pack_abs), exist_ok=True)
    offset = os.path.getsize(pack_abs) if os.path.exists(pack_abs) else 0
    with open(pack_abs, "r+b" if os.path.exists(pack_abs) else "wb") as f:
        f.seek(offset)
        f.write(record)
        f.flush()
        os.fsync(f.fileno())
    # verify read-back of the committed record
    with open(pack_abs, "rb") as f:
        f.seek(offset)
        got = f.read(len(record))
    if got != record:
        try:
            with open(pack_abs, "r+b") as f:
                f.truncate(offset)
        except OSError:
            pass
        raise RuntimeError("read-back verification failed for pack %s @%d" % (pack_abs, offset))
    return offset, len(record)


def safe_name(orig):
    invalid_chars = set('"*/:<>?\\|')
    name = orig.strip(". ")
    if not name:
        return "(invalid)"
    out = []
    for c in name:
        o = ord(c)
        if o < 32 or o == 127 or c in invalid_chars:
            out.append("_")
        else:
            out.append(c)
    res = []
    used = 0
    for c in out:
        b = len(c.encode("utf-8"))
        if len(res) >= 240 or used + b > 240:
            break
        res.append(c)
        used += b
    return "".join(res)


def find_entry(index, chapter_id=None, manga_id=None, chapter_name=None, scanlator=None):
    entries = index.get("entries", {})
    if chapter_id:
        hits = [(rel, e) for rel, e in entries.items() if int(e.get("chapter_id", -1)) == int(chapter_id)]
        if hits:
            return max(hits, key=lambda kv: kv[1].get("archived_at", 0))
    if manga_id is not None and chapter_name is not None:
        hits = []
        for rel, e in entries.items():
            if int(e.get("manga_id", -1)) != int(manga_id):
                continue
            if e.get("chapter_name") != chapter_name:
                continue
            e_scan = e.get("scanlator")
            if scanlator is not None:
                if (e_scan or None) != (scanlator or None):
                    continue
            hits.append((rel, e))
        if hits:
            return max(hits, key=lambda kv: kv[1].get("archived_at", 0))
    return None
