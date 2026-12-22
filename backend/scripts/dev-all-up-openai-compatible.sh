#!/usr/bin/env bash
# One-command local development launcher that uses an external OpenAI-compatible
# chat API instead of starting Ollama or pulling local models.
#
# Prompts for:
#   LITETASK_AI_BASE_URL      OpenAI-compatible base URL, e.g. https://api.example.com/v1
#   LITETASK_AI_API_KEY       Bearer token for the provider
#   LITETASK_AI_CHAT_MODEL    Chat model name understood by the provider
#
# Environment overrides (all optional):
#   LITETASK_SKIP_INFRA_CHECK=true      skip ./scripts/check-infra.sh
#   LITETASK_SKIP_SERVICES=true         skip gateway/identity/core/infra/ai startup
#   LITETASK_AI_COMPLETIONS_PATH        default /chat/completions
#   LITETASK_AI_PROVIDER                default openai-compatible
#   LITETASK_AI_PROFILE                 default dev-openai-compatible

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

trim_trailing_slash() {
  local value="$1"
  while [[ "$value" == */ ]]; do
    value="${value%/}"
  done
  printf '%s' "$value"
}

prompt_required() {
  local prompt="$1"
  local default_value="${2:-}"
  local secret="${3:-false}"
  local value

  while true; do
    if [[ "$secret" == "true" ]]; then
      if [[ -n "$default_value" ]]; then
        printf '%s [press Enter to keep existing value]: ' "$prompt" >&2
      else
        printf '%s: ' "$prompt" >&2
      fi
      IFS= read -r -s value
      printf '\n' >&2
    else
      if [[ -n "$default_value" ]]; then
        printf '%s [%s]: ' "$prompt" "$default_value" >&2
      else
        printf '%s: ' "$prompt" >&2
      fi
      IFS= read -r value
    fi

    if [[ -z "$value" ]]; then
      value="$default_value"
    fi

    if [[ -n "$value" ]]; then
      printf '%s' "$value"
      return 0
    fi

    printf '[FAIL] value is required\n' >&2
  done
}

require_cmd bash
require_cmd docker
docker compose version >/dev/null 2>&1 || fail "Docker Compose V2 is required"

cd "$ROOT_DIR"

info "This launcher will not start Ollama or pull Gemma models."
AI_BASE_URL="$(prompt_required "OpenAI-compatible base URL" "${LITETASK_AI_BASE_URL:-}")"
AI_API_KEY="$(prompt_required "API key" "${LITETASK_AI_API_KEY:-}" true)"
AI_CHAT_MODEL="$(prompt_required "Chat model" "${LITETASK_AI_CHAT_MODEL:-}")"

AI_BASE_URL="$(trim_trailing_slash "$AI_BASE_URL")"

export SPRING_PROFILES_ACTIVE="${SPRING_PROFILES_ACTIVE:-dev}"
export LITETASK_AI_PROVIDER="${LITETASK_AI_PROVIDER:-openai-compatible}"
export LITETASK_AI_PROFILE="${LITETASK_AI_PROFILE:-dev-openai-compatible}"
export LITETASK_AI_MODEL_CHAT="openai"
export LITETASK_AI_BASE_URL="$AI_BASE_URL"
export LITETASK_AI_API_KEY="$AI_API_KEY"
export LITETASK_AI_CHAT_MODEL="$AI_CHAT_MODEL"
export LITETASK_AI_COMPLETIONS_PATH="${LITETASK_AI_COMPLETIONS_PATH:-/chat/completions}"
export LITETASK_SKIP_ENV_FILE=true

run_step "Starting Docker Compose infrastructure" "$ROOT_DIR/scripts/dev-up.sh"

if [[ "${LITETASK_SKIP_INFRA_CHECK:-false}" == "true" ]]; then
  skip "infrastructure check skipped"
else
  run_step "Checking infrastructure" "$ROOT_DIR/scripts/check-infra.sh"
fi

skip "Ollama setup skipped (external OpenAI-compatible API selected)"
skip "Ollama check skipped"

if [[ "${LITETASK_SKIP_SERVICES:-false}" == "true" ]]; then
  skip "Java microservices startup skipped"
else
  run_step "Starting Java microservices" "$ROOT_DIR/scripts/dev-services-up.sh"
fi

cat <<EOF

All LiteTask local services are up.

AI provider:
  Provider:            $LITETASK_AI_PROVIDER
  Base URL:            $LITETASK_AI_BASE_URL
  Chat model:          $LITETASK_AI_CHAT_MODEL
  Completions path:    $LITETASK_AI_COMPLETIONS_PATH

Useful URLs:
  Gateway:             http://localhost:8080
  Swagger UI:          http://localhost:8080/swagger-ui.html
  Nacos:               http://localhost:8848/nacos
  RabbitMQ Management: http://localhost:15672
  MailHog:             http://localhost:8025

Stop Java services:    ./scripts/dev-services-down.sh
Stop infra containers: ./scripts/dev-down.sh
EOF
