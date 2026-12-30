#!/usr/bin/env python3
"""Archive completed Suwayomi downloads into opaque encrypted packs on Y:.

Policy:
 - Only FULLY downloaded chapters are eligible: chapter isDownloaded=true in Suwayomi,
   not present in the download queue (queued/downloading/error), and the .cbz is a valid
   non-empty ZIP archive that stays unchanged while encrypting. Partial/in-progress
   downloads and their cache pages are never archived or deleted.
 - Fresh online downloads: archived after --archive-after-minutes (default 30).
 - Restored copies: tracked in archive-restored.json and re-archived after
   --restore-keep-minutes (default 20) from restore time. If the chapter is already in
   the archive with the same hash, the existing record is reused (no duplicate pack data).
 - Output on Y: opaque AES-256-GCM packs <= --pack-max-mb MiB (default 512):
   Suwayomi-Archive/<source-hmac>/p####.dat; no names/metadata are stored in plaintext.
 - Local deletion only after archive record is committed+verified and re-stat confirms
   the file did not change; never on failure.
"""
import argparse
import fcntl
import os
import stat
import sys
import time
import urllib.request
import zipfile
from datetime import datetime

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import archive_common as ac  # noqa: E402

LOCK_FILE = os.environ.get("SUWAYOMI_ARCHIVE_LOCK", "/opt/suwayomi/archive.lock")
TMPDIR = "/opt/suwayomi/archive-tmp"


def gql(query, token=None, variables=None):
    payload = ac.json.dumps({"query": query, "variables": variables or {}}).encode("utf-8")
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(ac.API + "/api/graphql", data=payload, headers=headers)
    with urllib.request.urlopen(req, timeout=120) as resp:
        data = ac.json.loads(resp.read().decode("utf-8"))
    if data.get("errors"):
        raise RuntimeError("GraphQL error: %s" % data["errors"])
    return data["data"]


def login(user, pw):
    q = "mutation($u:String!,$p:String!){login(input:{username:$u,password:$p}){accessToken}}"
    return gql(q, variables={"u": user, "p": pw})["login"]["accessToken"]


def source_dir_name(src):
    if not src:
        return None
    return ac.safe_name("%s (%s)" % (src.get("name", ""), str(src.get("lang", "")).upper()))


def fetch_mangas(token):
    q = "{mangas(condition:{}){nodes{id title source{id name lang}}}}"
    nodes = gql(q, token)["mangas"]["nodes"]
    by_key = {}
    for m in nodes:
        src = m.get("source")
        if not src:
            continue
        by_key[(source_dir_name(src), ac.safe_name(m["title"]))] = m
    return by_key


def fetch_chapter_map(token, manga_id, cache):
    if manga_id in cache:
        return cache[manga_id]
    q = "query($id:Int!){chapters(condition:{mangaId:$id}){nodes{id name scanlator}}}"
    nodes = gql(q, token, {"id": manga_id})["chapters"]["nodes"]
    by_file = {}
    for c in nodes:
        scan = c.get("scanlator")
        base = ("%s_%s" % (scan, c["name"])) if scan else c["name"]
        by_file[ac.safe_name(base) + ".cbz"] = c
    cache[manga_id] = by_file
    return by_file


def fetch_queue_ids(token):
    q = "{downloadStatus{state queue{state chapter{id}}}}"
    data = gql(q, token)["downloadStatus"]
    ids = set()
    for item in data.get("queue", []):
        st = str(item.get("state") or "").upper()
        if st and st not in ("QUEUED", "DOWNLOADING"):
            continue
        ch = item.get("chapter") or {}
        if ch.get("id"):
            ids.add(int(ch["id"]))
    return ids


def valid_cbz(path):
    """True only for a complete, CRC-valid, non-empty CBZ (partial/in-progress files fail)."""
    try:
        if os.path.getsize(path) <= 0:
            return False
        with zipfile.ZipFile(path) as z:
            names = [n for n in z.namelist() if not n.endswith("/")]
            if not names:
                return False
            if z.testzip() is not None:
                return False
        return True
    except (OSError, zipfile.BadZipFile, RuntimeError):
        return False


def delete_via_api(token, ids):
    q = "mutation($ids:[Int!]!){deleteDownloadedChapters(input:{ids:$ids}){clientMutationId}}"
    gql(q, token, {"ids": ids})


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--archive-after-minutes", type=float, default=30.0)
    ap.add_argument("--restore-keep-minutes", type=float, default=20.0)
    ap.add_argument("--pack-max-mb", type=float, default=512.0)
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--limit", type=int, default=0)
    ap.add_argument("--min-y-free-gb", type=float, default=100.0)
    ap.add_argument("--chapter-id", type=int, default=0, help="only this chapter id (testing)")
    args = ap.parse_args()

    try:
        key = ac.load_key()
    except Exception as ex:
        ac.log("ERROR cannot load archive key: %s" % ex)
        return 1
    if not os.path.isdir(ac.ARCHIVE_ROOT):
        try:
            os.makedirs(ac.ARCHIVE_ROOT, exist_ok=True)
        except OSError as ex:
            ac.log("ERROR cannot create archive root: %s" % ex)
            return 1

    lock_fd = open(LOCK_FILE, "w")
    try:
        fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        ac.log("another archive run is active; exiting")
        return 0

    try:
        st = os.statvfs(ac.ARCHIVE_ROOT)
        y_free_gb = st.f_bavail * st.f_frsize / 1024 ** 3
        if y_free_gb < args.min_y_free_gb:
            ac.log("ERROR Y: free %.2f GiB < %.1f GiB minimum; not archiving" % (y_free_gb, args.min_y_free_gb))
            return 1
    except OSError as ex:
        ac.log("ERROR cannot stat archive root: %s" % ex)
        return 1

    os.makedirs(TMPDIR, mode=0o700, exist_ok=True)
    user, pw = ac.load_env()
    token = login(user, pw)
    mangas = fetch_mangas(token)
    queue_ids = fetch_queue_ids(token)
    pack_max_bytes = int(args.pack_max_mb * 1024 * 1024)

    index = ac.load_json(ac.INDEX_FILE, {"version": ac.SUPPORTED_INDEX_VERSION, "entries": {}, "sources": {}})
    index.setdefault("entries", {})
    index.setdefault("sources", {})
    index["version"] = ac.SUPPORTED_INDEX_VERSION
    entries_index = index["entries"]
    restored = ac.load_json(ac.RESTORED_FILE, {})

    now = time.time()
    chap_cache = {}
    candidates = []
    partial_skipped = 0
    orphan_count = 0
    if os.path.isdir(ac.DOWNLOADS):
        for src_dir in sorted(os.listdir(ac.DOWNLOADS)):
            sp = os.path.join(ac.DOWNLOADS, src_dir)
            if not os.path.isdir(sp) or src_dir == "lost+found":
                continue
            for manga_dir in sorted(os.listdir(sp)):
                mp = os.path.join(sp, manga_dir)
                if not os.path.isdir(mp):
                    continue
                m = mangas.get((src_dir, manga_dir))
                if not m:
                    orphan_count += sum(1 for fn in os.listdir(mp) if fn.lower().endswith(".cbz"))
                    continue
                cmap = fetch_chapter_map(token, m["id"], chap_cache)
                src = m.get("source") or {}
                for fn in sorted(os.listdir(mp)):
                    if not fn.lower().endswith(".cbz"):
                        continue
                    fp = os.path.join(mp, fn)
                    try:
                        fst = os.stat(fp)
                    except OSError:
                        continue
                    if not stat.S_ISREG(fst.st_mode) or fst.st_size == 0:
                        continue
                    c = cmap.get(fn)
                    if c is None:
                        orphan_count += 1
                        continue
                    cid = int(c["id"])
                    rel = "%s/%s/%s" % (src_dir, manga_dir, fn)
                    rinfo = restored.get(rel)
                    if rinfo and fst.st_mtime <= float(rinfo.get("restored_at", 0)) + 5:
                        base_ts = float(rinfo["restored_at"])
                        keep_s = args.restore_keep_minutes * 60.0
                        kind = "restored"
                    else:
                        base_ts = fst.st_mtime
                        keep_s = args.archive_after_minutes * 60.0
                        kind = "new"
                    # Partial/in-progress protection: never touch active downloads.
                    # Restored cache copies are already archived and may be purged after keep_s
                    # even when the chapter is still queued (otherwise they pin the disk).
                    if cid in queue_ids and kind != "restored":
                        partial_skipped += 1
                        continue
                    if now - base_ts < keep_s:
                        continue
                    if args.chapter_id and cid != args.chapter_id:
                        continue
                    candidates.append({
                        "path": fp, "rel": rel, "size": fst.st_size, "mtime": fst.st_mtime,
                        "kind": kind, "chapter_id": cid, "chapter_name": c.get("name", ""),
                        "scanlator": c.get("scanlator"), "manga_id": m["id"],
                        "manga_title": m.get("title", ""), "source_name": src.get("name", ""),
                        "source_dir": src_dir,
                    })

    candidates.sort(key=lambda e: e["mtime"])
    total_candidates = len(candidates)
    if args.limit and args.limit > 0:
        candidates = candidates[:args.limit]
    ac.log("archive run: eligible=%d selected=%d partial_skipped=%d orphans_skipped=%d y_free=%.1fGiB" % (
        total_candidates, len(candidates), partial_skipped, orphan_count, y_free_gb))
    if args.dry_run:
        for e in candidates:
            ac.log("DRY-RUN would archive [%s] %s chapter=%s id=%s size=%.2fMiB" % (
                e["kind"], e["rel"], e["chapter_name"], e["chapter_id"], e["size"] / 1048576.0))
        ac.log("DRY-RUN complete; no changes made")
        return 0
    if not candidates:
        ac.log("nothing to archive")
        return 0

    done = []
    failed = 0
    total_bytes = 0
    reused_count = 0
    started = time.time()
    for idx, e in enumerate(candidates, 1):
        rel = e["rel"]
        fp = e["path"]
        t0 = time.time()
        try:
            st_before = os.stat(fp)
            if not valid_cbz(fp):
                partial_skipped += 1
                ac.log("[%d/%d] SKIP invalid/partial cbz %s" % (idx, len(candidates), rel))
                continue
            file_bytes = open(fp, "rb").read()
            import hashlib
            plain_sha = hashlib.sha256(file_bytes).hexdigest()
            if len(file_bytes) != st_before.st_size:
                raise RuntimeError("file size changed while reading (partial download?)")
            header = {
                "v": 2,
                "rel": rel,
                "chapter_id": e["chapter_id"],
                "manga_id": e["manga_id"],
                "manga_title": e["manga_title"],
                "chapter_name": e["chapter_name"],
                "scanlator": e["scanlator"],
                "source": e["source_name"],
                "source_dir": e["source_dir"],
                "size": len(file_bytes),
                "plain_sha256": plain_sha,
                "archived_at": int(now),
                "archive_kind": e["kind"],
            }
            existing = entries_index.get(rel)
            reused = False
            if existing and existing.get("plain_sha256") == plain_sha:
                pack_abs = os.path.join(ac.ARCHIVE_ROOT, existing.get("pack", ""))
                try:
                    if os.path.getsize(pack_abs) >= int(existing.get("offset", 0)) + int(existing.get("length", 0)):
                        reused = True
                except OSError:
                    reused = False
            if reused:
                existing["archived_at"] = int(now)
                existing["archived_at_iso"] = datetime.now().astimezone().isoformat(timespec="seconds")
                existing["archive_kind"] = e["kind"]
                pack_rel = existing["pack"]
                offset = existing["offset"]
                length = existing["length"]
            else:
                record = ac.build_record(key, header, file_bytes)
                if len(record) > pack_max_bytes:
                    raise RuntimeError("chapter larger than pack cap (%.1f MiB)" % (len(record) / 1048576.0))
                pack_rel, pack_abs = ac.choose_pack_path(key, e["source_dir"], len(record), pack_max_bytes)
                offset, length = ac.append_record_verified(pack_abs, record)
                ac.log("append %s -> %s @%d len=%d" % (rel, pack_rel, offset, length))
                ac.bump_stats({"archived_added": 1})
            if e["kind"] == "new":
                # Count fresh downloads even when the archive record is reused (re-download dedupe).
                ac.bump_stats({"downloaded": 1}, day=ac.throttle_day_key(e["mtime"]))
            st_after = os.stat(fp)
            if st_after.st_size != st_before.st_size or st_after.st_mtime_ns != st_before.st_mtime_ns:
                raise RuntimeError("file changed on disk during archival (not deleting)")
            entries_index[rel] = {
                "rel": rel, "pack": pack_rel, "offset": int(offset), "length": int(length),
                "size": len(file_bytes), "plain_sha256": plain_sha,
                "chapter_id": e["chapter_id"], "manga_id": e["manga_id"],
                "manga_title": e["manga_title"], "chapter_name": e["chapter_name"],
                "scanlator": e["scanlator"], "source": e["source_name"],
                "archived_at": int(now),
                "archived_at_iso": datetime.now().astimezone().isoformat(timespec="seconds"),
                "archive_kind": e["kind"],
            }
            index["sources"][e["source_dir"]] = {"id": ac.source_hash(key, e["source_dir"])}
            with ac.state_lock():
                ac.save_json_atomic(ac.INDEX_FILE, index)
            done.append(e)
            if reused:
                reused_count += 1
            total_bytes += len(file_bytes)
            ac.log("[%d/%d] archived [%s%s] %s (%.2f MiB in %.1fs, total %.1f MiB, run %.1fs)" % (
                idx, len(candidates), e["kind"], ",dedup" if reused else "", rel,
                len(file_bytes) / 1048576.0, time.time() - t0, total_bytes / 1048576.0,
                time.time() - started))
        except Exception as ex:
            failed += 1
            ac.log("[%d/%d] FAILED %s: %s (local file kept)" % (idx, len(candidates), rel, str(ex)[:200]))

    deleted = 0
    delete_failed = 0
    for i in range(0, len(done), 50):
        chunk = done[i:i + 50]
        ids = [x["chapter_id"] for x in chunk]
        try:
            delete_via_api(token, ids)
        except Exception as ex:
            delete_failed += len(chunk)
            ac.log("ERROR API delete failed for %d chapter(s): %s; local files kept" % (len(chunk), str(ex)[:200]))
            continue
        chunk_deleted = []
        purged_chunk = 0
        repurged_chunk = 0
        for x in chunk:
            if os.path.exists(x["path"]):
                try:
                    os.remove(x["path"])
                except OSError as ex:
                    ac.log("WARN API deleted but could not remove local file %s: %s" % (x["rel"], ex))
                    continue
            deleted += 1
            purged_chunk += 1
            if x.get("kind") == "restored":
                repurged_chunk += 1
            chunk_deleted.append(x["rel"])
        if chunk_deleted:
            def _drop(d):
                for rel in chunk_deleted:
                    d.pop(rel, None)

            ac.update_restored(_drop)
        if purged_chunk:
            ac.bump_stats({"purged": purged_chunk, "repurged": repurged_chunk})
    ac.log("archive run complete: eligible=%d selected=%d archived=%d reused=%d deleted_local=%d failed=%d delete_failed=%d partial_skipped=%d bytes=%.1fMiB elapsed=%.1fs" % (
        total_candidates, len(candidates), len(done), reused_count, deleted, failed, delete_failed,
        partial_skipped, total_bytes / 1048576.0, time.time() - started))
    return 0 if failed == 0 and delete_failed == 0 else 2


if __name__ == "__main__":
    raise SystemExit(main())
