#!/usr/bin/env python3
"""Host-side Archive Service for the patched Suwayomi server.

Listens only on the Docker bridge gateway IP (default 172.22.0.1:4579) and exposes:
  GET  /health   -> {"ok": true}
  POST /restore  JSON {"chapter_id": int, "manga_id": int, "chapter_name": str, "scanlator": str|null}
                 -> decrypts the archived chapter from Y: opaque packs into the server downloads
                    path, records restored_at (60-min restore keep window) and returns
                    {"restored": true, "rel": ...} or 404 {"restored": false, "error": "not archived"}.

Runs as root via systemd; holds the only copy of /opt/suwayomi/archive.key and the Y: mount.
Requests must include header X-Archive-Token matching /opt/suwayomi/archive.token (if present).
"""
import json
import os
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import archive_common as ac  # noqa: E402

BIND = os.environ.get("SUWAYOMI_ARCHIVE_BIND", "172.22.0.1:4579")
TOKEN_FILE = os.environ.get("SUWAYOMI_ARCHIVE_TOKEN_FILE", "/opt/suwayomi/archive.token")
HEARTBEAT_FILE = os.environ.get("SUWAYOMI_GUARD_HEARTBEAT", "/opt/suwayomi/guard.heartbeat")
HEARTBEAT_MAX_AGE = float(os.environ.get("SUWAYOMI_GUARD_HEARTBEAT_MAX_AGE", "30"))
_locks_guard = threading.Lock()
_locks = {}


def rel_lock(rel):
    with _locks_guard:
        lk = _locks.get(rel)
        if lk is None:
            lk = threading.Lock()
            _locks[rel] = lk
        return lk


def load_token():
    try:
        with open(TOKEN_FILE, "r", encoding="utf-8") as f:
            return f.read().strip()
    except OSError:
        return ""


TOKEN = load_token()


class Handler(BaseHTTPRequestHandler):
    server_version = "SuwayomiArchive/1"

    def log_message(self, fmt, *args):
        ac.log("archive-service " + self.address_string() + " " + (fmt % args))

    def _send(self, code, obj):
        body = json.dumps(obj).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _authed(self):
        if not TOKEN:
            return True
        return self.headers.get("X-Archive-Token", "") == TOKEN

    def _y_status(self):
        try:
            if not os.path.isdir(ac.ARCHIVE_ROOT):
                return False, None
            st = os.statvfs(ac.ARCHIVE_ROOT)
            return True, round(st.f_bavail * st.f_frsize / 1024 ** 3, 1)
        except Exception:
            return False, None

    def do_GET(self):
        if self.path == "/health":
            try:
                with open(HEARTBEAT_FILE, "r", encoding="utf-8") as f:
                    hb = float(f.read().strip())
                age = round(max(0.0, time.time() - hb), 1)
            except Exception:
                age = None
            guard_ok = age is not None and age <= HEARTBEAT_MAX_AGE
            y_ok, y_free = self._y_status()
            ok = guard_ok and y_ok
            reason = []
            if not guard_ok:
                reason.append("guard_stale")
            if not y_ok:
                reason.append("archive_y_unavailable")
            self._send(200 if ok else 503, {
                "ok": ok,
                "guard": "ok" if guard_ok else "stale",
                "guard_age_s": age,
                "y_ok": y_ok,
                "y_free_gib": y_free,
                "reason": ",".join(reason) if reason else "ok",
                "time": int(time.time()),
            })
        else:
            self._send(404, {"error": "not found"})

    def do_POST(self):
        if self.path != "/restore":
            self._send(404, {"error": "not found"})
            return
        if not self._authed():
            self._send(403, {"error": "forbidden"})
            return
        try:
            n = int(self.headers.get("Content-Length", "0"))
            body = self.rfile.read(n) if n > 0 else b"{}"
            req = json.loads(body.decode("utf-8"))
        except Exception:
            self._send(400, {"error": "invalid json"})
            return
        try:
            key = ac.load_key()
            index = ac.load_json(ac.INDEX_FILE, {"version": ac.SUPPORTED_INDEX_VERSION, "entries": {}})
            hit = ac.find_entry(
                index,
                chapter_id=req.get("chapter_id") or None,
                manga_id=req.get("manga_id"),
                chapter_name=req.get("chapter_name"),
                scanlator=req.get("scanlator"),
            )
            if not hit:
                self._send(404, {"restored": False, "error": "not archived"})
                return
            rel, e = hit
            with rel_lock(rel):
                if not os.path.isdir(ac.ARCHIVE_ROOT):
                    self._send(503, {"restored": False, "error": "archive y unavailable"})
                    return
                pack_abs = os.path.join(ac.ARCHIVE_ROOT, e["pack"])
                if not os.path.exists(pack_abs):
                    self._send(404, {"restored": False, "error": "archive pack missing"})
                    return
                header, file_bytes = ac.read_record_from_pack(key, pack_abs, int(e["offset"]), int(e["length"]))
                want = e.get("plain_sha256")
                if want and ac.hashlib.sha256(file_bytes).hexdigest() != want:
                    raise RuntimeError("decrypted sha256 mismatch")
                dest = os.path.join(ac.DOWNLOADS, rel)
                ac.ensure_download_dirs(dest)
                free_after = ac.ensure_restore_headroom(
                    dest, len(file_bytes), exclude_rel=rel
                )
                if free_after < len(file_bytes):
                    ac.log(
                        "restore deferred for chapter %s: insufficient space (need=%.1fMiB free=%.1fMiB)"
                        % (
                            e.get("chapter_id"),
                            len(file_bytes) / 1048576.0,
                            free_after / 1048576.0,
                        )
                    )
                    self._send(
                        503,
                        {"restored": False, "error": "downloads volume has insufficient space"},
                    )
                    return
                tmp = dest + ".restore.tmp"
                with open(tmp, "wb") as f:
                    f.write(file_bytes)
                    f.flush()
                    os.fsync(f.fileno())
                os.replace(tmp, dest)
                try:
                    os.chown(dest, 1000, 1000)
                except OSError:
                    pass
                os.chmod(dest, 0o644)
                now = time.time()
                os.utime(dest, (now, now))
                ac.update_restored(lambda d: d.__setitem__(rel, {
                    "restored_at": int(now),
                    "chapter_id": int(e.get("chapter_id", 0)),
                    "archive_rel": e["pack"] + "@" + str(e["offset"]),
                }))
                ac.bump_stats({"unarchived": 1})
                ac.update_archive_metrics(
                    lambda m: m.update(
                        {
                            "restoresTotal": int(m.get("restoresTotal", 0)) + 1,
                            "lastRestoreAt": int(now),
                            "freeBytes": ac._free_bytes(ac.DOWNLOADS),
                        }
                    )
                )
            ac.log("restored %s (chapter %s) for request id=%s" % (rel, e.get("chapter_id"), req.get("chapter_id")))
            self._send(200, {"restored": True, "rel": rel, "size": len(file_bytes)})
        except Exception as ex:
            ac.log("restore error: %s" % str(ex)[:300])
            self._send(500, {"restored": False, "error": "restore failed"})


def main():
    if ":" not in BIND:
        raise SystemExit("SUWAYOMI_ARCHIVE_BIND must be host:port")
    host, port = BIND.rsplit(":", 1)
    port = int(port)
    httpd = ThreadingHTTPServer((host, port), Handler)
    ac.log("archive service listening on %s:%d (token %s)" % (host, port, "enabled" if TOKEN else "disabled"))
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        httpd.server_close()


if __name__ == "__main__":
    main()
