#!/usr/bin/env python3
"""Suwayomi download throttle.

Policy (checked every run, cron every minute):
 - Fresh releases: chapters with chapter.uploadDate within the last --recent-days (14) are
   exempt from the daily backfill budget and are moved to the front of the server queue.
 - Backfill: --daily-limit is an OPTIONAL cap; default 0 = unlimited (no daily chapter cap since
   the archive keeps local storage low). If set >0, at most that many backfill chapters may be
   downloaded per throttle day (resets daily at --reset-hour, default 22:00 local time).
 - Local chapter cap: never keep more than --max-local-chapters (2000) local chapters
   (.cbz files) on the loop volume at once. When reached the downloader is stopped, so a
   new device syncing its Keep-Offline list cannot pull thousands of archived chapters
   down locally (0 = unlimited).
 - Disk guard: never let the downloads volume exceed --max-used-gb (6.5) GiB used or drop
   below --min-free-mb (500) MB free.
 - When a limit is hit (or queue empty) the downloader is stopped; when under all limits and
   the queue has items it is started.
"""
import argparse
import json
import os
import stat
import subprocess
import sys
import time
import urllib.request
from datetime import datetime, timedelta
from zoneinfo import ZoneInfo

API = os.environ.get("SUWAYOMI_API", "http://192.168.0.15:4567")
DOWNLOADS = os.environ.get("SUWAYOMI_DOWNLOADS", "/opt/suwayomi/data/downloads/mangas")
ENVFILE = os.environ.get("SUWAYOMI_ENV", "/opt/suwayomi/purge.env")
STATUS_FILE = os.environ.get("SUWAYOMI_STATUS_FILE", "/opt/suwayomi/data/webUI/throttle-status.json")
SOURCE_COOLDOWN_FILE = os.environ.get("SUWAYOMI_SOURCE_COOLDOWN", "/opt/suwayomi/data/source-cooldown.json")
SOURCE_PAUSE_FILE = os.environ.get("SUWAYOMI_SOURCE_PAUSE", "/opt/suwayomi/data/mod-state/source-pause.json")
ARCHIVE_DIR = os.environ.get("SUWAYOMI_ARCHIVE_DIR", "/opt/suwayomi/archive")
RESTORED_FILE = os.environ.get("SUWAYOMI_ARCHIVE_RESTORED", "/opt/suwayomi/archive-restored.json")
CONTAINER = os.environ.get("SUWAYOMI_CONTAINER", "suwayomi")
INVALID_CHARS = set('"*/:<>?\\|')


def log(msg):
    print(time.strftime("%Y-%m-%d %H:%M:%S"), msg, flush=True)


def resolve_timezone():
    name = os.environ.get("TZ") or ""
    if not name:
        try:
            with open("/etc/timezone", "r", encoding="utf-8") as f:
                name = f.read().strip()
        except OSError:
            name = ""
    name = name or "America/New_York"
    try:
        return name, ZoneInfo(name)
    except Exception:
        return "America/New_York", ZoneInfo("America/New_York")


def write_status(status):
    """Write the WebUI widget status JSON and mirror it into the served WebUI dir."""
    path = STATUS_FILE
    try:
        os.makedirs(os.path.dirname(path), exist_ok=True)
        tmp = path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(status, f, indent=2)
            f.write("\n")
        os.chmod(tmp, 0o644)
        os.replace(tmp, path)
    except OSError as ex:
        log("status write failed: %s" % ex)
        return
    try:
        subprocess.run(
            ["docker", "cp", path, "%s:/tmp/Tachidesk/webUI-serve/throttle-status.json" % CONTAINER],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=8,
            check=False,
        )
    except Exception:
        pass  # reconcile_webui_widget.py restores the served copy within a minute


def ensure_download_ownership(uid=1000, gid=1000):
    """Self-heal root-owned paths under DOWNLOADS left by restore/other root tools."""
    fixed = 0
    for root, dirs, files in os.walk(DOWNLOADS):
        for name in dirs + files:
            p = os.path.join(root, name)
            try:
                st = os.lstat(p)
                if stat.S_ISLNK(st.st_mode):
                    continue
                if st.st_uid != uid or st.st_gid != gid:
                    os.chown(p, uid, gid)
                    fixed += 1
            except OSError:
                pass
    if fixed:
        log("ownership repair: chowned %d path(s) to %d:%d under %s" % (fixed, uid, gid, DOWNLOADS))
    return fixed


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
        raise SystemExit("Missing Suwayomi credentials")
    return user, pw


def gql(query, token=None, variables=None):
    payload = json.dumps({"query": query, "variables": variables or {}}).encode("utf-8")
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(API + "/api/graphql", data=payload, headers=headers)
    with urllib.request.urlopen(req, timeout=120) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    if data.get("errors"):
        raise RuntimeError("GraphQL error: %s" % data["errors"])
    return data["data"]


def login(user, pw):
    q = "mutation($u:String!,$p:String!){login(input:{username:$u,password:$p}){accessToken}}"
    return gql(q, variables={"u": user, "p": pw})["login"]["accessToken"]


def safe_name(orig):
    name = orig.strip(". ")
    if not name:
        return "(invalid)"
    out = []
    for c in name:
        o = ord(c)
        if o < 32 or o == 127 or c in INVALID_CHARS:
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


def source_dir_name(src):
    if not src:
        return None
    return safe_name("%s (%s)" % (src.get("name", ""), str(src.get("lang", "")).upper()))


def fetch_mangas(token):
    q = "{mangas(condition:{}){nodes{id title source{id name lang}}}}"
    by_key = {}
    for m in gql(q, token)["mangas"]["nodes"]:
        src = m.get("source")
        if not src:
            continue
        by_key[(source_dir_name(src), safe_name(m["title"]))] = m
    return by_key


def chapter_map(token, manga_id, cache):
    if manga_id in cache:
        return cache[manga_id]
    q = "query($id:Int!){chapters(condition:{mangaId:$id}){nodes{id name scanlator uploadDate}}}"
    nodes = gql(q, token, {"id": manga_id})["chapters"]["nodes"]
    out = {}
    for c in nodes:
        scan = c.get("scanlator")
        base = ("%s_%s" % (scan, c["name"])) if scan else c["name"]
        out[safe_name(base) + ".cbz"] = c
    cache[manga_id] = out
    return out


def source_cooldown_remaining_ms(path):
    try:
        with open(path, "r", encoding="utf-8") as f:
            d = json.load(f)
        return max(0, int(d.get("untilMs", 0) or 0) - int(time.time() * 1000))
    except Exception:
        return 0


def read_source_parks(path):
    """Return active per-source parked states keyed by sourceId string."""
    now_ms = int(time.time() * 1000)
    try:
        with open(path, "r", encoding="utf-8") as f:
            d = json.load(f)
    except Exception:
        return {}
    out = {}
    for src in d.get("sources") or []:
        try:
            sid = str(src.get("sourceId", ""))
            until = int(src.get("untilMs", 0) or 0)
            if not sid or until <= now_ms:
                continue
            out[sid] = {
                "sourceId": sid,
                "status": int(src.get("status", 0) or 0),
                "kind": src.get("kind") or "",
                "errorCode": src.get("errorCode") or "",
                "untilMs": until,
                "failures": int(src.get("failures", 0) or 0),
                "message": src.get("message") or ("Source parked (HTTP %s)" % src.get("status", "")),
            }
        except Exception:
            continue
    if not out:
        try:
            until = int(d.get("untilMs", 0) or 0)
            sid = str(d.get("sourceId", "") or "")
            if sid and until > now_ms:
                out[sid] = {
                    "sourceId": sid,
                    "status": int(d.get("status", 0) or 0),
                    "kind": "PARKED",
                    "errorCode": "SOURCE_PARKED",
                    "untilMs": until,
                    "failures": 0,
                    "message": "Source parked",
                }
        except Exception:
            pass
    return out


def read_source_pauses(path):
    now_ms = int(time.time() * 1000)
    try:
        with open(path, "r", encoding="utf-8") as f:
            d = json.load(f)
    except Exception:
        return []
    raw = d.get("sources") if isinstance(d, dict) else d
    out = []
    for src in raw or []:
        try:
            until = int(src.get("pausedUntilMs", 0) or 0)
            if until <= now_ms:
                continue
            out.append({
                "sourceId": str(src.get("sourceId", "")),
                "pausedAtMs": int(src.get("pausedAtMs", 0) or 0),
                "pausedUntilMs": until,
                "setBy": src.get("setBy"),
                "reason": src.get("reason"),
            })
        except Exception:
            continue
    return out


def evict_restored_cache(min_free_bytes):
    """Reclaim restored-only cache copies when the downloads volume is tight."""
    if not os.path.isdir(ARCHIVE_DIR):
        return 0
    try:
        if ARCHIVE_DIR not in sys.path:
            sys.path.insert(0, ARCHIVE_DIR)
        import archive_common as ac

        ac.DOWNLOADS = DOWNLOADS
        ac.RESTORED_FILE = RESTORED_FILE
        before = ac._free_bytes(os.path.join(DOWNLOADS, ".throttle-evict"))
        ac.ensure_restore_headroom(
            os.path.join(DOWNLOADS, ".throttle-evict"),
            needed_bytes=0,
            min_free_bytes=min_free_bytes,
        )
        after = ac._free_bytes(os.path.join(DOWNLOADS, ".throttle-evict"))
        return max(0, after - before)
    except Exception as ex:
        log("restored-cache eviction skipped: %s" % str(ex)[:160])
        return 0


def is_recent(chapter, now_ms, recent_ms):
    try:
        ud = int(chapter.get("uploadDate") or 0)
    except Exception:
        ud = 0
    if ud <= 0:
        return False
    return (now_ms - ud) <= recent_ms


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--daily-limit", type=int, default=0, help="optional daily backfill cap; 0 = unlimited (default)")
    ap.add_argument("--reset-hour", type=int, default=22, help="local hour (0-23) when the daily stats reset; default 22 (10 PM)")
    ap.add_argument("--recent-days", type=float, default=14.0)
    ap.add_argument("--max-local-chapters", type=int, default=2000, help="max local chapters (.cbz) kept on the loop volume concurrently; 0 = unlimited")
    ap.add_argument("--max-used-gb", type=float, default=6.5)
    ap.add_argument("--min-free-mb", type=float, default=500.0)
    ap.add_argument("--restart-free-mb", type=float, default=1536.0, help="hysteresis: only restart a stopped downloader above this free space")
    ap.add_argument("--hysteresis-gb", type=float, default=1.0, help="hysteresis: only restart a stopped downloader below max-used by this much")
    ap.add_argument("--source-cooldown-file", default=SOURCE_COOLDOWN_FILE)
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--no-reorder", action="store_true")
    ap.add_argument("--enabled-file", default="/opt/suwayomi/throttle.enabled")
    args = ap.parse_args()

    if not 0 <= args.reset_hour <= 23:
        raise SystemExit("--reset-hour must be between 0 and 23")
    if not args.dry_run:
        ensure_download_ownership()
    user, pw = load_env()
    token = login(user, pw)
    now_ms = int(time.time() * 1000)
    recent_ms = int(args.recent_days * 86400 * 1000)

    # ---- queue ----
    d = gql("{downloadStatus{state queue{chapter{id uploadDate} manga{source{id}}}}}", token)["downloadStatus"]
    state = d["state"]
    queue = d["queue"]
    queue_source_ids = set()
    for it in queue:
        try:
            sid = ((it.get("manga") or {}).get("source") or {}).get("id")
            if sid is not None:
                queue_source_ids.add(str(sid))
        except Exception:
            pass
    recent_q = [(i, it) for i, it in enumerate(queue) if is_recent(it["chapter"], now_ms, recent_ms)]
    recent_idx = set(i for i, _ in recent_q)
    backfill_q = len(queue) - len(recent_idx)
    # Pending (manually paused source) chapters are hidden from downloadStatus.
    pending_total = 0
    paused_from_api = []
    try:
        summary = gql(
            "{downloadQueueSummary{totalCount pendingCount pausedSources{sourceId sourceName pausedAt pausedUntil pendingCount}}}",
            token,
        )["downloadQueueSummary"]
        pending_total = int(summary.get("pendingCount") or 0)
        paused_from_api = summary.get("pausedSources") or []
    except Exception:
        paused_from_api = []
    paused_sources = []
    seen_paused = set()
    for p in paused_from_api:
        sid = str(p.get("sourceId", ""))
        seen_paused.add(sid)
        paused_sources.append({
            "sourceId": sid,
            "sourceName": p.get("sourceName"),
            "pausedUntil": p.get("pausedUntil"),
            "pausedUntilMs": int(p.get("pausedUntilMs") or 0) or None,
            "pendingCount": int(p.get("pendingCount") or 0),
            "setBy": p.get("setBy"),
            "reason": p.get("reason"),
        })
    for p in read_source_pauses(SOURCE_PAUSE_FILE):
        if p["sourceId"] in seen_paused:
            continue
        paused_sources.append({
            "sourceId": p["sourceId"],
            "sourceName": None,
            "pausedUntil": datetime.fromtimestamp(p["pausedUntilMs"] / 1000.0, tz=ZoneInfo("UTC")).isoformat(),
            "pausedUntilMs": p["pausedUntilMs"],
            "pendingCount": 0,
            "setBy": p.get("setBy"),
            "reason": p.get("reason"),
        })
    source_names = {}
    try:
        src_list = (gql("{sources{nodes{id name}}}", token).get("sources") or {}).get("nodes") or []
        for src in src_list:
            if src.get("id") is not None and src.get("name"):
                source_names[str(src.get("id"))] = src.get("name")
    except Exception:
        source_names = {}
    for p in paused_sources:
        if not p.get("sourceName"):
            p["sourceName"] = source_names.get(str(p.get("sourceId", "")))
    all_parks = read_source_parks(args.source_cooldown_file)
    for sid, p in all_parks.items():
        p["sourceName"] = source_names.get(str(sid))
    queue_parks = {sid: all_parks[sid] for sid in queue_source_ids if sid in all_parks}
    cooldown_ms = max((max(0, p["untilMs"] - now_ms) for p in queue_parks.values()), default=0)

    # ---- current throttle day (resets at --reset-hour, default 22:00 local time) ----
    now = time.time()
    tz_name, tz = resolve_timezone()
    now_dt = datetime.fromtimestamp(now, tz)
    boundary = now_dt.replace(hour=args.reset_hour, minute=0, second=0, microsecond=0)
    if now_dt < boundary:
        day_start = boundary - timedelta(days=1)
        next_reset = boundary
    else:
        day_start = boundary
        next_reset = boundary + timedelta(days=1)
    day_start_ts = day_start.timestamp()
    current_day_key = day_start.strftime("%Y-%m-%d")

    def day_key_for(ts):
        dt = datetime.fromtimestamp(ts).astimezone()
        b = dt.replace(hour=args.reset_hour, minute=0, second=0, microsecond=0)
        if dt < b:
            b -= timedelta(days=1)
        return b.strftime("%Y-%m-%d")

    files = []
    local_chapters = 0
    local_new_chapters = 0
    local_new_day_today = 0
    local_new_day_counts = {}
    newest_cbz_mtime = 0.0
    try:
        with open("/opt/suwayomi/archive-restored.json", "r", encoding="utf-8") as f:
            restored_state = json.load(f)
    except Exception:
        restored_state = {}
    if os.path.isdir(DOWNLOADS):
        for root, _dirs, fns in os.walk(DOWNLOADS):
            for fn in fns:
                if not fn.lower().endswith(".cbz"):
                    continue
                fp = os.path.join(root, fn)
                try:
                    st = os.stat(fp)
                except OSError:
                    continue
                rel = os.path.relpath(fp, DOWNLOADS).replace("\\", "/")
                if st.st_mtime > newest_cbz_mtime:
                    newest_cbz_mtime = st.st_mtime
                ri = restored_state.get(rel)
                if ri and st.st_mtime <= float(ri.get("restored_at", 0)) + 5:
                    # Restored-from-archive local copy: cache, not a new local chapter.
                    continue
                local_chapters += 1
                local_new_chapters += 1
                day_of_file = day_key_for(st.st_mtime)
                local_new_day_counts[day_of_file] = local_new_day_counts.get(day_of_file, 0) + 1
                if day_of_file == current_day_key:
                    local_new_day_today += 1
                if st.st_mtime >= day_start_ts:
                    files.append(fp)

    mangas = fetch_mangas(token)
    cache = {}
    recent_today = 0
    backfill_today = 0
    for fp in files:
        rel = os.path.relpath(fp, DOWNLOADS).replace("\\", "/").split("/")
        if len(rel) != 3:
            backfill_today += 1
            continue
        src_dir, manga_dir, fn = rel
        m = mangas.get((src_dir, manga_dir))
        if not m:
            backfill_today += 1
            continue
        cmap = chapter_map(token, m["id"], cache)
        c = cmap.get(fn)
        if c and is_recent(c, now_ms, recent_ms):
            recent_today += 1
        else:
            backfill_today += 1

    # ---- disk (with hysteresis and restored-cache reclaim) ----
    def _disk():
        du = os.statvfs(DOWNLOADS)
        total_b = du.f_blocks * du.f_frsize
        free_b = du.f_bavail * du.f_frsize
        used_b = total_b - du.f_bfree * du.f_frsize
        return total_b, used_b, free_b

    try:
        total, used, free = _disk()
    except Exception:
        total, used, free = 0, 0, 10 ** 15
    max_used = int(args.max_used_gb * 1024 ** 3)
    min_free = int(args.min_free_mb * 1024 ** 2)
    restart_free = int(args.restart_free_mb * 1024 ** 2)
    restart_used = max_used - int(args.hysteresis_gb * 1024 ** 3)
    freed = 0
    if free < restart_free and not args.dry_run:
        freed = evict_restored_cache(restart_free)
        if freed > 0:
            log("evicted restored cache %.1f MiB (free now %.1f MiB)" % (freed / 1048576.0, free / 1048576.0 + freed / 1048576.0))
            try:
                total, used, free = _disk()
            except Exception:
                pass
    park_refs = [
        {**p, "sourceName": source_names.get(str(p.get("sourceId")))}
        for p in read_source_parks(args.source_cooldown_file).values()
    ]

    limit_label = str(args.daily_limit) if args.daily_limit > 0 else "unlimited"
    local_label = str(args.max_local_chapters) if args.max_local_chapters > 0 else "unlimited"
    summary = ("queue=%d (pending=%d recent=%d backfill=%d) local_chapters=%d/%s today_cbz=%d "
               "(recent=%d backfill=%d/%s) disk_used=%.2fGiB free=%dMiB state=%s parks=%d paused=%d") % (
        len(queue), pending_total, len(recent_idx), backfill_q, local_chapters, local_label, len(files),
        recent_today, backfill_today, limit_label, used / 1024 ** 3, free // (1024 ** 2), state,
        len(queue_parks), len(paused_sources))

    if not os.path.exists(args.enabled_file):
        act = "stop" if state != "STOPPED" else "idle"
        reason = "disabled(no throttle.enabled)"
    elif not queue:
        act = "stop" if state != "STOPPED" else "idle"
        reason = "queue-empty(pending=%d)" % pending_total if pending_total else "queue-empty"
    elif used >= max_used or free <= min_free:
        act = "stop" if state != "STOPPED" else "idle"
        reason = "disk-guard(used=%.2fGiB,free=%dMiB)" % (used / 1024 ** 3, free // (1024 ** 2))
    elif state != "STARTED" and cooldown_ms > 0:
        act = "idle"
        reason = "source-cooldown-hold(%ds)" % ((cooldown_ms + 999) // 1000)
    elif state != "STARTED" and (used > restart_used or free < restart_free):
        act = "idle"
        reason = "disk-guard-hold(used=%.2fGiB,free=%dMiB,restart=%dMiB)" % (
            used / 1024 ** 3, free // (1024 ** 2), args.restart_free_mb)
    elif args.max_local_chapters > 0 and local_chapters >= args.max_local_chapters:
        act = "stop" if state != "STOPPED" else "idle"
        reason = "local-chapters-limit-reached(%d/%d)" % (local_chapters, args.max_local_chapters)
    elif args.daily_limit > 0 and backfill_today >= args.daily_limit:
        act = "stop" if state != "STOPPED" else "idle"
        reason = "daily-limit-reached(%d)" % backfill_today
    else:
        act = "start" if state != "STARTED" else "idle"
        reason = "under-limits"

    log(summary + " -> " + act + " [" + reason + "]")

    # ---- status JSON for the WebUI widget ----
    reset_dt = next_reset
    total_gib = total / 1024 ** 3
    used_gib = used / 1024 ** 3
    free_gib = free / 1024 ** 3
    headroom_gib = max(0.0, min(args.max_used_gb - used_gib, free_gib - args.min_free_mb / 1024.0))
    # ---- archive/stats snapshot for the WebUI widget ----
    try:
        with open("/opt/suwayomi/archive-index.json", "r", encoding="utf-8") as f:
            idx = json.load(f)
        archive_entries = len(idx.get("entries", {}))
        archive_packs = len({e.get("pack") for e in idx.get("entries", {}).values() if e.get("pack")})
    except Exception:
        archive_entries = 0
        archive_packs = 0
    try:
        with open("/opt/suwayomi/archive-stats.json", "r", encoding="utf-8") as f:
            st = json.load(f)
        counters = st.get("counters", {})
        daily_all = st.get("daily", {})
        day_key = current_day_key
        day_stats = daily_all.get(day_key, {})
    except Exception:
        counters = {}
        daily_all = {}
        day_stats = {}
        day_key = current_day_key

    def _int(v):
        try:
            return int(v or 0)
        except Exception:
            return 0

    archived_downloaded_today = _int(day_stats.get("downloaded"))
    downloaded_today_local = local_new_day_today
    downloaded_today = archived_downloaded_today + downloaded_today_local
    downloaded_total = _int(counters.get("downloaded")) + local_new_chapters
    # last 7 throttle-day buckets (compatibility) + cumulative period totals (aligned to reset hour)
    history = []
    last7_keys = [(day_start - timedelta(days=i)).strftime("%Y-%m-%d") for i in range(6, -1, -1)]
    for dk in last7_keys:
        dd = daily_all.get(dk, {})
        history.append({
            "date": dk,
            "downloaded": _int(dd.get("downloaded")) + local_new_day_counts.get(dk, 0),
            "archived_added": _int(dd.get("archived_added")),
            "unarchived": _int(dd.get("unarchived")),
            "purged": _int(dd.get("purged")),
            "repurged": _int(dd.get("repurged")),
        })
    history_periods = []
    for label, days in (("Last 7 days", 7), ("Last 30 days", 30), ("Last 180 days", 180),
                        ("Last 1 year", 365), ("Last 5 years", 1825), ("Last 10 years", 3650)):
        keys = [(day_start - timedelta(days=i)).strftime("%Y-%m-%d") for i in range(days)]
        t = {k: 0 for k in ("downloaded", "archived_added", "unarchived", "purged", "repurged")}
        for dk in keys:
            dd = daily_all.get(dk, {})
            for k in ("archived_added", "unarchived", "purged", "repurged"):
                t[k] += _int(dd.get(k))
            t["downloaded"] += _int(dd.get("downloaded")) + local_new_day_counts.get(dk, 0)
        history_periods.append({"label": label, "days": days, **t})

    status = {
        "generated_at": int(now),
        "generated_at_iso": now_dt.isoformat(timespec="seconds"),
        "timezone": tz_name,
        "enabled": os.path.exists(args.enabled_file),
        "daily_limit": args.daily_limit,
        "reset_hour": args.reset_hour,
        "day_start_iso": day_start.isoformat(timespec="seconds"),
        "recent_days": args.recent_days,
        "backfill_today": backfill_today,
        "backfill_remaining": (max(0, args.daily_limit - backfill_today) if args.daily_limit > 0 else None),
        "recent_today": recent_today,
        "queue_total": len(queue),
        "queue_recent": len(recent_idx),
        "queue_backfill": backfill_q,
        "pending_total": pending_total,
        "paused_sources": paused_sources,
        "source_parks": [
            {**p, "retryInS": max(0, (p["untilMs"] - now_ms + 999) // 1000)} for p in park_refs
        ],
        "queue_stalled": bool(len(queue) > 0 and newest_cbz_mtime > 0 and (time.time() - newest_cbz_mtime) > 3600),
        "last_download_age_s": int(max(0, time.time() - newest_cbz_mtime)) if newest_cbz_mtime > 0 else None,
        "state": state,
        "action": act,
        "reason": reason,
        "max_used_gb": args.max_used_gb,
        "min_free_mb": args.min_free_mb,
        "restart_free_mb": args.restart_free_mb,
        "hysteresis_gb": args.hysteresis_gb,
        "source_cooldown_s": (cooldown_ms + 999) // 1000,
        "restored_cache_freed_bytes": freed,
        "max_local_chapters": args.max_local_chapters,
        "local_chapters_remaining": (max(0, args.max_local_chapters - local_chapters) if args.max_local_chapters > 0 else None),
        "disk_used_gib": round(used_gib, 2),
        "disk_free_gib": round(free_gib, 2),
        "volume_total_gib": round(total_gib, 2),
        "storage_remaining_gib": round(headroom_gib, 2),
        "local_chapters": local_chapters,
        "local_new_chapters": local_new_chapters,
        "downloaded_total": downloaded_total,
        "downloaded_today": downloaded_today,
        "downloaded_today_local": downloaded_today_local,
        "downloaded_today_archived": archived_downloaded_today,
        "archive_entries": archive_entries,
        "archive_packs": archive_packs,
        "archived_added_total": _int(counters.get("archived_added")),
        "archived_added_today": _int(day_stats.get("archived_added")),
        "purged_total": _int(counters.get("purged")),
        "purged_today": _int(day_stats.get("purged")),
        "unarchived_total": _int(counters.get("unarchived")),
        "unarchived_today": _int(day_stats.get("unarchived")),
        "repurged_total": _int(counters.get("repurged")),
        "repurged_today": _int(day_stats.get("repurged")),
        "history": history,
        "history_periods": history_periods,
        "next_reset_at": int(reset_dt.timestamp()),
        "next_reset_iso": reset_dt.isoformat(timespec="seconds"),
    }
    if not args.dry_run:
        write_status(status)

    if args.dry_run:
        return
    if act == "stop":
        gql("mutation{stopDownloader(input:{}){clientMutationId}}", token)
        log("downloader stopped")
        return
    if act == "start":
        if recent_idx and not args.no_reorder:
            moved = 0
            for i, it in reversed(recent_q):
                try:
                    gql("mutation($id:Int!){reorderChapterDownload(input:{chapterId:$id,to:0}){clientMutationId}}",
                        token, {"id": it["chapter"]["id"]})
                    moved += 1
                except Exception as ex:
                    log("reorder failed for chapter %s: %s" % (it["chapter"]["id"], str(ex)[:120]))
                    break
            log("prioritised %d recent chapter(s) to top of queue" % moved)
        gql("mutation{startDownloader(input:{}){clientMutationId}}", token)
        log("downloader started")


if __name__ == "__main__":
    main()

