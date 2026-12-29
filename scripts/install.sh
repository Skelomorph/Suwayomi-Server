#!/usr/bin/env bash
# Install or start Suwayomi Server Mod with Docker Compose.
set -euo pipefail
cd "$(dirname "$0")/.."

if ! command -v docker >/dev/null 2>&1; then
  echo "Docker is required. Install Docker Engine/Desktop with Compose v2." >&2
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

if [ ! -f config/server.conf ]; then
  echo "config/server.conf is missing; restore it from the repository." >&2
  exit 1
fi
mkdir -p data
if [ ! -f data/server.conf ]; then
  cp config/server.conf data/server.conf
  echo "Seeded data/server.conf from config/server.conf"
fi

echo "Building and starting Suwayomi Server Mod..."
"${DC[@]}" up -d --build

if command -v curl >/dev/null 2>&1; then
  PORT="${SUWAYOMI_PORT:-4567}"
  echo "Waiting for WebUI on http://127.0.0.1:${PORT}/ ..."
  for _ in $(seq 1 60); do
    code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 3 "http://127.0.0.1:${PORT}/" || true)"
    if [ "$code" = "200" ]; then
      echo "Suwayomi Server Mod is running: http://localhost:${PORT}/"
      exit 0
    fi
    sleep 2
  done
  echo "Container started but the WebUI did not answer yet. Check: ${DC[*]} logs -f suwayomi-mod" >&2
  exit 1
fi

echo "Suwayomi Server Mod started. Open http://localhost:${SUWAYOMI_PORT:-4567}/"
