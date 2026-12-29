#!/usr/bin/env python3
"""Restore a chapter from the opaque encrypted archive packs on Y:.

Examples:
  archive_restore.py --list "QUALITY CONTENT"
  archive_restore.py --search "QUALITY CONTENT" --chapter "Chapter 150"
  archive_restore.py --chapter-id 52720
  archive_restore.py --search "The Shape of Sympathy" --chapter "Ch. 130" --out-dir /tmp/out
  archive_restore.py --rebuild-index

Default restore decrypts from the pack record into the exact Suwayomi downloads path and
calls fetchChapterPages so Suwayomi marks the chapter isDownloaded=true. It also records
restored_at so archive_downloads.py re-archives the copy after --restore-keep-minutes (20).
"""
import argparse
import fcntl
import os
import shutil
import sys
import time
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import archive_common as ac  # noqa: E402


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


def rebuild_index(key):
    lock_fd = open("/opt/suwayomi/archive.lock", "w")
    try:
        fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        ac.log("rebuild-index: archive cron/run is active; try again later")
        return 1
    try:
        if os.path.exists(ac.INDEX_FILE):
            backup = ac.INDEX_FILE + ".pre-rebuild." + time.strftime("%Y%m%d-%H%M%S")
            shutil.copy2(ac.INDEX_FILE, backup)
            os.chmod(backup, 0o600)
            ac.log("rebuild-index: backed up current index to %s" % backup)
        entries = {}
        sources = {}
        packs = []
        for root, _dirs, files in os.walk(ac.ARCHIVE_ROOT):
            for fn in sorted(files):
                if fn.startswith("p") and fn.endswith(".dat"):
                    packs.append(os.path.join(root, fn))
        ac.log("rebuild-index: scanning %d pack(s)" % len(packs))
        for pack_abs in sorted(packs):
            relpack = os.path.relpath(pack_abs, ac.ARCHIVE_ROOT).replace("\\", "/")
            src_id = relpack.split("/", 1)[0]
            pos = 0
            count = 0
            try:
                size = os.path.getsize(pack_abs)
                with open(pack_abs, "rb") as f:
                    while pos + 4 <= size:
                        f.seek(pos)
                        lb = f.read(4)
                        if len(lb) < 4:
                            break
                        plen = ac.struct.unpack(">I", lb)[0]
                        if plen < 28 or pos + 4 + plen > size:
                            ac.log("WARN %s: invalid record at %d; stopping pack scan" % (relpack, pos))
                            break
                        raw = lb + f.read(plen)
                        header, file_bytes = ac.parse_record_bytes(key, raw)
                        rel = header["rel"]
                        entries[rel] = {
                            "rel": rel, "pack": relpack, "offset": pos, "length": 4 + plen,
                            "size": len(file_bytes), "plain_sha256": header.get("plain_sha256"),
                            "chapter_id": header.get("chapter_id"), "manga_id": header.get("manga_id"),
                            "manga_title": header.get("manga_title"), "chapter_name": header.get("chapter_name"),
                            "scanlator": header.get("scanlator"), "source": header.get("source"),
                            "archived_at": header.get("archived_at", 0),
                            "archived_at_iso": header.get("archived_at_iso", ""),
                            "archive_kind": header.get("archive_kind", "rebuilt"),
                        }
                        sources[header.get("source_dir") or header.get("source") or ""] = {"id": src_id}
                        pos += 4 + plen
                        count += 1
            except Exception as ex:
                ac.log("WARN scan error in %s: %s" % (relpack, str(ex)[:160]))
            ac.log("rebuild-index: %s -> %d record(s)" % (relpack, count))
        index = {"version": ac.SUPPORTED_INDEX_VERSION, "sources": sources, "entries": entries}
        with ac.state_lock():
            ac.save_json_atomic(ac.INDEX_FILE, index)
            if not os.path.exists(ac.RESTORED_FILE):
                ac.save_json_atomic(ac.RESTORED_FILE, {})
        ac.log("rebuild-index complete: %d entries" % len(entries))
        return 0
    finally:
        try:
            fcntl.flock(lock_fd, fcntl.LOCK_UN)
            lock_fd.close()
        except OSError:
            pass


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--list", nargs="?", const="", default=None, help="list archived entries matching TEXT")
    ap.add_argument("--chapter-id", type=int, default=0)
    ap.add_argument("--search", default="", help="match manga title/chapter/path (case-insensitive)")
    ap.add_argument("--chapter", default="", help="match chapter name with --search (case-insensitive)")
    ap.add_argument("--out-dir", default="", help="decrypt into this folder instead of restoring into Suwayomi")
    ap.add_argument("--rebuild-index", action="store_true", help="scan packs with the key and rebuild the index")
    args = ap.parse_args()

    try:
        key = ac.load_key()
    except Exception as ex:
        ac.log("ERROR cannot load archive key: %s" % ex)
        return 1
    if args.rebuild_index:
        return rebuild_index(key)

    index = ac.load_json(ac.INDEX_FILE, {"version": ac.SUPPORTED_INDEX_VERSION, "entries": {}})
    entries = index.get("entries", {})

    def describe(rel, e):
        return "id=%s | %s | %s | %s | %.2f MiB | archived %s" % (
            e.get("chapter_id"), e.get("manga_title") or "?", e.get("chapter_name") or "?",
            rel, e.get("size", 0) / 1048576.0, e.get("archived_at_iso", "?"))

    if args.list is not None:
        needle = args.list.lower()
        for rel, e in sorted(entries.items()):
            hay = ("%s %s %s" % (rel, e.get("manga_title", ""), e.get("chapter_name", ""))).lower()
            if not needle or needle in hay:
                print(describe(rel, e))
        return 0

    matches = []
    if args.chapter_id:
        hit = ac.find_entry(index, chapter_id=args.chapter_id)
        if hit:
            matches = [hit]
    elif args.search:
        needle = args.search.lower()
        needle2 = args.chapter.lower()
        for rel, e in entries.items():
            hay = ("%s %s %s" % (e.get("manga_title", ""), e.get("chapter_name", ""), rel)).lower()
            if needle in hay and (not needle2 or needle2 in hay):
                matches.append((rel, e))
    else:
        ac.log("specify --list TEXT, --search TEXT [--chapter TEXT], --chapter-id ID, or --rebuild-index")
        return 1

    if not matches:
        ac.log("no archived chapter matched")
        return 1
    if len(matches) > 1:
        ac.log("multiple matches (%d); refine with --chapter or --chapter-id:" % len(matches))
        for rel, e in sorted(matches)[:50]:
            ac.log("  " + describe(rel, e))
        return 1

    rel, e = matches[0]
    pack_abs = os.path.join(ac.ARCHIVE_ROOT, e["pack"])
    try:
        header, file_bytes = ac.read_record_from_pack(key, pack_abs, int(e["offset"]), int(e["length"]))
    except Exception as ex:
        ac.log("ERROR cannot read/decrypt archive record %s: %s" % (rel, ex))
        return 1
    want = e.get("plain_sha256")
    if want and ac.hashlib.sha256(file_bytes).hexdigest() != want:
        ac.log("ERROR decrypted SHA-256 mismatch; restore aborted")
        return 1

    if args.out_dir:
        os.makedirs(args.out_dir, exist_ok=True)
        dest = os.path.join(args.out_dir, os.path.basename(rel))
    else:
        dest = os.path.join(ac.DOWNLOADS, rel)
        ac.ensure_download_dirs(dest)
    tmp = dest + ".restore.tmp"
    with open(tmp, "wb") as f:
        f.write(file_bytes)
        f.flush()
        os.fsync(f.fileno())
    os.replace(tmp, dest)

    if args.out_dir:
        ac.log("decrypted to %s (Suwayomi state untouched)" % dest)
        return 0
    try:
        os.chown(dest, 1000, 1000)
    except OSError:
        pass
    os.chmod(dest, 0o644)
    now = time.time()
    os.utime(dest, (now, now))
    ac.log("restored file: %s (%.2f MiB)" % (dest, len(file_bytes) / 1048576.0))

    # Mark restored first so archive_downloads.py uses the 60-min restore window.
    restored_entry = {
        "restored_at": int(now), "chapter_id": int(e.get("chapter_id", 0)),
        "archive_rel": e["pack"] + "@" + str(e["offset"]),
    }
    ac.update_restored(lambda d: d.__setitem__(rel, restored_entry))
    ac.bump_stats({"unarchived": 1})

    user, pw = ac.load_env()
    token = login(user, pw)
    cid = int(e.get("chapter_id", 0))
    try:
        q = "query($id:Int!){chapters(condition:{mangaId:$id}){nodes{id name scanlator}}}"
        nodes = gql(q, token, {"id": int(e["manga_id"])})["chapters"]["nodes"]
        want_name = e.get("chapter_name")
        want_scan = e.get("scanlator")
        hit = None
        for c in nodes:
            if c.get("name") == want_name and (not want_scan or c.get("scanlator") == want_scan):
                hit = c
                break
        if hit is None:
            for c in nodes:
                if c.get("name") == want_name:
                    hit = c
                    break
        if hit is not None:
            cid = int(hit["id"])
    except Exception as ex:
        ac.log("WARN chapter id lookup failed (%s); using archived id %s" % (str(ex)[:120], cid))
    try:
        gql("mutation($id:Int!){fetchChapterPages(input:{chapterId:$id}){pages}}", token, {"id": cid})
        ac.log("Suwayomi marked chapter id=%s downloaded (fetchChapterPages OK)" % cid)
    except Exception as ex:
        ac.log("WARN fetchChapterPages failed for chapter %s: %s" % (cid, str(ex)[:200]))
        ac.log("file is in place; open/refresh the chapter or retry fetchChapterPages later")
    try:
        # When shared download exists, enqueue marks the user's isDownloaded=true without queueing.
        gql("mutation($id:Int!){enqueueChapterDownload(input:{id:$id}){clientMutationId}}", token, {"id": cid})
        ac.log("Suwayomi marked chapter id=%s downloaded for user (enqueueChapterDownload OK)" % cid)
    except Exception as ex:
        ac.log("WARN enqueueChapterDownload failed for chapter %s: %s" % (cid, str(ex)[:200]))
    ac.log("restored_at recorded; archive_downloads.py will re-archive after the restore keep window")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
