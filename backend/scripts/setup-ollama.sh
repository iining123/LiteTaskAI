#!/usr/bin/env bash
# One-click Ollama setup for ai-service.
#
# Brings the litetask-ollama container up, pulls the chat base model declared in the
# Modelfile, builds the 128k-context alias the rest of the codebase references, and pulls
# the embedding model used for RAG. Idempotent: every step short-circuits when the artifact
# is already present, so re-running this is safe and cheap.
#
# After this script completes successfully, run `./scripts/check-ollama.sh` for the
# end-to-end probe.
#
# Environment overrides (all optional):
#   LITETASK_AI_CHAT_MODEL       (default: gemma4-e2b-128k)
#   LITETASK_AI_EMBEDDING_MODEL  (default: nomic-embed-text)
#   LITETASK_OLLAMA_CONTAINER    container to provision (default: litetask-ollama)
#   LITETASK_OLLAMA_EXTERNAL     true when another Compose stack already started the container
#   OLLAMA_SKIP_PULL=true        skip every `ollama pull` (CI / air-gapped use)

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
COMPOSE_FILE="$ROOT_DIR/infra/docker-compose.ollama.yml"
MODELFILE_PATH_IN_CONTAINER="/ollama/Modelfile.gemma4-e2b-128k"
MODELFILE_PATH_ON_HOST="$ROOT_DIR/infra/ollama/Modelfile.gemma4-e2b-128k"
CONTAINER="${LITETASK_OLLAMA_CONTAINER:-litetask-ollama}"
NETWORK="litetask-backend-net"

if [[ -f "$ROOT_DIR/.env" ]]; then
  set -a
  # shellcheck disable=SC1091
  source "$ROOT_DIR/.env"
  set +a
fi

CHAT_TAG="${LITETASK_AI_CHAT_MODEL:-gemma4-e2b-128k}"
EMBED_TAG="${LITETASK_AI_EMBEDDING_MODEL:-nomic-embed-text}"
SKIP_PULL="${OLLAMA_SKIP_PULL:-false}"
EXTERNAL_CONTAINER="${LITETASK_OLLAMA_EXTERNAL:-false}"

pass() { printf '[OK]   %s\n' "$1"; }
skip() { printf '[SKIP] %s\n' "$1"; }
info() { printf '[INFO] %s\n' "$1"; }
fail() { printf '[FAIL] %s\n' "$1" >&2; exit 1; }

require_cmd() {
  command -v "$1" >/dev/null 2>&1 || fail "$1 is required but not installed"
}

require_cmd docker
require_cmd awk

compose() {
  docker compose --project-directory "$ROOT_DIR/infra" -f "$COMPOSE_FILE" "$@"
}

# --- 1-2. Start Ollama unless a full-stack Compose deployment already owns it -----------
if [[ "$EXTERNAL_CONTAINER" == "true" ]]; then
  skip "Ollama container $CONTAINER is managed by the full-stack Compose deployment"
else
  # The standalone Ollama compose declares the network as external; if base infra hasn't
  # been brought up yet, dev-up.sh creates it.
  if docker network inspect "$NETWORK" >/dev/null 2>&1; then
    skip "docker network $NETWORK already exists"
  else
    info "docker network $NETWORK not found — invoking ./scripts/dev-up.sh to bring base infra up"
    "$ROOT_DIR/scripts/dev-up.sh"
  fi

  info "docker compose up -d on $COMPOSE_FILE"
  compose up -d >/dev/null
fi

# --- 3. Wait for healthy --------------------------------------------------------------
wait_healthy() {
  local container="$1"
  local retries="${2:-60}"
  local delay="${3:-2}"
  local status=""
  for ((i = 1; i <= retries; i++)); do
    status="$(docker inspect --format='{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$container" 2>/dev/null || true)"
    if [[ "$status" == "healthy" ]]; then
      pass "$container is healthy"
      return 0
    fi
    sleep "$delay"
  done
  fail "$container did not become healthy (last status: ${status:-unknown})"
}

wait_healthy "$CONTAINER"

# --- 4. Parse the chat base model from the Modelfile ----------------------------------
# Single source of truth — keeps this script in lockstep with the Modelfile even if the
# upstream tag changes. Falls back to gemma4:e2b only if the parse fails.
CHAT_BASE="$(awk 'tolower($1)=="from" {print $2; exit}' "$MODELFILE_PATH_ON_HOST" 2>/dev/null || true)"
if [[ -z "$CHAT_BASE" ]]; then
  CHAT_BASE="gemma4:e2b"
  info "could not parse FROM from Modelfile, falling back to $CHAT_BASE"
else
  info "chat base model from Modelfile: $CHAT_BASE"
fi

model_present() {
  # Match the first column of `ollama list`. Lines look like:
  #   gemma4:e2b              7fbdbf8f5e45    7.2 GB    1 hour ago
  #   gemma4-e2b-128k:latest  babac2e6b490    7.2 GB    1 hour ago
  # We match "<name>" or "<name>:latest" — Ollama appends :latest to bare names.
  local needle="$1"
  docker exec "$CONTAINER" ollama list 2>/dev/null \
    | awk 'NR>1 {print $1}' \
    | grep -Fxq -e "$needle" -e "${needle}:latest" -e "${needle%:latest}" -e "${needle%:latest}:latest"
}

# --- 5. Pull the chat base model -----------------------------------------------------
if model_present "$CHAT_BASE"; then
  skip "chat base model $CHAT_BASE already present"
elif [[ "$SKIP_PULL" == "true" ]]; then
  skip "chat base model $CHAT_BASE missing but OLLAMA_SKIP_PULL=true"
else
  info "pulling chat base model $CHAT_BASE (~7.2 GB, this is the slow step on a cold cache)"
  docker exec "$CONTAINER" ollama pull "$CHAT_BASE"
  pass "pulled $CHAT_BASE"
fi

# --- 6. Build the 128k alias from the Modelfile --------------------------------------
if model_present "$CHAT_TAG"; then
  skip "chat alias $CHAT_TAG already present"
else
  info "creating $CHAT_TAG from $MODELFILE_PATH_IN_CONTAINER (sets num_ctx=131072, temperature=0.2, top_p=0.9)"
  docker exec "$CONTAINER" ollama create "$CHAT_TAG" -f "$MODELFILE_PATH_IN_CONTAINER"
  pass "created alias $CHAT_TAG"
fi

# --- 7. Pull the embedding model -----------------------------------------------------
if model_present "$EMBED_TAG"; then
  skip "embedding model $EMBED_TAG already present"
elif [[ "$SKIP_PULL" == "true" ]]; then
  skip "embedding model $EMBED_TAG missing but OLLAMA_SKIP_PULL=true"
else
  info "pulling embedding model $EMBED_TAG (~274 MB)"
  docker exec "$CONTAINER" ollama pull "$EMBED_TAG"
  pass "pulled $EMBED_TAG"
fi

# --- 8. Final summary ----------------------------------------------------------------
printf '\nInstalled models:\n'
docker exec "$CONTAINER" ollama list

printf '\nNext step: ./scripts/check-ollama.sh  (end-to-end probe through both native and OpenAI-compatible APIs)\n'
