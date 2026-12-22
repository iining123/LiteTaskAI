-- P5 creates the isolated database; P3 Alembic revisions create its tables.
-- This psql script is also safe to re-run on an existing local data directory.
\set ON_ERROR_STOP on
\getenv ai_user AI_DATABASE_USER
\getenv ai_password AI_DATABASE_PASSWORD
\if :{?ai_user}
\else
  \set ai_user litetask_ai
\endif
\if :{?ai_password}
\else
  \set ai_password litetask_ai_dev_password
\endif

SELECT format('CREATE ROLE %I LOGIN PASSWORD %L', :'ai_user', :'ai_password')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'ai_user')
\gexec
SELECT format('CREATE DATABASE litetask_ai OWNER %I', :'ai_user')
WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = 'litetask_ai')
\gexec
