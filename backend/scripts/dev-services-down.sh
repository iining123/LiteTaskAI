#!/usr/bin/env bash
# Stop the five LiteTask services started by dev-services-up.sh.
#
# Reads PIDs from logs/<service>.pid, sends SIGTERM, waits up to 15s for graceful
# shutdown, then SIGKILL. Removes pid files. Leaves logs on disk for inspection.
# Idempotent: missing pid files or already-gone processes are no-ops.

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LOG_DIR="$ROOT_DIR/logs"
GRACE_SECONDS="${LITETASK_STOP_GRACE:-15}"

SERVICES=(gateway-service ai-service infra-service core-service identity-service)

pass() { printf '[OK]   %s\n' "$1"; }
info() { printf '[INFO] %s\n' "$1"; }
skip() { printf '[SKIP] %s\n' "$1"; }

stop_service() {
  local name="$1"
  local pid_file="$LOG_DIR/$name.pid"

  if [[ ! -f "$pid_file" ]]; then
    skip "$name (no pid file at $pid_file)"
    return 0
  fi

  local pid
  pid="$(cat "$pid_file" 2>/dev/null || true)"
  rm -f "$pid_file"

  if [[ -z "$pid" || ! "$pid" =~ ^[0-9]+$ ]]; then
    skip "$name (pid file empty/invalid)"
    return 0
  fi

  if ! kill -0 "$pid" 2>/dev/null; then
    skip "$name (pid $pid already gone)"
    return 0
  fi

  info "stopping $name pid=$pid (SIGTERM, up to ${GRACE_SECONDS}s)"
  kill -TERM "$pid" 2>/dev/null || true

  local deadline=$(( $(date +%s) + GRACE_SECONDS ))
  while kill -0 "$pid" 2>/dev/null; do
    if (( $(date +%s) > deadline )); then
      info "$name did not exit in ${GRACE_SECONDS}s, sending SIGKILL"
      kill -KILL "$pid" 2>/dev/null || true
      sleep 1
      break
    fi
    sleep 1
  done

  if kill -0 "$pid" 2>/dev/null; then
    printf '[FAIL] %s pid=%s still alive after SIGKILL\n' "$name" "$pid" >&2
    return 1
  fi
  pass "$name stopped"
}

# Stop the gateway first so /api/v1/* stops accepting new traffic before backend services
# go away. The rest don't have ordering constraints.
for svc in "${SERVICES[@]}"; do
  stop_service "$svc"
done

# Final sanity check: warn (do not fail) if any LiteTask service port is still listening,
# in case the user launched something outside this script.
stragglers="$(ss -ltn 2>/dev/null | awk '/:808[0-4]\b/ {print $4}' | sort -u || true)"
if [[ -n "$stragglers" ]]; then
  printf '[WARN] the following service ports are still in use after teardown:\n' >&2
  printf '       %s\n' $stragglers >&2
  printf '[WARN] something other than dev-services-up.sh is bound there — kill it manually.\n' >&2
fi

printf '\nLogs preserved under %s/<service>.log\n' "$LOG_DIR"
