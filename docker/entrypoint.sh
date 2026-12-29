#!/bin/sh
set -eu

# Seed the default server.conf on first run when using a fresh data volume
# (when compose bind-mounts ./config/server.conf the file already exists).
DATA_DIR="${TACHIDESK_DATA_DIR:-/home/suwayomi/.local/share/Tachidesk}"
if [ ! -f "$DATA_DIR/server.conf" ]; then
  mkdir -p "$DATA_DIR" 2>/dev/null || true
  cp /home/suwayomi/mod-default-server.conf "$DATA_DIR/server.conf" 2>/dev/null || true
fi

exec /home/suwayomi/startup_script.sh
