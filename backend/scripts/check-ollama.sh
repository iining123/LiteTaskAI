#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

if [[ -f "$ROOT_DIR/.env" ]]; then
  set -a
  # shellcheck disable=SC1091
  source "$ROOT_DIR/.env"
  set +a
fi

OLLAMA_BASE_URL="${LITETASK_OLLAMA_BASE_URL:-http://localhost:${OLLAMA_PORT:-11434}}"
OPENAI_COMPAT_BASE_URL="${LITETASK_AI_BASE_URL:-http://localhost:${OLLAMA_PORT:-11434}/v1}"
OPENAI_COMPAT_API_KEY="${LITETASK_AI_API_KEY:-ollama-local}"
MODEL="${LITETASK_AI_CHAT_MODEL:-gemma4-e2b-128k}"
AI_SERVICE_URL="${LITETASK_AI_SERVICE_URL:-http://localhost:8084}"
REQUIRE_AI_SERVICE="${REQUIRE_AI_SERVICE:-false}"
CHECK_OPENAI_COMPAT="${CHECK_OPENAI_COMPAT:-true}"

trim_trailing_slash() {
  local value="$1"
  while [[ "$value" == */ ]]; do
    value="${value%/}"
  done
  printf '%s' "$value"
}

OLLAMA_BASE_URL="$(trim_trailing_slash "$OLLAMA_BASE_URL")"
OPENAI_COMPAT_BASE_URL="$(trim_trailing_slash "$OPENAI_COMPAT_BASE_URL")"
AI_SERVICE_URL="$(trim_trailing_slash "$AI_SERVICE_URL")"

pass() {
  printf '[OK] %s\n' "$1"
}

skip() {
  printf '[SKIP] %s\n' "$1"
}

wait_for() {
  local name="$1"
  local command="$2"
  local retries="${3:-30}"
  local delay="${4:-2}"

  for ((i = 1; i <= retries; i++)); do
    if eval "$command" >/dev/null 2>&1; then
      pass "$name"
      return 0
    fi
    sleep "$delay"
  done

  printf '[FAIL] %s\n' "$name" >&2
  return 1
}

json_escape() {
  local value="$1"
  value="${value//\\/\\\\}"
  value="${value//\"/\\\"}"
  printf '"%s"' "$value"
}

MODEL_JSON="$(json_escape "$MODEL")"

wait_for "Ollama service is reachable" \
  "curl -fsS '$OLLAMA_BASE_URL/api/tags'"

wait_for "Configured chat model exists: $MODEL" \
  "curl -fsS '$OLLAMA_BASE_URL/api/tags' | grep -E '\"name\":\"'$MODEL'(:[^\"]+)?\"'" \
  || {
    # The model is the one piece this script can't auto-fix — it has to be pulled and
    # built from the repo's Modelfile. Point the user at the provisioning script instead
    # of leaving them with a bare "[FAIL]" line.
    printf '[HINT] Run ./scripts/setup-ollama.sh to pull the base model and build %s.\n' "$MODEL" >&2
    exit 1
  }

wait_for "Ollama native chat endpoint responds" \
  "curl -fsS '$OLLAMA_BASE_URL/api/chat' -H 'Content-Type: application/json' -d '{\"model\":\"$MODEL\",\"messages\":[{\"role\":\"user\",\"content\":\"Reply ok in one word.\"}],\"stream\":false}' | grep -E '\"message\"|\"done\"'"

if [[ "$CHECK_OPENAI_COMPAT" == "true" ]]; then
  wait_for "OpenAI-compatible models endpoint responds" \
    "curl -fsS '$OPENAI_COMPAT_BASE_URL/models' -H 'Authorization: Bearer $OPENAI_COMPAT_API_KEY' | grep -E '\"object\"|\"data\"'"

  wait_for "OpenAI-compatible chat completion endpoint responds" \
    "curl -fsS '$OPENAI_COMPAT_BASE_URL/chat/completions' -H 'Authorization: Bearer $OPENAI_COMPAT_API_KEY' -H 'Content-Type: application/json' -d '{\"model\":\"$MODEL\",\"messages\":[{\"role\":\"user\",\"content\":\"Reply ok in one word.\"}],\"stream\":false}' | grep -E '\"choices\"|\"message\"'"
else
  skip "OpenAI-compatible chat completion endpoint check disabled"
fi

if curl -fsS "$AI_SERVICE_URL/actuator/health" >/dev/null 2>&1; then
  wait_for "ai-service actuator health exposes Ollama/provider metadata" \
    "curl -fsS '$AI_SERVICE_URL/actuator/health' | grep -E 'provider|ollama|healthLatencyMs|contextWindow'"
elif [[ "$REQUIRE_AI_SERVICE" == "true" ]]; then
  printf '[FAIL] ai-service actuator health is not reachable at %s\n' "$AI_SERVICE_URL" >&2
  exit 1
else
  skip "ai-service actuator health is not reachable at $AI_SERVICE_URL"
fi

printf '\nAll M13 Ollama checks passed.\n'
