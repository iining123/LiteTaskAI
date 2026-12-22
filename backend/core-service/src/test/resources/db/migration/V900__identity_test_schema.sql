-- Test-only migration: create the identity schema + users_auth table so core-service
-- integration tests can exercise the cross-schema joins (identity.users_auth) used by the
-- workspace/project member and member-candidate queries.
--
-- This file lives under src/test/resources, so it is never packaged into the production jar
-- and only runs in tests that enable Flyway (BaseIntegrationTest). Mirrors the
-- identity-service V1__identity_init.sql definition of users_auth. Versioned V900 to avoid
-- colliding with the core-service prod migrations (V1..V5).
CREATE SCHEMA IF NOT EXISTS identity;

CREATE TABLE IF NOT EXISTS identity.users_auth (
    id UUID PRIMARY KEY,
    email VARCHAR(255) NOT NULL UNIQUE,
    password_hash VARCHAR(255) NOT NULL,
    display_name VARCHAR(255) NOT NULL,
    status VARCHAR(32) NOT NULL,
    avatar_file_id UUID,
    timezone VARCHAR(64),
    locale VARCHAR(32),
    created_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
