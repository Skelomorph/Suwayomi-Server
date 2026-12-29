#!/usr/bin/env bash
# Safe in-place update: backs up config/data metadata and the current image tag, rebuilds, restarts, verifies.
set -euo pipefail
cd "$(dirname "$0")/.."

if ! command -v docker >/dev/null 2>&1; then
  echo "Docker is required." >&2
  exit 1
fi
if docker compose version >/dev/null 2>&1; then
  DC=(docker compose)
elif command -v docker-compose >/dev/null 2>&1; then
  DC=(docker-compose)
else
  echo "Docker Compose v2 is required." >&2
  exit 1
fi

STAMP="$(date +%Y%m%d-%H%M%S)"
BACKUP_DIR="backups/${STAMP}"
mkdir -p "$BACKUP_DIR"
echo "Backing up configuration and data metadata to ${BACKUP_DIR}..."
cp -a config/server.conf docker-compose.yml Dockerfile .env.example "$BACKUP_DIR/" 2>/dev/null || true
if [ -f data/server.conf ]; then cp -a data/server.conf "${BACKUP_DIR}/data-server.conf" || true; fi
if [ -d data ]; then
  tar -C . -czf "${BACKUP_DIR}/data-metadata.tar.gz" \
    --exclude='data/downloads' --exclude='data/webUI' --exclude='data/extensions' \
    --exclude='data/cache' --exclude='data/logs' --exclude='data/local' \
    data 2>/dev/null || true
fi
if docker image inspect suwayomi-server-mod:local >/dev/null 2>&1; then
  docker tag suwayomi-server-mod:local "suwayomi-server-mod:backup-${STAMP}"
  echo "Previous image tagged suwayomi-server-mod:backup-${STAMP}"
fi

echo "Rebuilding and recreating Suwayomi Server Mod..."
"${DC[@]}" up -d --build --pull

if command -v curl >/dev/null 2>&1; then
  PORT="${SUWAYOMI_PORT:-4567}"
  echo "Waiting for WebUI on http://127.0.0.1:${PORT}/ ..."
  for _ in $(seq 1 60); do
    code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 3 "http://127.0.0.1:${PORT}/" || true)"
    if [ "$code" = "200" ]; then
      echo "Update complete: http://localhost:${PORT}/"
      echo "Rollback if needed: ${DC[*]} down && docker tag suwayomi-server-mod:backup-${STAMP} suwayomi-server-mod:local && ${DC[*]} up -d --no-build"
      exit 0
    fi
    sleep 2
  done
  echo "Update started but WebUI did not answer; check: ${DC[*]} logs -f suwayomi-mod" >&2
  exit 1
fi
echo "Update complete. Backup: ${BACKUP_DIR}"
