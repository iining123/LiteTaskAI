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

compose() {
  docker compose --project-directory "$ROOT_DIR/infra" -f "$COMPOSE_FILE" "$@"
}

wait_for_container() {
  local service="$1"
  local expected="${2:-healthy}"
  local retries="${3:-60}"
  local delay="${4:-2}"
  local container_id
  local status

  container_id="$(compose ps -q "$service")"
  if [[ -z "$container_id" ]]; then
    printf '[FAIL] %s has no container id\n' "$service" >&2
    return 1
  fi

  for ((i = 1; i <= retries; i++)); do
    status="$(docker inspect --format='{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$container_id" 2>/dev/null || true)"
    if [[ "$status" == "$expected" ]]; then
      printf '[OK] %s is %s\n' "$service" "$expected"
      return 0
    fi
    sleep "$delay"
  done

  printf '[FAIL] %s did not become %s, last status: %s\n' "$service" "$expected" "${status:-unknown}" >&2
  return 1
}

printf 'Starting litetask infrastructure in dependency order...\n'

compose up -d postgres
wait_for_container postgres healthy

compose up -d redis
wait_for_container redis healthy

compose up -d rabbitmq
wait_for_container rabbitmq healthy

compose up -d nacos
wait_for_container nacos running

compose up -d minio
wait_for_container minio healthy

compose up -d mailhog
wait_for_container mailhog running

compose ps
