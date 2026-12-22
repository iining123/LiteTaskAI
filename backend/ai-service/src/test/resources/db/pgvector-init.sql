-- Testcontainers init script for the ai-service pgvector integration test.
--
-- Mirrors the production infra/postgres/init/00-init.sql but trims it to what ai-service needs:
-- the vector extension (required before Flyway V2 uses the VECTOR type) and
-- the `ai` / `rag` schemas Flyway migrates into. Flyway itself owns table creation (V1-V3), so
-- this script only prepares the extension + schemas + grants.
--
-- Runs as the container's POSTGRES_USER (a superuser in the postgres image), so CREATE EXTENSION
-- succeeds without an extra superuser step.
--
-- The test datasource URL carries currentSchema=ai, so the init script's search_path starts on
-- `ai`. CREATE EXTENSION must run against `public` (the extension's objects live there), so we
-- set an explicit search_path for this script.

SET search_path TO public;

CREATE EXTENSION IF NOT EXISTS vector;

CREATE SCHEMA IF NOT EXISTS ai;
CREATE SCHEMA IF NOT EXISTS rag;

GRANT USAGE ON SCHEMA ai TO litetask;
GRANT USAGE ON SCHEMA rag TO litetask;

ALTER DEFAULT PRIVILEGES IN SCHEMA ai GRANT ALL ON TABLES TO litetask;
ALTER DEFAULT PRIVILEGES IN SCHEMA rag GRANT ALL ON TABLES TO litetask;
