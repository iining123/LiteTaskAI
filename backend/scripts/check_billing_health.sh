#!/usr/bin/env bash
# Billing alerts (billing spec v1.1 5.4): checks both usage paths and the expiry review.
#
#   scripts/check_billing_health.sh             # print the counters; exit 1 if any alert fires
#
# Run it from cron every 5 minutes. Set ALERT_WEBHOOK_URL to also POST {"text": ...} to a chat
# webhook when an alert fires. EXPIRED_24H_LIMIT (default 20) is the expired-hold count per day
# above which the expiry review is considered busy enough to look at.
#
# Like trace_request.sh, the calls run inside the ai-orchestrator container by default, which
# reaches both services on the compose network. Set ORCH_URL and BILLING_URL to call them from
# this machine instead.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
COMPOSE_FILE="${COMPOSE_FILE:-$ROOT_DIR/docker-compose.dev.yml}"

read -r -d '' CHECK <<'PY' || true
import json, os, sys, urllib.error, urllib.request

orch = os.environ.get("ORCH_URL", "http://127.0.0.1:8000").rstrip("/")
billing = os.environ.get("BILLING_URL", "http://billing-service:8085").rstrip("/")
expired_limit = int(os.environ.get("EXPIRED_24H_LIMIT", "20"))


def get(url):
    try:
        with urllib.request.urlopen(url, timeout=10) as response:
            return json.load(response), None
    except (urllib.error.URLError, OSError, ValueError) as error:
        return None, str(error)


alerts = []
outbox, error = get(f"{orch}/internal/v1/debug/outbox")
if error:
    alerts.append(f"orchestrator unreachable: {error}")
else:
    oldest = outbox["oldestPendingSeconds"]
    print(f"orchestrator outbox: {outbox['pending']} unsent" + (f", oldest {oldest}s" if oldest is not None else ""))
    if (outbox["oldestPendingSeconds"] or 0) > 300:
        alerts.append(f"usage events unsent for over 5 minutes ({outbox['pending']} waiting): "
                      "both delivery paths are failing")

health, error = get(f"{billing}/internal/v1/health/settlement")
if error:
    alerts.append(f"billing unreachable: {error}")
else:
    print("billing: " + ", ".join(f"{key}={value}" for key, value in health.items()))
    if health["deadLetters"]:
        alerts.append(f"{health['deadLetters']} usage events in the dead-letter queue")
    if health["unverifiable"]:
        alerts.append(f"{health['unverifiable']} expired holds could not be verified (possible lost usage)")
    if health["reviewsOverdue"]:
        alerts.append(f"{health['reviewsOverdue']} expiry reviews pending for over an hour")
    if health["unappliedEvents"]:
        alerts.append(f"{health['unappliedEvents']} ledger entries not applied to quota")
    if health["expiredLast24h"] > expired_limit:
        alerts.append(f"{health['expiredLast24h']} holds expired in 24h (limit {expired_limit})")

for alert in alerts:
    print(f"ALERT {alert}")
webhook = os.environ.get("ALERT_WEBHOOK_URL")
if alerts and webhook:
    body = json.dumps({"text": "LiteTask billing alert\n" + "\n".join(alerts)}).encode()
    request = urllib.request.Request(webhook, data=body, headers={"Content-Type": "application/json"})
    try:
        urllib.request.urlopen(request, timeout=10).close()
    except (urllib.error.URLError, OSError) as error:
        print(f"! webhook failed: {error}", file=sys.stderr)
sys.exit(1 if alerts else 0)
PY

if [[ -n "${ORCH_URL:-}" || -n "${BILLING_URL:-}" ]]; then
  python3 -c "$CHECK"
else
  docker compose -f "$COMPOSE_FILE" exec -T \
    -e EXPIRED_24H_LIMIT="${EXPIRED_24H_LIMIT:-20}" -e ALERT_WEBHOOK_URL="${ALERT_WEBHOOK_URL:-}" \
    ai-orchestrator python -c "$CHECK"
fi
