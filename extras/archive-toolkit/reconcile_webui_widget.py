#!/usr/bin/env python3
"""Self-healing injector for the Suwayomi WebUI throttle widget.

Runs every minute as root (cron /etc/cron.d/suwayomi). Suwayomi:
  - keeps its editable WebUI in /opt/suwayomi/data/webUI (host) =
    /home/suwayomi/.local/share/Tachidesk/webUI (container),
  - copies/updates it into /tmp/Tachidesk/webUI-serve inside the container at startup
    and after every WebUI auto-update.

To survive WebUI updates and container recreates this script re-applies, idempotently:
  1. /opt/suwayomi/data/webUI/throttle-widget.js  <- /opt/suwayomi/webui-widget/throttle-widget.js
  2. one <script src="/throttle-widget.js" defer></script> tag before </body> in index.html
     (host data copy AND the container's served copy),
  3. throttle-status.json and the widget JS mirrored into the container's served dir.

Silent when nothing changes; logs one line when it fixes something.
"""
import os
import re
import subprocess
import time

SOURCE_FILE = "/opt/suwayomi/webui-widget/throttle-widget.js"
WEBUI_DIR = "/opt/suwayomi/data/webUI"
HOST_INDEX = os.path.join(WEBUI_DIR, "index.html")
HOST_WIDGET = os.path.join(WEBUI_DIR, "throttle-widget.js")
HOST_STATUS = os.path.join(WEBUI_DIR, "throttle-status.json")
CONTAINER = "suwayomi"
SERVED_DIR = "/tmp/Tachidesk/webUI-serve"
TAG = '<script src="/throttle-widget.js" defer></script>'
ENTRY_RE = re.compile(r'(?:src|data-src)="\./(assets/index-[^"/]+\.js)"')
MARKER = b"suwayomiThrottleWidgetLoader"
# Appended to the WebUI entry bundle(s). Runs after the bundle (module scripts are deferred)
# and loads the standalone widget from disk. The SPA fallback caches index.html at server
# start, so this entry-bundle hook is what actually makes the widget appear on /downloads
# reloads without restarting the server.
LOADER = (
    "\n;(function(){try{if(window.__suwayomiThrottleWidgetLoader)return;"
    "window.__suwayomiThrottleWidgetLoader=true;"
    "var s=document.createElement('script');s.src='/throttle-widget.js';"
    "s.defer=true;document.head.appendChild(s);}catch(e){}})();\n"
).encode("utf-8")


def log(msg):
    print(time.strftime("%Y-%m-%d %H:%M:%S"), msg, flush=True)


def patch_asset(data: bytes) -> bytes:
    if MARKER in data:
        return data
    return data + LOADER


def entry_refs(html: bytes):
    return sorted(set(m for m in ENTRY_RE.findall(html.decode("utf-8", errors="replace"))))


def patch_index(data: bytes) -> bytes:
    if b"throttle-widget.js" in data:
        return data
    text = data.decode("utf-8", errors="replace")
    lower = text.lower()
    idx = lower.rfind("</body>")
    if idx >= 0:
        text = text[:idx] + "    " + TAG + "\n" + text[idx:]
    else:
        text = text + "\n" + TAG + "\n"
    return text.encode("utf-8")


def write_host(path: str, data: bytes, owner_from: str = None) -> bool:
    try:
        with open(path, "rb") as f:
            if f.read() == data:
                return False
    except OSError:
        pass
    tmp = path + ".tmp"
    with open(tmp, "wb") as f:
        f.write(data)
    os.chmod(tmp, 0o644)
    if owner_from and os.path.exists(owner_from):
        st = os.stat(owner_from)
        try:
            os.chown(tmp, st.st_uid, st.st_gid)
        except PermissionError:
            pass
    os.replace(tmp, path)
    return True


def docker(*args, input_data=None, timeout=15):
    return subprocess.run(
        ["docker", *args],
        input=input_data,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        timeout=timeout,
    )


def container_running() -> bool:
    try:
        r = docker("inspect", "-f", "{{.State.Running}}", CONTAINER)
    except Exception:
        return False
    return r.returncode == 0 and r.stdout.strip() == b"true"


def read_container(path: str):
    try:
        r = docker("exec", CONTAINER, "cat", path)
    except Exception:
        return None
    return r.stdout if r.returncode == 0 else None


def write_container(path: str, data: bytes):
    cmd = 'cat > "$1.tmp" && mv "$1.tmp" "$1"'
    try:
        return docker("exec", "-i", CONTAINER, "sh", "-c", cmd, "_", path, input_data=data)
    except Exception as ex:
        log("container write failed for %s: %s" % (path, ex))
        return None


def main():
    try:
        with open(SOURCE_FILE, "rb") as f:
            widget = f.read()
    except OSError as ex:
        log("widget source missing: %s" % ex)
        return 1

    changed = []

    # ---- host data/webUI (persists across container restarts) ----
    if os.path.isdir(WEBUI_DIR) and os.path.exists(HOST_INDEX):
        if write_host(HOST_WIDGET, widget, owner_from=HOST_INDEX):
            changed.append("host widget.js")
        with open(HOST_INDEX, "rb") as f:
            idx = f.read()
        patched = patch_index(idx)
        if patched != idx and write_host(HOST_INDEX, patched, owner_from=HOST_INDEX):
            changed.append("host index.html")

        refs = entry_refs(patched)
        for rel in refs:
            asset = os.path.join(WEBUI_DIR, rel)
            if os.path.exists(asset):
                with open(asset, "rb") as f:
                    data = f.read()
                patched_asset = patch_asset(data)
                if patched_asset != data and write_host(asset, patched_asset, owner_from=asset):
                    changed.append("host " + os.path.basename(rel))

    # ---- container served copy (/tmp/Tachidesk/webUI-serve) ----
    if container_running() and docker("exec", CONTAINER, "test", "-d", SERVED_DIR).returncode == 0:
        cur_widget = read_container(SERVED_DIR + "/throttle-widget.js")
        if cur_widget != widget:
            w = write_container(SERVED_DIR + "/throttle-widget.js", widget)
            if w is not None and w.returncode == 0:
                changed.append("served widget.js")
            elif w is not None:
                log("served widget.js write failed: %s" % w.stderr.decode("utf-8", "replace")[:160])

        cur_idx = read_container(SERVED_DIR + "/index.html")
        if cur_idx is None and os.path.exists(HOST_INDEX):
            with open(HOST_INDEX, "rb") as f:
                cur_idx = f.read()
        if cur_idx is not None:
            patched = patch_index(cur_idx)
            if patched != cur_idx:
                w = write_container(SERVED_DIR + "/index.html", patched)
                if w is not None and w.returncode == 0:
                    changed.append("served index.html")
                elif w is not None:
                    log("served index.html write failed: %s" % w.stderr.decode("utf-8", "replace")[:160])
            for rel in entry_refs(patched):
                path = SERVED_DIR + "/" + rel
                cur_asset = read_container(path)
                if cur_asset is None:
                    continue
                patched_asset = patch_asset(cur_asset)
                if patched_asset != cur_asset:
                    w = write_container(path, patched_asset)
                    if w is not None and w.returncode == 0:
                        changed.append("served " + os.path.basename(rel))
                    elif w is not None:
                        log("served %s write failed: %s" % (os.path.basename(rel), w.stderr.decode("utf-8", "replace")[:160]))

        if os.path.exists(HOST_STATUS):
            with open(HOST_STATUS, "rb") as f:
                status = f.read()
            if read_container(SERVED_DIR + "/throttle-status.json") != status:
                w = write_container(SERVED_DIR + "/throttle-status.json", status)
                if w is not None and w.returncode != 0:
                    log("served status.json write failed: %s" % w.stderr.decode("utf-8", "replace")[:160])

    if changed:
        log("reconciled WebUI widget: " + ", ".join(changed))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
