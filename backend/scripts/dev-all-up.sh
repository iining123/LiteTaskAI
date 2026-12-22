#!/usr/bin/env bash
# One-command local development launcher.
#
# Starts all Docker Compose managed dependencies (infra + Ollama), verifies the
# infrastructure, then starts the five Java microservices through dev-services-up.sh.
#
# Environment overrides (all optional):
#   LITETASK_SKIP_INFRA_CHECK=true      skip ./scripts/check-infra.sh
#   LITETASK_SKIP_OLLAMA=true           skip Ollama container/model setup
#   LITETASK_SKIP_OLLAMA_CHECK=true     skip ./scripts/check-ollama.sh
#   LITETASK_SKIP_SERVICES=true         skip gateway/identity/core/infra/ai startup
#   LITETASK_SERVICE_RUNTIME=docker      build and run the complete stack with Docker Compose
#   OLLAMA_SKIP_PULL=true               do not pull missing Ollama models

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

if [[ -f "$ROOT_DIR/.env" ]]; then
  set -a
  # shellcheck disable=SC1091
  source "$ROOT_DIR/.env"
  set +a
fi

pass() { printf '[OK]   %s\n' "$1"; }
info() { printf '[INFO] %s\n' "$1"; }
skip() { printf '[SKIP] %s\n' "$1"; }
fail() { printf '[FAIL] %s\n' "$1" >&2; exit 1; }

require_cmd() {
  command -v "$1" >/dev/null 2>&1 || fail "$1 is required but not installed"
}

run_step() {
  local title="$1"
  shift

  printf '\n==> %s\n' "$title"
  "$@"
  pass "$title"
}

require_cmd bash
require_cmd docker
docker compose version >/dev/null 2>&1 || fail "Docker Compose V2 is required"

cd "$ROOT_DIR"

SERVICE_RUNTIME="${LITETASK_SERVICE_RUNTIME:-host}"
if [[ "$SERVICE_RUNTIME" == "docker" ]]; then
  info "Docker service runtime selected; delegating to scripts/docker-all-up.sh"
  exec "$ROOT_DIR/scripts/docker-all-up.sh" dev
elif [[ "$SERVICE_RUNTIME" != "host" ]]; then
  fail "unsupported LITETASK_SERVICE_RUNTIME=$SERVICE_RUNTIME (expected host or docker)"
fi

run_step "Starting Docker Compose infrastructure" "$ROOT_DIR/scripts/dev-up.sh"

if [[ "${LITETASK_SKIP_INFRA_CHECK:-false}" == "true" ]]; then
  skip "infrastructure check skipped"
else
  run_step "Checking infrastructure" "$ROOT_DIR/scripts/check-infra.sh"
fi

if [[ "${LITETASK_SKIP_OLLAMA:-false}" == "true" ]]; then
  skip "Ollama setup skipped"
else
  run_step "Starting Docker Compose Ollama and preparing models" "$ROOT_DIR/scripts/setup-ollama.sh"

  if [[ "${LITETASK_SKIP_OLLAMA_CHECK:-false}" == "true" ]]; then
    skip "Ollama check skipped"
  else
    run_step "Checking Ollama" "$ROOT_DIR/scripts/check-ollama.sh"
  fi
fi

if [[ "${LITETASK_SKIP_SERVICES:-false}" == "true" ]]; then
  skip "Java microservices startup skipped"
else
  run_step "Starting Java microservices" "$ROOT_DIR/scripts/dev-services-up.sh"
fi

cat <<'EOF'

All LiteTask local services are up.

Useful URLs:
  Gateway:             http://localhost:8080
  Swagger UI:          http://localhost:8080/swagger-ui.html
  Nacos:               http://localhost:8848/nacos
  RabbitMQ Management: http://localhost:15672
  MailHog:             http://localhost:8025
  Ollama:              http://localhost:11434

Stop Java services:    ./scripts/dev-services-down.sh
Stop infra containers: ./scripts/dev-down.sh
Stop Ollama:           docker compose --project-directory infra -f infra/docker-compose.ollama.yml down
EOF
