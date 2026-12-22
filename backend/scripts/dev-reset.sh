#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
COMPOSE_FILE="$ROOT_DIR/infra/docker-compose.infra.yml"

if [[ -f "$ROOT_DIR/.env" ]]; then
  set -a
  # shellcheck disable=SC1091
  source "$ROOT_DIR/.env"
  set +a
fi

docker compose --project-directory "$ROOT_DIR/infra" -f "$COMPOSE_FILE" down -v --remove-orphans
bash "$ROOT_DIR/scripts/dev-up.sh"
