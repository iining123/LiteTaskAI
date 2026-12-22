#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
COMPOSE_FILE="$ROOT_DIR/infra/docker-compose.infra.yml"

if [[ -f "$ROOT_DIR/.env" ]]; then
  set -a
  # shellcheck disable=SC1091
  source "$ROOT_DIR/.env"
  set +a
fi

POSTGRES_DB="${POSTGRES_DB:-litetask_backend}"
POSTGRES_USER="${POSTGRES_USER:-litetask}"
POSTGRES_PASSWORD="${POSTGRES_PASSWORD:-litetask_dev_password}"
REDIS_PASSWORD="${REDIS_PASSWORD:-litetask_redis_password}"
RABBITMQ_USER="${RABBITMQ_USER:-litetask}"
RABBITMQ_PASSWORD="${RABBITMQ_PASSWORD:-litetask_dev_password}"
RABBITMQ_MANAGEMENT_PORT="${RABBITMQ_MANAGEMENT_PORT:-15672}"
NACOS_PORT="${NACOS_PORT:-8848}"
MINIO_API_PORT="${MINIO_API_PORT:-9000}"
MINIO_CONSOLE_PORT="${MINIO_CONSOLE_PORT:-9001}"
MAILHOG_WEB_PORT="${MAILHOG_WEB_PORT:-8025}"

compose() {
  docker compose --project-directory "$ROOT_DIR/infra" -f "$COMPOSE_FILE" "$@"
}

pass() {
  printf '[OK] %s\n' "$1"
}

wait_for() {
  local name="$1"
  local command="$2"
  local retries="${3:-30}"
  local delay="${4:-2}"

  for ((i = 1; i <= retries; i++)); do
    if eval "$command" >/dev/null 2>&1; then
      pass "$name"
      return 0
    fi
    sleep "$delay"
  done

  printf '[FAIL] %s\n' "$name" >&2
  return 1
}

wait_for "PostgreSQL accepts connections" \
  "compose exec -T postgres pg_isready -U '$POSTGRES_USER' -d '$POSTGRES_DB'"

wait_for "PostgreSQL vector extension is installed" \
  "compose exec -T -e PGPASSWORD='$POSTGRES_PASSWORD' postgres psql -U '$POSTGRES_USER' -d '$POSTGRES_DB' -tAc \"select extname from pg_extension where extname='vector';\" | grep -q '^vector$'"

wait_for "PostgreSQL schemas exist" \
  "compose exec -T -e PGPASSWORD='$POSTGRES_PASSWORD' postgres psql -U '$POSTGRES_USER' -d '$POSTGRES_DB' -tAc \"select count(*) from information_schema.schemata where schema_name in ('identity','core','infra','ai','rag');\" | grep -q '^5$'"

wait_for "Redis responds with PONG" \
  "compose exec -T redis redis-cli -a '$REDIS_PASSWORD' ping | grep -q PONG"

wait_for "RabbitMQ Management API is reachable" \
  "curl -fsS -u '$RABBITMQ_USER:$RABBITMQ_PASSWORD' 'http://localhost:$RABBITMQ_MANAGEMENT_PORT/api/overview'"

wait_for "Nacos console is reachable" \
  "curl -fsS 'http://localhost:$NACOS_PORT/nacos/'"

wait_for "MinIO S3 API is ready" \
  "curl -fsS 'http://localhost:$MINIO_API_PORT/minio/health/ready'"

wait_for "MinIO console is reachable" \
  "code=\$(curl -sS -o /dev/null -w '%{http_code}' 'http://localhost:$MINIO_CONSOLE_PORT/'); test \"\$code\" != '000' && test \"\$code\" -lt 500"

wait_for "MailHog API is reachable" \
  "curl -fsS 'http://localhost:$MAILHOG_WEB_PORT/api/v2/messages'"

printf '\nAll M0 infrastructure checks passed.\n'
