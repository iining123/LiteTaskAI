#!/bin/sh
set -eu

OLLAMA_HOST="${OLLAMA_HOST:-http://ollama:11434}"
CHAT_MODEL="${LITETASK_AI_CHAT_MODEL:-gemma4-e2b-128k}"
EMBEDDING_MODEL="${LITETASK_AI_EMBEDDING_MODEL:-nomic-embed-text}"
MODELFILE="${OLLAMA_MODELFILE:-/ollama/Modelfile.gemma4-e2b-128k}"
SKIP_PULL="${OLLAMA_SKIP_PULL:-false}"

export OLLAMA_HOST

log() {
  printf '[ollama-init] %s\n' "$1"
}

fail() {
  printf '[ollama-init] ERROR: %s\n' "$1" >&2
  exit 1
}

model_present() {
  ollama show "$1" >/dev/null 2>&1
}

pull_if_missing() {
  model="$1"
  purpose="$2"

  if model_present "$model"; then
    log "$purpose model already present: $model"
    return
  fi

  if [ "$SKIP_PULL" = "true" ]; then
    fail "$purpose model $model is missing and OLLAMA_SKIP_PULL=true"
  fi

  log "pulling $purpose model: $model"
  ollama pull "$model"
}

attempt=0
until ollama list >/dev/null 2>&1; do
  attempt=$((attempt + 1))
  if [ "$attempt" -ge 60 ]; then
    fail "Ollama API at $OLLAMA_HOST did not become ready"
  fi
  sleep 2
done

CHAT_BASE="$(awk 'tolower($1) == "from" { print $2; exit }' "$MODELFILE")"
[ -n "$CHAT_BASE" ] || fail "could not read the base model from $MODELFILE"

pull_if_missing "$CHAT_BASE" "chat base"

if model_present "$CHAT_MODEL"; then
  log "chat model already present: $CHAT_MODEL"
else
  log "creating chat model $CHAT_MODEL from $MODELFILE"
  ollama create "$CHAT_MODEL" -f "$MODELFILE"
fi

pull_if_missing "$EMBEDDING_MODEL" "embedding"

log "required models are ready"
ollama list
