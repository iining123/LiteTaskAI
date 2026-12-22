#!/usr/bin/env bash
# Deregister all stale LiteTask instances from local Nacos.
#
# WSL2 / Docker Desktop / multi-NIC hosts often pick the wrong IP at Spring Cloud
# Nacos auto-detection time (e.g. host-only 172.x, the stale 10.255.255.254 from a
# crashed previous run). Restarting the service does NOT remove the old instance —
# Nacos keeps it for the full healthcheck-fail window. The gateway then load-balances
# to an unreachable IP and `/v3/api-docs/{service}` requests time out.
#
# This script enumerates every instance under each LiteTask service in Nacos and
# deregisters it, looping a few times so it wins the race against a still-running
# client that re-publishes its ephemeral instance within seconds. Run it BEFORE
# restarting the services. After deregistering, set LITETASK_DISCOVERY_IP to a
# reachable address (default 127.0.0.1) and bring the services up again.

set -euo pipefail

NACOS_BASE="${NACOS_BASE_URL:-http://localhost:8848}"
NACOS_USER="${NACOS_USER:-nacos}"
NACOS_PASS="${NACOS_PASS:-nacos}"
NACOS_GROUP="${NACOS_GROUP:-DEFAULT_GROUP}"
MAX_TRIES="${NACOS_CLEANUP_MAX_TRIES:-5}"
SLEEP_SECS="${NACOS_CLEANUP_SLEEP:-1}"
SERVICES=(gateway-service identity-service core-service infra-service ai-service)

if ! command -v curl >/dev/null 2>&1; then
  echo "[FAIL] curl is required" >&2
  exit 1
fi
if ! command -v jq >/dev/null 2>&1; then
  echo "[WARN] jq not found — falling back to grep parsing (less reliable)"
fi

echo "[INFO] Talking to Nacos at $NACOS_BASE (group=$NACOS_GROUP, max-tries=$MAX_TRIES)"

# Nacos 2.x optionally requires login; ignore failure for 1.x with auth disabled.
TOKEN=""
LOGIN_RESPONSE=$(curl -fsS -X POST \
  --data-urlencode "username=$NACOS_USER" \
  --data-urlencode "password=$NACOS_PASS" \
  "$NACOS_BASE/nacos/v1/auth/login" 2>/dev/null || true)
if [[ -n "$LOGIN_RESPONSE" ]]; then
  if command -v jq >/dev/null 2>&1; then
    TOKEN=$(echo "$LOGIN_RESPONSE" | jq -r '.accessToken // empty')
  else
    TOKEN=$(echo "$LOGIN_RESPONSE" | grep -oE '"accessToken":"[^"]+"' | sed 's/.*:"//;s/"$//')
  fi
fi

auth_query() {
  if [[ -n "$TOKEN" ]]; then printf "accessToken=%s" "$TOKEN"; fi
}

# Echo the list of "ip|port|cluster|ephemeral" lines currently registered for $1.
list_instances() {
  local svc="$1"
  local url="$NACOS_BASE/nacos/v1/ns/instance/list?serviceName=$svc&groupName=$NACOS_GROUP&healthyOnly=false"
  if [[ -n "$TOKEN" ]]; then url="$url&$(auth_query)"; fi

  local response
  response=$(curl -fsS "$url" 2>/dev/null || echo "")
  if [[ -z "$response" ]]; then
    echo ""
    return
  fi

  if command -v jq >/dev/null 2>&1; then
    echo "$response" | jq -r '.hosts[]? | "\(.ip)|\(.port)|\(.clusterName // "DEFAULT")|\(.ephemeral // true)"'
  else
    # grep returns exit 1 on no match; under `pipefail` that would fail the
    # command substitution and, with `set -e`, abort the script — even though
    # "no instances" is the normal, successful case. Append `|| true` so an
    # empty hosts list yields an empty string with exit 0.
    echo "$response" | grep -oE '"ip":"[^"]*","port":[0-9]+' \
      | sed 's/"ip":"//;s/","port":/|/' | awk -F'|' '{print $1"|"$2"|DEFAULT|true"}' || true
  fi
}

# Delete one instance. Returns 0 on success.
delete_instance() {
  local svc="$1" ip="$2" port="$3" cluster="$4" ephemeral="$5"
  local del_url="$NACOS_BASE/nacos/v1/ns/instance?serviceName=$svc&groupName=$NACOS_GROUP&ip=$ip&port=$port&clusterName=$cluster&ephemeral=$ephemeral"
  if [[ -n "$TOKEN" ]]; then del_url="$del_url&$(auth_query)"; fi
  curl -fsS -X DELETE "$del_url" >/dev/null 2>&1
}

overall_rc=0
for svc in "${SERVICES[@]}"; do
  echo "[INFO] === $svc ==="

  remaining=""
  for ((try=1; try<=MAX_TRIES; try++)); do
    instances=$(list_instances "$svc")
    if [[ -z "$instances" ]]; then
      remaining=""
      break
    fi

    while IFS='|' read -r ip port cluster ephemeral; do
      [[ -z "${ip:-}" ]] && continue
      echo "[INFO]   try $try: deregistering $ip:$port (cluster=$cluster, ephemeral=$ephemeral)"
      if ! delete_instance "$svc" "$ip" "$port" "$cluster" "$ephemeral"; then
        echo "[WARN]     deregister call failed for $ip:$port"
      fi
    done <<< "$instances"

    # Give Nacos a moment to settle, then re-check.
    sleep "$SLEEP_SECS"
    remaining=$(list_instances "$svc")
    if [[ -z "$remaining" ]]; then
      break
    fi
  done

  if [[ -z "$remaining" ]]; then
    echo "[OK]   $svc cleared"
  else
    count=$(echo "$remaining" | grep -c . || true)
    echo "[WARN] $svc still has $count instance(s) after $MAX_TRIES tries — a service process is likely still running and re-registering. Stop it first, then re-run this script."
    remaining_ips=$(echo "$remaining" | awk -F'|' '{print "       - "$1":"$2}')
    echo "$remaining_ips"
    overall_rc=1
  fi
done

if [[ "$overall_rc" -ne 0 ]]; then
  echo "[FAIL] Some services still had live instances — see warnings above."
  exit "$overall_rc"
fi

echo "[OK]   All LiteTask services cleared from Nacos."
echo "[INFO] Restart your services with LITETASK_DISCOVERY_IP set to the IP"
echo "[INFO] you want them to register under (default 127.0.0.1)."
