#!/usr/bin/env bash
# End-to-end smoke against the running 5-service stack.
#
# Used by CI (./.github/workflows/production-ci-cd.yml smoke job) and by developers reproducing CI
# failures locally. Exits non-zero with a single [FAIL] line on the first mismatch, so the
# CI log immediately points at the broken contract.
#
# Required state before invocation:
#   - infra containers up (./scripts/dev-up.sh)
#   - 5 services launched (./scripts/dev-services-up.sh)
#
# Checks:
#   1. Nacos lists all 5 services as healthy.
#   2. Aggregated OpenAPI through gateway returns 200 + "openapi": for all 5 short names.
#   3. End-to-end auth: register/login → /users/me (gateway -> core) and
#      /notifications (gateway -> infra) both 200.
#
# Environment overrides:
#   GATEWAY_URL        default http://localhost:8080
#   NACOS_URL          default http://localhost:8848
#   NACOS_WAIT_SECONDS default 90

set -euo pipefail

GATEWAY_URL="${GATEWAY_URL:-http://localhost:8080}"
NACOS_URL="${NACOS_URL:-http://localhost:8848}"
NACOS_WAIT="${NACOS_WAIT_SECONDS:-90}"
SERVICES=(gateway-service identity-service core-service infra-service ai-service)
OPENAPI_SHORT_NAMES=(identity core infra ai gateway)

pass() { printf '[OK]   %s\n' "$1"; }
info() { printf '[INFO] %s\n' "$1"; }
fail() { printf '[FAIL] %s\n' "$1" >&2; exit 1; }

# --- 1. Wait for Nacos to consider every service healthy ---------------------------------
info "waiting up to ${NACOS_WAIT}s for all 5 services to register healthy in Nacos"
deadline=$(( $(date +%s) + NACOS_WAIT ))
while true; do
  all_healthy=true
  for svc in "${SERVICES[@]}"; do
    body="$(curl -fsS -m 5 "$NACOS_URL/nacos/v1/ns/instance/list?serviceName=$svc&healthyOnly=true" 2>/dev/null || echo '')"
    # Look for at least one `"healthy":true` host in the response.
    if [[ -z "$body" ]] || ! echo "$body" | grep -q '"healthy":true'; then
      all_healthy=false
      break
    fi
  done
  if $all_healthy; then
    pass "all 5 services registered healthy"
    break
  fi
  if (( $(date +%s) > deadline )); then
    info "Nacos state at timeout:"
    for svc in "${SERVICES[@]}"; do
      body="$(curl -fsS -m 5 "$NACOS_URL/nacos/v1/ns/instance/list?serviceName=$svc&healthyOnly=false" 2>/dev/null || echo '{}')"
      printf '       %-18s %s\n' "$svc" "$body"
    done
    fail "Nacos did not show all 5 services healthy within ${NACOS_WAIT}s"
  fi
  sleep 2
done

# --- 2. Aggregated OpenAPI through Gateway -----------------------------------------------
info "checking aggregated OpenAPI through $GATEWAY_URL"
for short in "${OPENAPI_SHORT_NAMES[@]}"; do
  resp="$(curl -s -m 15 -w '\n__HTTP__%{http_code}' "$GATEWAY_URL/v3/api-docs/$short" || echo '__HTTP__000')"
  code="$(printf '%s' "$resp" | tail -n1 | sed 's/__HTTP__//')"
  body="$(printf '%s' "$resp" | sed '$d')"
  if [[ "$code" != "200" ]]; then
    fail "$GATEWAY_URL/v3/api-docs/$short returned $code"
  fi
  if ! printf '%s' "$body" | grep -q '"openapi"'; then
    fail "$GATEWAY_URL/v3/api-docs/$short returned 200 but body lacks \"openapi\" field — empty/wrong document"
  fi
  pass "/v3/api-docs/$short → 200"
done

# --- 3. End-to-end auth + gateway routing through core + infra ---------------------------
info "registering throwaway user + exercising gateway -> core and gateway -> infra routes"
email="smoke_$(date +%s)_$$@litetask.local"
password="Secret1234!"

reg_body="$(printf '{"email":"%s","password":"%s","displayName":"CI Smoke"}' "$email" "$password")"
reg_code="$(curl -s -o /tmp/smoke-register.out -w '%{http_code}' -m 15 -X POST "$GATEWAY_URL/api/v1/auth/register" \
  -H 'Content-Type: application/json' -d "$reg_body")"
if [[ "$reg_code" != "200" ]]; then
  cat /tmp/smoke-register.out >&2 || true
  fail "register returned $reg_code"
fi
pass "register → 200"

login_body="$(printf '{"email":"%s","password":"%s"}' "$email" "$password")"
login_resp="$(curl -fsS -m 15 -X POST "$GATEWAY_URL/api/v1/auth/login" \
  -H 'Content-Type: application/json' -d "$login_body")"
token="$(printf '%s' "$login_resp" | python3 -c 'import sys, json; print(json.load(sys.stdin)["data"]["accessToken"])' 2>/dev/null || true)"
if [[ -z "$token" ]]; then
  printf '%s\n' "$login_resp" >&2
  fail "login did not return data.accessToken"
fi
pass "login → token captured"

me_code="$(curl -s -o /tmp/smoke-me.out -w '%{http_code}' -m 15 \
  "$GATEWAY_URL/api/v1/users/me" -H "Authorization: Bearer $token")"
if [[ "$me_code" != "200" ]]; then
  cat /tmp/smoke-me.out >&2 || true
  fail "GET /api/v1/users/me returned $me_code (gateway -> core)"
fi
pass "GET /api/v1/users/me → 200 (gateway → core)"

notif_code="$(curl -s -o /tmp/smoke-notif.out -w '%{http_code}' -m 15 \
  "$GATEWAY_URL/api/v1/notifications?page=1&size=10" -H "Authorization: Bearer $token")"
if [[ "$notif_code" != "200" ]]; then
  cat /tmp/smoke-notif.out >&2 || true
  fail "GET /api/v1/notifications returned $notif_code (gateway -> infra)"
fi
pass "GET /api/v1/notifications → 200 (gateway → infra)"

printf '\nAll smoke checks passed.\n'
