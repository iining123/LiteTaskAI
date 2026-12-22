#!/usr/bin/env bash
# Build the current checkout and start the complete LiteTask stack with Docker Compose.
#
# Usage:
#   ./scripts/docker-all-up.sh dev
#   ./scripts/docker-all-up.sh prod
#
# Environment overrides:
#   LITETASK_ENV_FILE=.env         env file to read (relative paths resolve from repo root)
#   LITETASK_COMPOSE_OVERRIDE_FILE=... optional Compose override file
#   LITETASK_DOCKER_SKIP_BUILD=true   reuse existing images instead of rebuilding
#   LITETASK_DOCKER_WAIT_TIMEOUT=600  Compose readiness timeout in seconds
#   LITETASK_DOCKER_CONFIG_ONLY=true  validate configuration without changing containers
#   OLLAMA_SKIP_PULL=true             keep existing models; do not download missing ones

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEPLOYMENT="${1:-dev}"
ENV_FILE="${LITETASK_ENV_FILE:-$ROOT_DIR/.env}"

if [[ "$ENV_FILE" != /* ]]; then
  ENV_FILE="$ROOT_DIR/$ENV_FILE"
fi

if [[ -f "$ENV_FILE" ]]; then
  set -a
  # shellcheck disable=SC1091
  source "$ENV_FILE"
  set +a
elif [[ -n "${LITETASK_ENV_FILE:-}" ]]; then
  printf '[FAIL] env file is not readable: %s\n' "$ENV_FILE" >&2
  exit 1
fi

WAIT_TIMEOUT="${LITETASK_DOCKER_WAIT_TIMEOUT:-600}"
COMPOSE_ENV_ARGS=()
if [[ -f "$ENV_FILE" ]]; then
  COMPOSE_ENV_ARGS=(--env-file "$ENV_FILE")
fi

case "$DEPLOYMENT" in
  dev) COMPOSE_FILE="$ROOT_DIR/docker-compose.dev.yml" ;;
  prod) COMPOSE_FILE="$ROOT_DIR/docker-compose.prod.yml" ;;
  *) printf '[FAIL] deployment must be dev or prod, got: %s\n' "$DEPLOYMENT" >&2; exit 1 ;;
esac

COMPOSE_FILE_ARGS=(-f "$COMPOSE_FILE")
if [[ -n "${LITETASK_COMPOSE_OVERRIDE_FILE:-}" ]]; then
  COMPOSE_OVERRIDE_FILE="$LITETASK_COMPOSE_OVERRIDE_FILE"
  if [[ "$COMPOSE_OVERRIDE_FILE" != /* ]]; then
    COMPOSE_OVERRIDE_FILE="$ROOT_DIR/$COMPOSE_OVERRIDE_FILE"
  fi
  [[ -f "$COMPOSE_OVERRIDE_FILE" ]] \
    || { printf '[FAIL] Compose override file is not readable: %s\n' "$COMPOSE_OVERRIDE_FILE" >&2; exit 1; }
  COMPOSE_FILE_ARGS+=(-f "$COMPOSE_OVERRIDE_FILE")
fi

pass() { printf '[OK]   %s\n' "$1"; }
info() { printf '[INFO] %s\n' "$1"; }
skip() { printf '[SKIP] %s\n' "$1"; }
fail() { printf '[FAIL] %s\n' "$1" >&2; exit 1; }

require_cmd() {
  command -v "$1" >/dev/null 2>&1 || fail "$1 is required but not installed"
}

compose() {
  docker compose "${COMPOSE_ENV_ARGS[@]}" --project-directory "$ROOT_DIR" \
    "${COMPOSE_FILE_ARGS[@]}" "$@"
}

require_cmd docker
require_cmd curl
docker compose version >/dev/null 2>&1 || fail "Docker Compose V2 is required"

cd "$ROOT_DIR"
compose config --quiet
pass "validated ${COMPOSE_FILE_ARGS[*]}"

if [[ "${LITETASK_DOCKER_CONFIG_ONLY:-false}" == "true" ]]; then
  skip "configuration-only mode; no containers were changed"
  exit 0
fi

if [[ "${LITETASK_DOCKER_SKIP_BUILD:-false}" == "true" ]]; then
  skip "image build skipped; reusing existing images"
  compose up -d --no-build --wait --wait-timeout "$WAIT_TIMEOUT"
else
  info "building all service images from the current checkout"
  compose up -d --build --wait --wait-timeout "$WAIT_TIMEOUT"
fi
pass "$DEPLOYMENT Docker stack is ready"

if [[ "$DEPLOYMENT" == "dev" ]]; then
  pass "Ollama models provisioned by docker-compose.dev.yml"
else
  skip "Ollama model provisioning not required"
fi

gateway_port="${GATEWAY_SERVICE_PORT:-8080}"
curl -fsS "http://localhost:${gateway_port}/actuator/health" >/dev/null \
  || fail "gateway health check failed on port $gateway_port"
pass "gateway health check"

compose ps

cat <<EOF

LiteTask $DEPLOYMENT Docker deployment is running from the current checkout.

Retention rollout:
  Period:                 ${LITETASK_RETENTION_PERIOD:-P30D}
  Core purge enabled:     ${LITETASK_RETENTION_PURGE_ENABLED:-true}
  Core purge dry-run:     ${LITETASK_RETENTION_PURGE_DRY_RUN:-true}
  Object cleanup enabled: ${LITETASK_RETENTION_OBJECT_CLEANUP_ENABLED:-false}

Gateway: http://localhost:${gateway_port}
Stop:    docker compose --project-directory "$ROOT_DIR" -f "$COMPOSE_FILE" down
EOF
