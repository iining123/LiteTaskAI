#!/usr/bin/env bash
# Build and start LiteTask with an OpenAI-compatible third-party chat API.
# Endpoint paths and the RAG embedding provider are selected entirely from an env file.
#
# Usage:
#   cp .env.ai-api.example .env.ai-api
#   ./scripts/docker-all-up-ai-api.sh
#   ./scripts/docker-all-up-ai-api.sh path/to/provider.env

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ENV_FILE="${1:-${LITETASK_AI_API_ENV_FILE:-$ROOT_DIR/.env.ai-api}}"
DEPLOYMENT="${LITETASK_DEPLOYMENT:-dev}"

if [[ "$ENV_FILE" != /* ]]; then
  ENV_FILE="$ROOT_DIR/$ENV_FILE"
fi

fail() { printf '[FAIL] %s\n' "$1" >&2; exit 1; }
pass() { printf '[OK]   %s\n' "$1"; }

[[ -r "$ENV_FILE" ]] || fail "AI API env file is not readable: $ENV_FILE"

set -a
# shellcheck disable=SC1090
source "$ENV_FILE"
set +a

DEFAULT_PROVIDER="${LITETASK_AI_API_DEFAULT_PROVIDER:-openai-compatible}"
DEFAULT_PROFILE="${LITETASK_AI_API_DEFAULT_PROFILE:-third-party-api}"
DEFAULT_BASE_URL="${LITETASK_AI_API_DEFAULT_BASE_URL:-}"
DEFAULT_COMPLETIONS_PATH="${LITETASK_AI_API_DEFAULT_COMPLETIONS_PATH:-/v1/chat/completions}"
DEFAULT_EMBEDDINGS_PATH="${LITETASK_AI_API_DEFAULT_EMBEDDINGS_PATH:-/v1/embeddings}"
DEFAULT_EMBEDDING_MODE="${LITETASK_AI_API_DEFAULT_EMBEDDING_MODE:-api}"
DEFAULT_EMBEDDING_MODEL="${LITETASK_AI_API_DEFAULT_EMBEDDING_MODEL:-}"

API_PROVIDER="${AI_API_PROVIDER:-${LITETASK_AI_PROVIDER:-$DEFAULT_PROVIDER}}"
API_PROFILE="${AI_API_PROFILE:-${LITETASK_AI_PROFILE:-$DEFAULT_PROFILE}}"
API_KEY="${AI_API_KEY:-${OPENAI_API_KEY:-${LITETASK_AI_API_KEY:-}}}"
API_BASE_URL="${AI_API_BASE_URL:-${OPENAI_BASE_URL:-${LITETASK_AI_BASE_URL:-$DEFAULT_BASE_URL}}}"
API_CHAT_MODEL="${AI_API_CHAT_MODEL:-${OPENAI_CHAT_MODEL:-${LITETASK_AI_CHAT_MODEL:-}}}"
API_COMPLETIONS_PATH="${AI_API_COMPLETIONS_PATH:-${LITETASK_AI_COMPLETIONS_PATH:-$DEFAULT_COMPLETIONS_PATH}}"
EMBEDDING_MODE="${LITETASK_AI_API_EMBEDDING_MODE:-${AI_API_EMBEDDING_MODE:-$DEFAULT_EMBEDDING_MODE}}"
API_EMBEDDING_MODEL="${AI_API_EMBEDDING_MODEL:-${OPENAI_EMBEDDING_MODEL:-${LITETASK_AI_EMBEDDING_MODEL:-$DEFAULT_EMBEDDING_MODEL}}}"
API_EMBEDDINGS_PATH="${AI_API_EMBEDDINGS_PATH:-${LITETASK_AI_EMBEDDINGS_PATH:-$DEFAULT_EMBEDDINGS_PATH}}"
EMBEDDING_DIMENSIONS="${AI_API_EMBEDDING_DIMENSIONS:-${OPENAI_EMBEDDING_DIMENSIONS:-${LITETASK_AI_EMBEDDING_DIMENSIONS:-768}}}"

[[ -n "$API_PROVIDER" ]] || fail "AI_API_PROVIDER is required in $ENV_FILE"
[[ -n "$API_KEY" ]] || fail "AI_API_KEY (or OPENAI_API_KEY) is required in $ENV_FILE"
[[ -n "$API_BASE_URL" ]] || fail "AI_API_BASE_URL is required in $ENV_FILE"
[[ -n "$API_CHAT_MODEL" ]] || fail "AI_API_CHAT_MODEL is required in $ENV_FILE"
[[ "$API_BASE_URL" == http://* || "$API_BASE_URL" == https://* ]] \
  || fail "AI_API_BASE_URL must start with http:// or https://"
[[ "$API_COMPLETIONS_PATH" == /* ]] \
  || fail "AI_API_COMPLETIONS_PATH must start with /"
[[ "$API_EMBEDDINGS_PATH" == /* ]] \
  || fail "AI_API_EMBEDDINGS_PATH must start with /"
[[ "$EMBEDDING_DIMENSIONS" =~ ^[0-9]+$ ]] \
  || fail "AI_API_EMBEDDING_DIMENSIONS must be an integer"
[[ "$EMBEDDING_DIMENSIONS" == "768" ]] \
  || fail "AI_API_EMBEDDING_DIMENSIONS must be 768 for the current VECTOR(768) schema"

while [[ "$API_BASE_URL" == */ ]]; do
  API_BASE_URL="${API_BASE_URL%/}"
done

export LITETASK_AI_PROVIDER="$API_PROVIDER"
export LITETASK_AI_PROFILE="$API_PROFILE"
export LITETASK_AI_MODEL_CHAT="openai"
export LITETASK_AI_BASE_URL="$API_BASE_URL"
export LITETASK_AI_API_KEY="$API_KEY"
export LITETASK_AI_CHAT_MODEL="$API_CHAT_MODEL"
export LITETASK_AI_COMPLETIONS_PATH="$API_COMPLETIONS_PATH"
export LITETASK_AI_EMBEDDING_DIMENSIONS="$EMBEDDING_DIMENSIONS"
export LITETASK_ENV_FILE="$ENV_FILE"

case "$EMBEDDING_MODE" in
  api)
    [[ -n "$API_EMBEDDING_MODEL" ]] \
      || fail "AI_API_EMBEDDING_MODEL is required when AI_API_EMBEDDING_MODE=api"
    export LITETASK_AI_MODEL_EMBEDDING="openai"
    export LITETASK_AI_EMBEDDING_MODEL="$API_EMBEDDING_MODEL"
    export LITETASK_AI_EMBEDDINGS_PATH="$API_EMBEDDINGS_PATH"
    export LITETASK_SKIP_OLLAMA=true
    if [[ "$DEPLOYMENT" == "dev" ]]; then
      export LITETASK_COMPOSE_OVERRIDE_FILE="$ROOT_DIR/docker-compose.ai-api.yml"
    fi
    ;;
  ollama)
    export LITETASK_AI_MODEL_EMBEDDING="ollama"
    export LITETASK_AI_EMBEDDING_MODEL="${OLLAMA_EMBEDDING_MODEL:-nomic-embed-text}"
    export LITETASK_OLLAMA_BASE_URL="${OLLAMA_BASE_URL:-${LITETASK_OLLAMA_BASE_URL:-http://ollama:11434}}"
    export LITETASK_SKIP_OLLAMA=false
    ;;
  *)
    fail "AI_API_EMBEDDING_MODE must be api or ollama, got: $EMBEDDING_MODE"
    ;;
esac

pass "loaded $API_PROVIDER configuration from $ENV_FILE"
printf '[INFO] API base URL: %s\n' "$LITETASK_AI_BASE_URL"
printf '[INFO] Chat model/path: %s %s\n' \
  "$LITETASK_AI_CHAT_MODEL" "$LITETASK_AI_COMPLETIONS_PATH"
printf '[INFO] Embedding mode/model: %s %s (%s dimensions)\n' \
  "$EMBEDDING_MODE" "$LITETASK_AI_EMBEDDING_MODEL" "$LITETASK_AI_EMBEDDING_DIMENSIONS"

exec "$ROOT_DIR/scripts/docker-all-up.sh" "$DEPLOYMENT"
