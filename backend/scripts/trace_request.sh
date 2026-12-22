#!/usr/bin/env bash
# Show one AI request's path through the orchestrator and billing (billing spec 5.3).
#
#   scripts/trace_request.sh <requestId>          # by request id
#   scripts/trace_request.sh --trace <traceId>    # by X-Trace-Id
#
# Both services expose GET /internal/v1/debug/events, which is not routed through the gateway.
# By default the calls run inside the ai-orchestrator container, which reaches both services on
# the compose network. Set ORCH_URL and BILLING_URL to call them from this machine instead.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
COMPOSE_FILE="${COMPOSE_FILE:-$ROOT_DIR/docker-compose.dev.yml}"

if [[ $# -eq 2 && "$1" == "--trace" ]]; then
  QUERY="trace_id=$2"
elif [[ $# -eq 1 && "$1" != -* ]]; then
  QUERY="request_id=$1"
else
  echo "usage: $0 <requestId> | --trace <traceId>" >&2
  exit 2
fi

read -r -d '' MERGE <<'PY' || true
import json, os, sys, urllib.error, urllib.request

query = sys.argv[1]
sources = {
    "ai-orchestrator": os.environ.get("ORCH_URL", "http://127.0.0.1:8000"),
    "billing-service": os.environ.get("BILLING_URL", "http://billing-service:8085"),
}
events, problems = [], []
for name, base in sources.items():
    url = f"{base.rstrip('/')}/internal/v1/debug/events?{query}"
    try:
        with urllib.request.urlopen(url, timeout=5) as response:
            events += json.load(response)["items"]
    except (urllib.error.URLError, OSError, ValueError, KeyError) as error:
        problems.append(f"{name}: {error}")

events.sort(key=lambda e: (e["occurred_at"], e["service"], e["id"]))
for e in events:
    detail = json.dumps(e.get("detail") or {}, ensure_ascii=False, separators=(",", ":"))
    latency = f" {e['latency_ms']}ms" if e.get("latency_ms") is not None else ""
    print(f"{e['occurred_at']}  {e['service']:<16} {e['point']:<30} {e['outcome']:<14}{latency}  {detail}")
if not events:
    print("No integration events found.")
for problem in problems:
    print(f"! could not read {problem}", file=sys.stderr)
sys.exit(1 if problems else 0)
PY

if [[ -n "${ORCH_URL:-}" || -n "${BILLING_URL:-}" ]]; then
  python3 -c "$MERGE" "$QUERY"
else
  docker compose -f "$COMPOSE_FILE" exec -T ai-orchestrator python -c "$MERGE" "$QUERY"
fi
