#!/usr/bin/env bash
# Official OpenAI preset for the generic OpenAI-compatible API launcher.

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ENV_FILE="${1:-${LITETASK_OPENAI_ENV_FILE:-$ROOT_DIR/.env.openai}}"

export LITETASK_AI_API_DEFAULT_PROVIDER="openai"
export LITETASK_AI_API_DEFAULT_PROFILE="openai-api"
export LITETASK_AI_API_DEFAULT_BASE_URL="https://api.openai.com"
export LITETASK_AI_API_DEFAULT_COMPLETIONS_PATH="/v1/chat/completions"
export LITETASK_AI_API_DEFAULT_EMBEDDINGS_PATH="/v1/embeddings"
export LITETASK_AI_API_DEFAULT_EMBEDDING_MODE="api"
export LITETASK_AI_API_DEFAULT_EMBEDDING_MODEL="text-embedding-3-small"

exec "$ROOT_DIR/scripts/docker-all-up-ai-api.sh" "$ENV_FILE"
