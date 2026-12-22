#!/usr/bin/env bash
# Existing PostgreSQL volumes do not automatically run new init scripts.
set -euo pipefail
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ENV_ARGS=()
if [[ -f "$ROOT_DIR/.env" ]]; then ENV_ARGS=(--env-file "$ROOT_DIR/.env"); fi
docker compose "${ENV_ARGS[@]}" --project-directory "$ROOT_DIR" -f "$ROOT_DIR/docker-compose.dev.yml" \
  exec -T postgres sh -c 'exec psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"' \
  < "$ROOT_DIR/infra/postgres/init/01-ai-orchestrator.sql"
printf '[OK] AI database provisioned; P3 migrations still own all AI tables.\n'
