#!/usr/bin/env python3
"""Verify a random sample of archive packs/records (or all with --all) on Y:.

Checks index entries fit their packs, decrypts sample records with the archive key and verifies
plaintext SHA-256 against the index. Writes a small JSON result file and logs one summary line.
Recommended monthly cron (1st of month 04:30) and after any storage incident.
"""
import argparse
import json
import os
import random
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import archive_common as ac  # noqa: E402

RESULT_FILE = "/opt/suwayomi/archive-verify.json"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--sample", type=int, default=8)
    ap.add_argument("--all", action="store_true")
    ap.add_argument("--chapter-id", type=int, default=0)
    args = ap.parse_args()
    key = ac.load_key()
    index = ac.load_json(ac.INDEX_FILE, {"version": 2, "entries": {}})
    entries = list(index.get("entries", {}).items())
    if args.chapter_id:
        entries = [(r, e) for r, e in entries if int(e.get("chapter_id", -1)) == args.chapter_id]
    total = len(entries)
    errors = []
    # 1) range check against pack sizes (unique packs)
    pack_sizes = {}
    for rel, e in entries:
        p = e.get("pack")
        if not p:
            errors.append("%s: missing pack field" % rel)
            continue
        pack_abs = os.path.join(ac.ARCHIVE_ROOT, p)
        if pack_abs not in pack_sizes:
            try:
                pack_sizes[pack_abs] = os.path.getsize(pack_abs)
            except OSError as ex:
                pack_sizes[pack_abs] = None
                errors.append("%s: pack unreadable %s (%s)" % (rel, p, ex))
        sz = pack_sizes.get(pack_abs)
        if sz is not None and sz < int(e.get("offset", 0)) + int(e.get("length", 0)):
            errors.append("%s: index beyond pack size" % rel)
    # 2) decrypt sample
    if args.all:
        sample = entries
    elif args.chapter_id:
        sample = entries
    else:
        sample = random.SystemRandom().sample(entries, min(max(1, args.sample), len(entries))) if entries else []
    checked = 0
    for rel, e in sample:
        try:
            header, data = ac.read_record_from_pack(key, os.path.join(ac.ARCHIVE_ROOT, e["pack"]), int(e["offset"]), int(e["length"]))
            if header.get("rel") != rel:
                errors.append("%s: header rel mismatch %r" % (rel, header.get("rel")))
            if e.get("plain_sha256") and ac.hashlib.sha256(data).hexdigest() != e["plain_sha256"]:
                errors.append("%s: plaintext sha256 mismatch" % rel)
            checked += 1
        except Exception as ex:
            errors.append("%s: decrypt/read failed: %s" % (rel, str(ex)[:180]))
    ok = not errors
    result = {"time": int(time.time()), "ok": ok, "total_entries": total, "sampled": len(sample),
              "verified": checked, "errors": errors[:50], "error_count": len(errors)}
    try:
        ac.save_json_atomic(RESULT_FILE, result, mode=0o600)
    except OSError:
        pass
    ac.log("archive verify: ok=%s total=%d sampled=%d verified=%d errors=%d sample_mode=%s" % (
        ok, total, len(sample), checked, len(errors), "all" if args.all else "random/one"))
    for e in errors[:10]:
        ac.log("VERIFY ERROR " + e)
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
