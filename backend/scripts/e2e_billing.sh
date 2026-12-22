#!/usr/bin/env bash
# Baseline only; see ai-orchestrator/P4_HANDOFF.md for pending fault/period scenarios.
set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BACKEND_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
COMPOSE_FILE="${BILLING_COMPOSE_FILE:-$BACKEND_DIR/docker-compose.dev.yml}"
services="$(docker compose -f "$COMPOSE_FILE" config --services)"
if ! printf '%s\n' "$services" | grep -qx billing-service; then
  echo 'Cannot run billing E2E: compose has no billing-service. P1 must deliver it first.' >&2
  exit 2
fi
: "${BILLING_E2E_TOKEN:?Set BILLING_E2E_TOKEN to a test member access token}"
: "${BILLING_E2E_WORKSPACE_ID:?Set BILLING_E2E_WORKSPACE_ID}"
: "${BILLING_E2E_PROJECT_ID:?Set BILLING_E2E_PROJECT_ID}"
# Intended for the team's isolated integration environment. Leave running for diagnosis.
docker compose -f "$COMPOSE_FILE" up -d --wait
exec "${PYTHON:-python3}" "$SCRIPT_DIR/e2e_billing.py"
