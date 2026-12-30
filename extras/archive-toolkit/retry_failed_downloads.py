#!/usr/bin/env python3
"""Automatically retry errored (HTTP 429/403/521 etc.) chapters in the Suwayomi download queue.

Schedule: every 8 hours (cron 30 */8 * * *). Per chapter: retry at most once per cooldown
(default 8 h), max --max-per-run chapters per run (default 40), state kept in
/opt/suwayomi/retry-state.json. A retry dequeues any existing ERROR entry then enqueues the
chapter again; throttle/downloader handle pacing. Logs to stdout (cron -> /opt/suwayomi/logs/retry-failed.log).
"""
import argparse
import json
import os
import time
import urllib.request

API = "http://192.168.0.15:4567/api/graphql"
ENVFILE = "/opt/suwayomi/purge.env"
STATE_FILE = "/opt/suwayomi/retry-state.json"
SOURCE_COOLDOWN_FILE = "/opt/suwayomi/data/source-cooldown.json"
SOURCE_PAUSE_FILE = "/opt/suwayomi/data/mod-state/source-pause.json"


def load_env():
    user = pw = None
    for line in open(ENVFILE, "r", encoding="utf-8"):
        line = line.strip()
        if line.startswith("SUWAYOMI_USER="):
            user = line.split("=", 1)[1].strip().strip('"').strip("'")
        elif line.startswith("SUWAYOMI_PASS="):
            pw = line.split("=", 1)[1].strip().strip('"').strip("'")
    if not user or not pw:
        raise SystemExit("missing credentials")
    return user, pw


def gql(q, token=None, v=None):
    h = {"Content-Type": "application/json"}
    if token:
        h["Authorization"] = "Bearer " + token
    req = urllib.request.Request(API, data=json.dumps({"query": q, "variables": v or {}}).encode(), headers=h)
    with urllib.request.urlopen(req, timeout=90) as r:
        return json.load(r)


def login():
    u, p = load_env()
    r = gql("mutation($u:String!,$p:String!){login(input:{username:$u,password:$p}){accessToken}}", None, {"u": u, "p": p})
    return r["data"]["login"]["accessToken"]


def load_state():
    try:
        with open(STATE_FILE, "r", encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return {}


def save_state(state):
    tmp = STATE_FILE + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(state, f, indent=2, sort_keys=True)
        f.write("\n")
    os.chmod(tmp, 0o600)
    os.replace(tmp, STATE_FILE)


def log(msg):
    print(time.strftime("%Y-%m-%d %H:%M:%S"), msg, flush=True)


def blocked_sources(now_ms):
    """Source ids parked (source-cooldown.json) or manually paused (source-pause.json)."""
    parked = set()
    try:
        with open(SOURCE_COOLDOWN_FILE, "r", encoding="utf-8") as f:
            d = json.load(f)
        for src in d.get("sources") or []:
            if int(src.get("untilMs", 0) or 0) > now_ms:
                parked.add(str(src.get("sourceId")))
        if not parked and int(d.get("untilMs", 0) or 0) > now_ms and str(d.get("sourceId", "")):
            parked.add(str(d.get("sourceId")))
    except Exception:
        pass
    try:
        with open(SOURCE_PAUSE_FILE, "r", encoding="utf-8") as f:
            d = json.load(f)
        raw = d.get("sources") if isinstance(d, dict) else d
        for src in raw or []:
            if int(src.get("pausedUntilMs", 0) or 0) > now_ms:
                parked.add(str(src.get("sourceId")))
    except Exception:
        pass
    return parked


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--cooldown-hours", type=float, default=8.0)
    ap.add_argument("--max-per-run", type=int, default=40)
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--force", action="store_true", help="ignore cooldown")
    ap.add_argument("--chapter-id", type=int, default=0)
    args = ap.parse_args()

    tok = login()
    d = gql("{downloadStatus{state queue{state chapter{id name manga{title source{id name}}}}}}", tok, None)["data"]["downloadStatus"]
    now_ms = int(time.time() * 1000)
    blocked = blocked_sources(now_ms)
    errors = []
    skipped_blocked = []
    for it in d.get("queue", []):
        if it.get("state") != "ERROR":
            continue
        ch = it.get("chapter", {})
        cid = int(ch.get("id", 0))
        if args.chapter_id and cid != args.chapter_id:
            continue
        source = ((ch.get("manga") or {}).get("source") or {})
        source_id = str(source.get("id") or "")
        entry = {
            "id": cid, "name": ch.get("name"), "manga": (ch.get("manga") or {}).get("title"),
            "source": source.get("name"), "sourceId": source_id,
        }
        if source_id in blocked and not args.force:
            skipped_blocked.append(entry)
            continue
        errors.append(entry)
    state = load_state()
    now = time.time()
    cooldown = args.cooldown_hours * 3600.0
    due = []
    for e in errors:
        st = state.get(str(e["id"]), {})
        last = float(st.get("last_retry", 0))
        if not args.force and last and (now - last) < cooldown:
            continue
        e["last_retry"] = last
        e["attempts"] = int(st.get("attempts", 0))
        due.append(e)
    due.sort(key=lambda e: e["last_retry"])
    due = due[: max(1, args.max_per_run)]
    log("retry run: queue=%-3d error=%-3d blocked=%-3d due=%-3d selected=%d dry_run=%s" % (
        len(d.get("queue", [])), len(errors), len(skipped_blocked), len(due), len(due), args.dry_run))
    for e in skipped_blocked[:10]:
        log("  SKIP parked/paused source id=%s (%s) chapter id=%s" % (e["sourceId"], e["source"], e["id"]))
    if args.dry_run or not due:
        for e in due:
            log("  DRY-RUN would retry chapter id=%s %s | %s | %s (attempts=%d)" % (
                e["id"], e["source"], e["manga"], e["name"], e["attempts"]))
        return 0

    retried = 0
    failed = 0
    for e in due:
        cid = e["id"]
        try:
            # remove any existing ERROR queue entry, then re-enqueue
            try:
                gql("mutation($ids:[Int!]!){dequeueChapterDownloads(input:{ids:$ids}){clientMutationId}}", tok, {"ids": [cid]})
            except Exception:
                pass
            r = gql("mutation($id:Int!){enqueueChapterDownload(input:{id:$id}){clientMutationId}}", tok, {"id": cid})
            if r.get("errors"):
                raise RuntimeError(str(r["errors"])[:180])
            rec = state.get(str(cid), {})
            rec["attempts"] = int(rec.get("attempts", 0)) + 1
            rec["last_retry"] = int(now)
            rec["last_source"] = e["source"]
            rec["last_manga"] = e["manga"]
            rec["last_chapter"] = e["name"]
            state[str(cid)] = rec
            save_state(state)
            retried += 1
            log("  retried chapter id=%s (attempt %d) %s | %s | %s" % (
                cid, rec["attempts"], e["source"], e["manga"], e["name"]))
        except Exception as ex:
            failed += 1
            log("  RETRY FAILED chapter id=%s: %s" % (cid, str(ex)[:200]))
    log("retry run complete: retried=%d failed=%d" % (retried, failed))
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
