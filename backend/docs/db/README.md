# Database Schema

## Overview

LiteTask uses one PostgreSQL database called `litetask_backend`. The database is divided into five schemas. 

| Schema     | Owner              | Migrations |
|------------|--------------------|------------|
| `identity` | identity-service   | `identity-service/src/main/resources/db/migration` |
| `core`     | core-service       | `core-service/src/main/resources/db/migration`     |
| `infra`    | infra-service      | `infra-service/src/main/resources/db/migration`    |
| `ai`       | ai-service         | `ai-service/src/main/resources/db/migration`       |
| `rag`      | ai-service (vector store) | initialised by `infra/postgres/init/00-init.sql` + V2 |
These schemas help to separate the data used by different services. Services typically communicate through internal APIs or RabbitMQ events. They do not directly modify the tables of other services.
Flyway is used for managing database migrations. Most of the main tables use UUID as the primary key. They also include fields such as created_at and updated_at. Many business tables also support soft deletion.

## `identity` schema
The identity schema stores authentication-related data.

### `users_auth`
This is the main user authentication table:

| Column | Description |
|--------|-------------|
| `id` | User ID and primary key |
| `email` | Unique email used for login |
| `password_hash` | BCrypt password hash |
| `status` | Account status, such as ACTIVE or DISABLED |
| `display_name` | User's displayed name |
| `avatar_file_id` | Optional reference to an avatar file |
| `timezone`, `locale` | User's timezone / User's locale setting |

The same user ID is also used by core.user_profiles. This allows the authentication record and profile record to represent the same user.

Some other identity tables are below:

`refresh_tokens` stores hashed refresh tokens and their expiry time. Used by `POST /api/v1/auth/refresh`.

`password_reset_tokens` stores temporary password reset tokens.

`login_logs` records successful and failed login attempts.



## `core` schema
The core schema contains most of the main task-management data.

| Table | Purpose |
|-------|---------|
| `user_profiles` | User profile information |
| `workspaces` | Workspace records |
| `workspace_members` |Users and their roles inside a workspace |
| `projects` |Projects inside a workspace|
| `project_members` | Users and their roles inside a project |
| `issue_states` | Available issue states for each project |
| `issue_labels` | Labels created for a project |
| `issues` | Tasks or issues inside a project |
| `issue_assignees` | Users assigned to an issue |
| `issue_label_relations` | Labels attached to an issue |
| `issue_activities` | Issue activity history |
| `issue_subscribers` | Users subscribed to an issue |
| `issue_comments` | Comments on issues |
| `comment_mentions` | Users mentioned in comments |
| `comment_reactions` | Reactions added to comments |
| `local_outbox_events` | Events waiting to be published |
| `consumed_events` | Events that have already been processed |


## `infra` schema

| Table | Purpose |
|-------|---------|
| `file_assets` | Metadata for uploaded files |
| `file_bindings` | Links files with other resources |
| `project_documents` | Project documents and RAG indexing status |
| `notifications` | User notifications |
| `email_logs` | Outbound email records |
| `consumed_events` | Processed event records |
| `export_jobs` | Export job progress |



## `ai` schema

| Table | Purpose |
|-------|---------|
| `ai_conversations` | One record for each AI conversation or operation |
| `ai_messages` | Message information inside a conversation |
| `ai_usage_logs` | Model, token usage, latency and error information |



## `rag` schema

| Table | Purpose |
|-------|---------|
| `rag_records` | Document chunks, metadata and embeddings |
| `rag_index_jobs` | RAG indexing job status |
| `consumed_events` | Processed RAG events |



## Database Migrations

Flyway migrations are stored inside the related backend services. The main migration sequence is:

identity:
  V1__identity_init.sql

core:
  V1__core_init.sql
  V2__issue_and_outbox.sql
  V3__comments.sql
  V4__core_consumed_events.sql

infra:
  V1__file_service_init.sql
  V2__notification_email_consumed.sql
  V3__idempotency_constraints.sql
  V4__email_idempotency_lock.sql
  V5__export_jobs.sql

ai:
  V1__ai_init.sql
  V2__rag_init.sql
  V3__rag_index_jobs_retry.sql


## Data Retention 

The main business resources are managed through a soft deletion process. The deleted resources will initially be hidden from the regular API. It will remain recoverable for 30 days. After that the source will be permanently deleted.

## Resetting the database

The development database can be reset with:

  ./scripts/dev-reset.sh

This will delete the PostgreSQL volume. After the service restarts, the schema and migration history will be recreated.
