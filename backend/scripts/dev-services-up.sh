#!/usr/bin/env bash
# One-click launcher for the five LiteTask Java services.
#
# Builds the current source into all service jars, confirms the docker infra network is
# up, optionally cleans stale Nacos instances, then launches
# gateway/identity/core/infra/ai in the background. Waits for each service's listen port
# before reporting success.
#
# Logs are written to ${ROOT}/logs/<service>.log; PIDs to ${ROOT}/logs/<service>.pid so
# the companion `dev-services-down.sh` can stop them later.
#
# Environment overrides (all optional):
#   LITETASK_DISCOVERY_IP        IP each service registers under in Nacos (default 127.0.0.1)
#   LITETASK_SKIP_NACOS_CLEANUP  set to "true" to skip the pre-cleanup step
#   LITETASK_SKIP_BUILD          set to "true" to reuse existing jars (fails if any are missing)
#   LITETASK_STARTUP_TIMEOUT     seconds to wait per service before failing (default 90)
#   LITETASK_SKIP_ENV_FILE       set to "true" to keep caller-provided env from being overridden by .env

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LOG_DIR="$ROOT_DIR/logs"

if [[ "${LITETASK_SKIP_ENV_FILE:-false}" != "true" && -f "$ROOT_DIR/.env" ]]; then
  set -a
  # shellcheck disable=SC1091
  source "$ROOT_DIR/.env"
  set +a
fi

DISCOVERY_IP="${LITETASK_DISCOVERY_IP:-127.0.0.1}"
STARTUP_TIMEOUT="${LITETASK_STARTUP_TIMEOUT:-90}"

# Service table: name | port | jar relative path. Order is only loosely meaningful — Nacos
# discovery makes the gateway lazy. We start identity first so a user who tails one log can
# see the auth flow boot.
SERVICES=(
  "identity-service|8081|identity-service/target/identity-service-1.0.0-SNAPSHOT.jar"
  "core-service|8082|core-service/target/core-service-1.0.0-SNAPSHOT.jar"
  "infra-service|8083|infra-service/target/infra-service-1.0.0-SNAPSHOT.jar"
  "ai-service|8084|ai-service/target/ai-service-1.0.0-SNAPSHOT.jar"
  "gateway-service|8080|gateway-service/target/gateway-service-1.0.0-SNAPSHOT.jar"
)

pass() { printf '[OK]   %s\n' "$1"; }
info() { printf '[INFO] %s\n' "$1"; }
warn() { printf '[WARN] %s\n' "$1" >&2; }
fail() { printf '[FAIL] %s\n' "$1" >&2; exit 1; }

require_cmd() {
  command -v "$1" >/dev/null 2>&1 || fail "$1 is required but not installed"
}

require_cmd java
require_cmd docker
require_cmd ss
require_cmd curl

mkdir -p "$LOG_DIR"

# --- 1. Verify the docker infra network is up -------------------------------------------
if ! docker network inspect litetask-backend-net >/dev/null 2>&1; then
  fail "docker network litetask-backend-net not found — run ./scripts/dev-up.sh first"
fi

# Spot-check the key dependency: Nacos. If it isn't reachable the services will spin
# forever on registration retries; better to bail with a precise message.
if ! curl -fsS -m 3 http://localhost:8848/nacos >/dev/null 2>&1 \
  && ! curl -fsS -m 3 http://localhost:8848/nacos/v1/console/health/readiness >/dev/null 2>&1; then
  fail "Nacos at http://localhost:8848 is not responding — run ./scripts/dev-up.sh and wait for it to be healthy"
fi

# --- 2. Build current source (or explicitly reuse existing jars) -------------------------
missing_modules=()
service_modules=()
for entry in "${SERVICES[@]}"; do
  IFS='|' read -r name _ jar <<<"$entry"
  service_modules+=("$name")
  if [[ ! -f "$ROOT_DIR/$jar" ]]; then
    missing_modules+=("$name")
  fi
done

if [[ "${LITETASK_SKIP_BUILD:-false}" == "true" ]]; then
  if [[ ${#missing_modules[@]} -gt 0 ]]; then
    fail "missing jars: ${missing_modules[*]} (LITETASK_SKIP_BUILD=true, refusing to build)"
  fi
  info "LITETASK_SKIP_BUILD=true — reusing existing service jars"
else
  info "building current source for all five services"
  # Build in one reactor so changes in common-* and retention migrations are guaranteed
  # to land in every launched jar. -am pulls in all transitive common modules.
  (cd "$ROOT_DIR" && mvn -pl "$(IFS=','; echo "${service_modules[*]}")" -am -DskipTests -q package) \
    || fail "Maven build failed for: ${service_modules[*]}"
  pass "built current service jars"
fi

# --- 3. Refuse to launch on top of an existing instance ---------------------------------
# A second launcher would race port bindings and create duplicate Nacos registrations.
listening_ports="$(ss -ltn 2>/dev/null | awk '/:808[0-4]\b/ {print $4}' | sort -u || true)"
if [[ -n "$listening_ports" ]]; then
  warn "the following service ports are already in use:"
  printf '       %s\n' $listening_ports >&2
  fail "stop the existing services first: ./scripts/dev-services-down.sh (or pkill -f 'java -jar.*service-1.0.0')"
fi

# --- 4. Optional: clean stale Nacos instances -------------------------------------------
if [[ "${LITETASK_SKIP_NACOS_CLEANUP:-false}" != "true" ]]; then
  if [[ -x "$ROOT_DIR/scripts/nacos-cleanup.sh" ]]; then
    info "running ./scripts/nacos-cleanup.sh to drop stale instances"
    "$ROOT_DIR/scripts/nacos-cleanup.sh" >/dev/null 2>&1 || warn "nacos-cleanup.sh exited non-zero (continuing)"
  fi
fi

# --- 5. Launch the five services ---------------------------------------------------------
info "launching 5 services with LITETASK_DISCOVERY_IP=$DISCOVERY_IP"
for entry in "${SERVICES[@]}"; do
  IFS='|' read -r name port jar <<<"$entry"
  log_file="$LOG_DIR/$name.log"
  pid_file="$LOG_DIR/$name.pid"

  # Truncate previous log so a developer tailing it sees only the current boot.
  : > "$log_file"

  LITETASK_DISCOVERY_IP="$DISCOVERY_IP" nohup java -jar "$ROOT_DIR/$jar" \
    >"$log_file" 2>&1 &
  pid=$!
  echo "$pid" > "$pid_file"
  info "$name pid=$pid log=$log_file"
done

# --- 6. Wait for each service's listen port ---------------------------------------------
deadline=$(( $(date +%s) + STARTUP_TIMEOUT ))
for entry in "${SERVICES[@]}"; do
  IFS='|' read -r name port _ <<<"$entry"
  while true; do
    if ss -ltn 2>/dev/null | awk '{print $4}' | grep -Eq ":$port\$"; then
      pass "$name :$port"
      break
    fi
    if (( $(date +%s) > deadline )); then
      tail -n 20 "$LOG_DIR/$name.log" >&2 || true
      fail "$name did not bind :$port within ${STARTUP_TIMEOUT}s — see $LOG_DIR/$name.log"
    fi
    sleep 1
  done
done

# --- 7. Quick gateway smoke ---------------------------------------------------------------
info "smoking gateway aggregated OpenAPI"
all_green=true
for short in identity core infra ai gateway; do
  code="$(curl -s -o /dev/null -w '%{http_code}' -m 15 "http://localhost:8080/v3/api-docs/$short" || echo 000)"
  if [[ "$code" == "200" ]]; then
    pass "  /v3/api-docs/$short → 200"
  else
    warn "  /v3/api-docs/$short → $code"
    all_green=false
  fi
done

if [[ "$all_green" != "true" ]]; then
  warn "one or more aggregated OpenAPI endpoints failed — services started but the gateway can't reach them; check Nacos registration IPs"
fi

printf '\nAll 5 services up. Stop them with:  ./scripts/dev-services-down.sh\n'
printf 'Tail logs with:                    tail -F logs/<service>.log\n'
