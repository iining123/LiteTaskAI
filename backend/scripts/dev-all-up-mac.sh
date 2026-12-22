#!/usr/bin/env bash
# One-command macOS launcher for the complete LiteTask development stack.
#
# Differences from dev-all-up.sh:
#   - starts Docker Desktop when the daemon is not ready;
#   - invokes repository scripts through bash, so their Git executable bit is irrelevant;
#   - runs Ollama without the Linux/NVIDIA-only `gpus: all` Compose setting;
#   - locates a usable JDK (including Homebrew JDKs);
#   - provides an `ss -ltn` compatibility shim backed by macOS lsof;
#   - verifies actuator health, Ollama, Nacos, gateway routing and authentication.
#
# Optional environment overrides:
#   LITETASK_MAC_JAVA_HOME             explicit JDK home to use
#   LITETASK_MAC_STOP_LEGACY_STACK     stop conflicting docker-compose.dev.yml stack (default true)
#   LITETASK_DOCKER_WAIT_SECONDS       Docker Desktop startup timeout (default 180)
#   LITETASK_SKIP_INFRA_CHECK          skip scripts/check-infra.sh
#   LITETASK_SKIP_OLLAMA               skip Ollama and model setup
#   LITETASK_SKIP_OLLAMA_CHECK         skip scripts/check-ollama.sh
#   LITETASK_SKIP_SERVICES             skip the five Java services
#   LITETASK_SKIP_GATEWAY_SMOKE        skip scripts/smoke-gateway.sh
#   LITETASK_RUN_TESTS                 run the complete Maven test reactor (default false)
#   OLLAMA_SKIP_PULL                   do not download missing Ollama models

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OLLAMA_CONTAINER="litetask-ollama"
OLLAMA_NETWORK="litetask-backend-net"
OLLAMA_MODELFILE_HOST="$ROOT_DIR/infra/ollama/Modelfile.gemma4-e2b-128k"
OLLAMA_MODELFILE_CONTAINER="/ollama/Modelfile.gemma4-e2b-128k"
SS_SHIM_DIR=""

if [[ -f "$ROOT_DIR/.env" ]]; then
  set -a
  # shellcheck disable=SC1091
  source "$ROOT_DIR/.env"
  set +a
fi

pass() { printf '[OK]   %s\n' "$1"; }
info() { printf '[INFO] %s\n' "$1"; }
warn() { printf '[WARN] %s\n' "$1" >&2; }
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

cleanup() {
  if [[ -n "$SS_SHIM_DIR" && -d "$SS_SHIM_DIR" ]]; then
    rm -rf "$SS_SHIM_DIR"
  fi
}
trap cleanup EXIT

ensure_docker() {
  require_cmd docker
  docker compose version >/dev/null 2>&1 || fail "Docker Compose V2 is required"

  if docker info >/dev/null 2>&1; then
    pass "Docker daemon is ready"
    return
  fi

  require_cmd open
  info "Docker daemon is not ready; opening Docker Desktop"
  open -a Docker >/dev/null 2>&1 || fail "could not open Docker Desktop"

  local timeout="${LITETASK_DOCKER_WAIT_SECONDS:-180}"
  local deadline=$(( $(date +%s) + timeout ))
  while ! docker info >/dev/null 2>&1; do
    if (( $(date +%s) > deadline )); then
      fail "Docker Desktop did not become ready within ${timeout}s"
    fi
    sleep 2
  done
  pass "Docker Desktop is ready"
}

try_java_home() {
  local candidate="$1"
  if [[ -n "$candidate" && -x "$candidate/bin/java" ]]; then
    export JAVA_HOME="$candidate"
    export PATH="$JAVA_HOME/bin:$PATH"
    return 0
  fi
  return 1
}

ensure_java() {
  local candidate=""
  local brew_prefix=""

  if [[ -n "${LITETASK_MAC_JAVA_HOME:-}" ]]; then
    try_java_home "$LITETASK_MAC_JAVA_HOME" \
      || fail "LITETASK_MAC_JAVA_HOME does not contain an executable bin/java"
  elif [[ -n "${JAVA_HOME:-}" ]] && try_java_home "$JAVA_HOME"; then
    :
  elif [[ -x /usr/libexec/java_home ]] \
    && candidate="$(/usr/libexec/java_home -v 21 2>/dev/null)" \
    && try_java_home "$candidate"; then
    :
  elif command -v brew >/dev/null 2>&1 \
    && brew_prefix="$(brew --prefix openjdk@21 2>/dev/null)" \
    && try_java_home "$brew_prefix/libexec/openjdk.jdk/Contents/Home"; then
    :
  elif command -v java >/dev/null 2>&1 && java -version >/dev/null 2>&1; then
    :
  elif command -v brew >/dev/null 2>&1 \
    && brew_prefix="$(brew --prefix openjdk 2>/dev/null)" \
    && try_java_home "$brew_prefix/libexec/openjdk.jdk/Contents/Home"; then
    :
  else
    fail "Java 21+ is required; install it with: brew install openjdk@21"
  fi

  local major
  local version_line
  major="$(java -XshowSettings:properties -version 2>&1 \
    | awk -F= '/java.specification.version/ {gsub(/[[:space:]]/, "", $2); print $2; exit}')"
  major="${major#1.}"
  [[ "$major" =~ ^[0-9]+$ ]] || fail "could not determine Java major version"
  (( major >= 21 )) || fail "Java 21+ is required; detected Java $major"

  version_line="$(java -version 2>&1 | head -n 1)"
  if [[ "$major" != "21" ]]; then
    warn "project targets Java 21; continuing with $version_line"
  else
    pass "using $version_line"
  fi
}

stop_conflicting_legacy_stack() {
  local legacy_names
  legacy_names="$(docker ps --format '{{.Names}}' | awk '/^litetask-dev-/ {print}')"
  [[ -n "$legacy_names" ]] || return 0

  if [[ "${LITETASK_MAC_STOP_LEGACY_STACK:-true}" != "true" ]]; then
    printf '%s\n' "$legacy_names" >&2
    fail "the docker-compose.dev.yml stack occupies the same ports; stop it or set LITETASK_MAC_STOP_LEGACY_STACK=true"
  fi

  warn "stopping the conflicting docker-compose.dev.yml stack (bind-mounted data is preserved)"
  docker compose --project-directory "$ROOT_DIR" -f "$ROOT_DIR/docker-compose.dev.yml" \
    down --remove-orphans
}

wait_for_ollama() {
  local timeout="${1:-120}"
  local deadline=$(( $(date +%s) + timeout ))
  local health=""

  while true; do
    health="$(docker inspect --format='{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' \
      "$OLLAMA_CONTAINER" 2>/dev/null || true)"
    if [[ "$health" == "healthy" || "$health" == "running" ]] \
      && curl -fsS -m 5 "http://localhost:${OLLAMA_PORT:-11434}/api/tags" >/dev/null 2>&1; then
      pass "$OLLAMA_CONTAINER API is ready (container status: $health)"
      return
    fi
    if (( $(date +%s) > deadline )); then
      docker logs --tail 80 "$OLLAMA_CONTAINER" >&2 || true
      fail "$OLLAMA_CONTAINER did not become healthy within ${timeout}s (last status: ${health:-unknown})"
    fi
    sleep 2
  done
}

start_ollama_cpu() {
  local state=""
  mkdir -p "$ROOT_DIR/infra/data/ollama"

  if docker container inspect "$OLLAMA_CONTAINER" >/dev/null 2>&1; then
    state="$(docker inspect --format='{{.State.Status}}' "$OLLAMA_CONTAINER" 2>/dev/null || true)"
    if [[ "$state" == "running" ]]; then
      skip "$OLLAMA_CONTAINER is already running"
      docker network connect "$OLLAMA_NETWORK" "$OLLAMA_CONTAINER" >/dev/null 2>&1 || true
      wait_for_ollama
      return
    fi
    info "removing stopped $OLLAMA_CONTAINER container (model data is preserved)"
    docker rm "$OLLAMA_CONTAINER" >/dev/null
  fi

  info "starting CPU/Apple-Silicon compatible Ollama container"
  docker run -d \
    --name "$OLLAMA_CONTAINER" \
    --restart unless-stopped \
    --network "$OLLAMA_NETWORK" \
    -p "${OLLAMA_PORT:-11434}:11434" \
    -e "TZ=${TZ:-Australia/Sydney}" \
    -e "OLLAMA_KEEP_ALIVE=${OLLAMA_KEEP_ALIVE:-10m}" \
    -e "OLLAMA_FLASH_ATTENTION=${OLLAMA_FLASH_ATTENTION:-true}" \
    -e "OLLAMA_KV_CACHE_TYPE=${OLLAMA_KV_CACHE_TYPE:-q8_0}" \
    -e "OLLAMA_NUM_PARALLEL=${OLLAMA_NUM_PARALLEL:-1}" \
    -v "$ROOT_DIR/infra/data/ollama:/root/.ollama" \
    -v "$ROOT_DIR/infra/ollama:/ollama:ro" \
    --health-cmd 'ollama list >/dev/null 2>&1 || wget -qO- http://localhost:11434/api/tags >/dev/null 2>&1' \
    --health-interval 10s \
    --health-timeout 5s \
    --health-retries 30 \
    --health-start-period 20s \
    "ollama/ollama:${OLLAMA_IMAGE_TAG:-latest}" >/dev/null

  wait_for_ollama
}

model_present() {
  local needle="$1"
  docker exec "$OLLAMA_CONTAINER" ollama list 2>/dev/null \
    | awk 'NR > 1 {print $1}' \
    | grep -Fxq -e "$needle" -e "${needle}:latest" -e "${needle%:latest}" -e "${needle%:latest}:latest"
}

ensure_ollama_models() {
  local chat_tag="${LITETASK_AI_CHAT_MODEL:-gemma4-e2b-128k}"
  local embed_tag="${LITETASK_AI_EMBEDDING_MODEL:-nomic-embed-text}"
  local chat_base=""
  local skip_pull="${OLLAMA_SKIP_PULL:-false}"

  chat_base="$(awk 'tolower($1)=="from" {print $2; exit}' "$OLLAMA_MODELFILE_HOST" 2>/dev/null || true)"
  chat_base="${chat_base:-gemma4:e2b}"
  info "Ollama chat base model: $chat_base"

  if model_present "$chat_base"; then
    skip "chat base model $chat_base already present"
  elif [[ "$skip_pull" == "true" ]]; then
    skip "chat base model $chat_base missing but OLLAMA_SKIP_PULL=true"
  else
    info "pulling $chat_base (~7.2 GB on a cold cache)"
    docker exec "$OLLAMA_CONTAINER" ollama pull "$chat_base"
    pass "pulled $chat_base"
  fi

  if model_present "$chat_tag"; then
    skip "chat alias $chat_tag already present"
  else
    model_present "$chat_base" \
      || fail "cannot create $chat_tag because base model $chat_base is missing"
    docker exec "$OLLAMA_CONTAINER" ollama create "$chat_tag" -f "$OLLAMA_MODELFILE_CONTAINER"
    pass "created chat alias $chat_tag"
  fi

  if model_present "$embed_tag"; then
    skip "embedding model $embed_tag already present"
  elif [[ "$skip_pull" == "true" ]]; then
    skip "embedding model $embed_tag missing but OLLAMA_SKIP_PULL=true"
  else
    info "pulling embedding model $embed_tag (~274 MB)"
    docker exec "$OLLAMA_CONTAINER" ollama pull "$embed_tag"
    pass "pulled $embed_tag"
  fi

  printf '\nInstalled Ollama models:\n'
  docker exec "$OLLAMA_CONTAINER" ollama list
}

all_services_healthy() {
  local port
  for port in 8080 8081 8082 8083 8084; do
    curl -fsS -m 8 "http://localhost:$port/actuator/health" 2>/dev/null \
      | grep -q '"status":"UP"' || return 1
  done
  return 0
}

assert_service_ports_free() {
  local port
  local occupied=""
  for port in 8080 8081 8082 8083 8084; do
    if lsof -nP -iTCP:"$port" -sTCP:LISTEN -t >/dev/null 2>&1; then
      occupied="$occupied $port"
    fi
  done
  [[ -z "$occupied" ]] || fail "service ports already occupied:${occupied}; stop those processes before launching"
}

create_ss_shim() {
  SS_SHIM_DIR="$(mktemp -d "${TMPDIR:-/tmp}/litetask-ss.XXXXXX")"
  cat > "$SS_SHIM_DIR/ss" <<'SHIM'
#!/usr/bin/env bash
printf 'State Recv-Q Send-Q Local-Address:Port Peer-Address:Port\n'
lsof -nP -iTCP -sTCP:LISTEN 2>/dev/null \
  | awk 'NR > 1 {print "LISTEN 0 0 " $9 " *"}'
SHIM
  chmod +x "$SS_SHIM_DIR/ss"
}

wait_for_service_health() {
  local name="$1"
  local port="$2"
  local timeout="${LITETASK_STARTUP_TIMEOUT:-120}"
  local deadline=$(( $(date +%s) + timeout ))

  while true; do
    if curl -fsS -m 8 "http://localhost:$port/actuator/health" 2>/dev/null \
      | grep -q '"status":"UP"'; then
      pass "$name actuator health is UP"
      return
    fi
    if (( $(date +%s) > deadline )); then
      tail -n 80 "$ROOT_DIR/logs/$name.log" >&2 || true
      fail "$name actuator health did not become UP within ${timeout}s"
    fi
    sleep 2
  done
}

start_java_services() {
  require_cmd lsof
  require_cmd curl

  if all_services_healthy; then
    skip "all five Java services are already healthy"
    return
  fi

  assert_service_ports_free
  info "cleaning stale Nacos registrations"
  bash "$ROOT_DIR/scripts/nacos-cleanup.sh" >/dev/null 2>&1 \
    || warn "Nacos cleanup returned non-zero; continuing with startup"

  create_ss_shim
  PATH="$SS_SHIM_DIR:$PATH" LITETASK_SKIP_NACOS_CLEANUP=true \
    bash "$ROOT_DIR/scripts/dev-services-up.sh"

  wait_for_service_health identity-service 8081
  wait_for_service_health core-service 8082
  wait_for_service_health infra-service 8083
  wait_for_service_health ai-service 8084
  wait_for_service_health gateway-service 8080
}

check_ollama_stack() {
  if [[ "${LITETASK_SKIP_SERVICES:-false}" == "true" ]]; then
    bash "$ROOT_DIR/scripts/check-ollama.sh"
  else
    REQUIRE_AI_SERVICE=true bash "$ROOT_DIR/scripts/check-ollama.sh"
  fi
}

main() {
  if [[ "$(uname -s)" != "Darwin" ]]; then
    warn "this launcher is intended for macOS; continuing on $(uname -s)"
  fi

  require_cmd bash
  require_cmd awk
  require_cmd curl
  ensure_docker
  ensure_java
  stop_conflicting_legacy_stack

  cd "$ROOT_DIR"
  run_step "Starting Docker Compose infrastructure" bash "$ROOT_DIR/scripts/dev-up.sh"

  if [[ "${LITETASK_SKIP_INFRA_CHECK:-false}" == "true" ]]; then
    skip "infrastructure check skipped"
  else
    run_step "Checking infrastructure" bash "$ROOT_DIR/scripts/check-infra.sh"
  fi

  if [[ "${LITETASK_SKIP_OLLAMA:-false}" == "true" ]]; then
    skip "Ollama setup skipped"
  else
    run_step "Starting macOS-compatible Ollama" start_ollama_cpu
    run_step "Preparing Ollama models" ensure_ollama_models
  fi

  if [[ "${LITETASK_SKIP_SERVICES:-false}" == "true" ]]; then
    skip "Java microservices startup skipped"
  else
    run_step "Starting Java microservices" start_java_services
  fi

  if [[ "${LITETASK_SKIP_OLLAMA:-false}" != "true" ]]; then
    if [[ "${LITETASK_SKIP_OLLAMA_CHECK:-false}" == "true" ]]; then
      skip "Ollama check skipped"
    else
      run_step "Checking Ollama and ai-service" check_ollama_stack
    fi
  fi

  if [[ "${LITETASK_SKIP_SERVICES:-false}" != "true" ]]; then
    if [[ "${LITETASK_SKIP_GATEWAY_SMOKE:-false}" == "true" ]]; then
      skip "gateway smoke check skipped"
    else
      run_step "Running gateway end-to-end smoke" bash "$ROOT_DIR/scripts/smoke-gateway.sh"
    fi
  fi

  if [[ "${LITETASK_RUN_TESTS:-false}" == "true" ]]; then
    require_cmd mvn
    run_step "Running Maven test reactor" mvn test
  else
    skip "Maven tests not requested (set LITETASK_RUN_TESTS=true to run them)"
  fi

  cat <<'EOF'

All LiteTask macOS development services are up and verified.

Useful URLs:
  Gateway:             http://localhost:8080
  Swagger UI:          http://localhost:8080/swagger-ui.html
  Nacos:               http://localhost:8848/nacos
  RabbitMQ Management: http://localhost:15672
  MailHog:             http://localhost:8025
  Ollama:              http://localhost:11434

Stop Java services:    bash ./scripts/dev-services-down.sh
Stop infra containers: bash ./scripts/dev-down.sh
Stop Ollama:           docker stop litetask-ollama
EOF
}

main "$@"
