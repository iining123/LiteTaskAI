# LiteTask Bruno API Tests

This directory contains an ordered and source-controlled collection of LiteTask backend API integrations. By default, requests are processed through the Gateway, covering authentication, core functionality, infrastructure, AI contracts, negative validation, optional real-time AI validation, and optional cleanup processes.

The collection is both a Bruno desktop collection and a pinned CLI test package. The
CLI dependency is locked to `@usebruno/cli` 4.0.0 so local and CI behaviour match.

> The default run creates and mutates local application data. Real model calls and the
> Cleanup folder are guarded by explicit environment switches. Do not enable cleanup
> against a shared or production environment.

For the complete Java, smoke, and CI test matrix, see the
[backend testing guide](../../docs/testing/README.md).

---

## Prerequisites

- The LiteTask infrastructure and all five services are running.
- Gateway is reachable at `http://localhost:8080`.
- Node.js 20 and npm are installed for CLI runs.
- Bruno desktop is optional for interactive exploration.

From `backend/`, start and verify the local stack:

```bash
./scripts/dev-up.sh
./scripts/check-infra.sh
./scripts/dev-services-up.sh
./scripts/smoke-gateway.sh
```

Service logs are available in `backend/logs/`. Stop the stack with:

```bash
./scripts/dev-services-down.sh
./scripts/dev-down.sh
```

---

## Install the pinned CLI

From this directory:

```bash
cd backend/integration-tests/bruno
npm ci
```

Use `npm ci`, rather than an unpinned global CLI, when reproducing CI.

---

## Run the default suite

```bash
npm test
```

The npm script expands to:

```bash
bru run -r --env local --bail
```

`-r` runs the folders recursively in their declared sequence, `--env local` selects
`environments/local.bru`, and `--bail` stops on the first failed request/assertion.

The default run includes the deterministic positive, negative, and AI contract flows.
It does not call a real model or perform guarded cleanup. Because cleanup is skipped,
created workspaces, projects, issues, files, and documents remain in the local
development data.

Generate the same JUnit report produced by CI:

```bash
mkdir -p ../reports
npx bru run -r --env local --bail \
  --reporter-junit ../reports/bruno-junit.xml
```

The report is written to `backend/integration-tests/reports/bruno-junit.xml`.

---

## Collection order

The order of requests is important. The authentication token and the created ID are captured by the post-response script and used by subsequent requests within the same runner session.

| Sequence | Folder | Coverage |
|----------|--------|----------|
| 1 | `Identity` | Primary, secondary, and tertiary registration/login; refresh/logout/current user; password error contracts |
| 2 | `Core` | Profiles, workspaces, projects, members, issues, comments, reactions, labels, states, access control, and trash/restore contracts |
| 3 | `Infra` | Attachments, files, avatars, icons, documents, RAG context, notifications, and exports |
| 4 | `AI-Contract` | Authentication, validation, and provider-info contracts that do not require model output |
| 5 | `Negative` | Unauthorized, forbidden, duplicate, missing-field, and invalid-upload responses |
| 6 | `Cleanup` | Guarded removal of the resources and relationships created earlier |
| 7 | `AI-Live` | Guarded model-backed assist, SSE, issue helpers, reports, RAG ask, and reindex |

`AI-Live` depends on data created by Identity/Core/Infra and must run before Cleanup.
When selecting folders explicitly, preserve that dependency order.

---

## Environment variables

`environments/local.bru` targets `http://localhost:8080` and contains placeholders for
runner state.

| Variable group | Variables | Behaviour |
|----------------|-----------|-----------|
| Target | `baseUrl` | Gateway URL; defaults to `http://localhost:8080` |
| Auth | `token`, `refreshToken`, `secondaryToken`, `secondaryRefreshToken`, `tertiaryToken` | Set by Identity post-response scripts |
| Users | `userId`, `secondaryUserId`, `secondaryEmail`, `secondaryPassword`, `tertiaryEmail`, `tertiaryPassword` | IDs are captured; secondary/tertiary local fixture credentials have defaults |
| Core state | `workspaceId`, `workspaceMemberId`, `projectId`, `projectMemberId`, `issueId`, `commentId`, `labelId`, `stateId` | Captured as resources are created |
| Infra state | `fileId`, `avatarFileId`, `iconFileId`, `documentId`, `jobId`, `notificationId`, `unreadBefore` | Captured by upload/export/notification requests |
| Polling | `pollExportRetries`, `pollNotificationRetries` | Internal bounded-poll counters; normally leave blank |
| Safety gates | `aiLive`, `allowDestructiveCleanup` | Must equal the string `true` to enable the corresponding folder |

Runtime tokens and IDs are passed within the same collection run; they are not confidential information committed to the environment variable file. Please keep dependency folders within the same CLI call.

To target another deployment, copy `local.bru` to a new file under `environments/`,
change `baseUrl`, and select it with `--env <name>`. Do not commit real tokens or API
keys. Get authorization before running write tests against any shared environment.

---

## Run selected folders

The stable suite can be selected explicitly:

```bash
npx bru run Identity Core Infra AI-Contract Negative \
  --env local \
  --bail
```

This is useful when diagnosing collection order or excluding all opt-in folders.

### Run live AI

First start the backend with a working Ollama or OpenAI-compatible provider. Then run
the prerequisite folders and `AI-Live` in one invocation:

```bash
npx bru run Identity Core Infra AI-Live \
  --env local \
  --env-var aiLive=true \
  --bail
```

The `AI-Live/Guard.bru` request stops the selected run unless `aiLive` is exactly
`true`. These tests consume real provider time/quota and can take longer than the
contract suite. They validate stable HTTP/SSE response contracts rather than exact model
wording.

### Run cleanup

Cleanup deletes or removes data and relationships created by the preceding folders.
Keep it last and explicitly enable it:

```bash
npx bru run Identity Core Infra AI-Contract Negative Cleanup \
  --env local \
  --env-var allowDestructiveCleanup=true \
  --bail
```

Do not run `Cleanup` by itself with an empty environment: its request paths depend on
IDs captured earlier in the same run.

To run live AI and then clean up, preserve this explicit order and enable both gates:

```bash
npx bru run Identity Core Infra AI-Contract Negative AI-Live Cleanup \
  --env local \
  --env-var aiLive=true \
  --env-var allowDestructiveCleanup=true \
  --bail
```

Never pass `allowDestructiveCleanup=true` to a production or shared environment unless
the target data and authorization have been verified.

---

## Open in Bruno desktop

1. Install Bruno desktop.
2. Choose **Open Collection** and select `backend/integration-tests/bruno`.
3. Select the `local` environment.
4. Run the collection, a folder, or an individual request.

For a manual positive walkthrough, run folders in this order:

```text
Identity -> Core -> Infra -> AI-Contract -> Negative
```

Use the environment editor to set `aiLive=true` only when a provider is configured.
Set `allowDestructiveCleanup=true` only immediately before an intentional Cleanup run.

If running individual requests, first run the prerequisite creator/login requests.
For example, a project request needs a valid `token`, `workspaceId`, and usually
`projectId`; those are normally captured automatically by earlier requests.

---

## Asynchronous flows

Notifications, exports, and RAG involve RabbitMQ consumers and are eventually
consistent.

- `Infra/ListNotifications.bru` repeats itself until it finds the expected unread
  notification or reaches 40 attempts.
- `Infra/GetExportJob.bru` repeats until the job reaches `SUCCESS` or `FAILED`, with a
  maximum of 40 attempts.
- Poll counters are reset after a terminal result so later runs do not inherit the
  previous bound.

If a poll reaches its limit, inspect RabbitMQ and service logs before increasing the
limit. A timeout usually means the publisher, consumer, database update, or object
storage write failed.

---

## Files and SSE

Small committed fixtures under `fixtures/` make uploads work in both desktop Bruno and
the CLI without machine-specific file paths:

```text
fixtures/avatar.png
fixtures/file.png
fixtures/file.txt
fixtures/icon.png
fixtures/spec.md
```

Bruno buffers the `/api/v1/ai/assist/stream` SSE response until the server closes. For
live token-by-token inspection use `curl -N`; see
[Swagger and SSE debugging](../../docs/api/swagger.md).

Use an outer timeout for unattended local runs if the shell provides one:

```bash
timeout 300s npm test
```

Collections’ timed asynchronous polling and CI’s job timeouts provide additional protection, but external timeouts can also catch sockets that will never be closed.

---

## Keep the collection aligned with OpenAPI

The exported contracts live under
[`docs/api/openapi`](../../docs/api/openapi/). When a public controller changes:

1. Run the service's `OpenApiExportTest`.
2. Review the generated OpenAPI diff.
3. Update the corresponding `.bru` URL, body, headers, and assertions.
4. Preserve any post-response script that feeds later requests.
5. Run the affected folder, then the complete deterministic collection.

Example from `backend/`:

```bash
mvn -pl core-service -am test \
  -Dtest='*OpenApiExportTest' \
  -DfailIfNoTests=false \
  -Dsurefire.failIfNoSpecifiedTests=false
```

Bruno desktop can import OpenAPI JSON files to generate comparison stubs, but this collection still needs careful maintenance because the generated stubs do not include the necessary sorting, cross-request state, negative assertions, or security gates.

---

## Adding a request

1. Place the request in the folder containing the behavior.
2. Assign a unique `seq` that runs after all prerequisites and before the consumer.
3. Use `{{baseUrl}}` and environment variables instead of hard-coded deployed URLs or generated IDs.
4. Add assertions for HTTP status and stable response contracts.
5. Capture any IDs/tokens needed later in `script:post-response`.
6. Use bounded polling for the final result and return a diagnostic termination status on failure.
7. Place the actual model call in `AI-Live`; place non-model AI authentication/validation checks in `AI-Contract`.
8. Add a destructive operation after `Cleanup/Guard.bru`; never bypass this gate.

---

## Troubleshooting

| Symptom | Likely cause and action |
|---------|-------------------------|
| `ECONNREFUSED` on port 8080 | Start infrastructure and all five services; check `./scripts/check-infra.sh` and `logs/gateway-service.log` |
| Random `504` responses | Remove stale Nacos instances with `LITETASK_DISCOVERY_IP=127.0.0.1 ./scripts/nacos-cleanup.sh`, then restart services |
| `401` after Identity | Run the complete Identity folder so Login/Refresh repopulates `token`; do not reuse an expired copied JWT |
| URL contains an empty ID or returns an unexpected `404` | A prerequisite folder/request was skipped; rerun from Identity in the documented order |
| Export or notification reaches 40 polls | Inspect RabbitMQ plus Core/Infra logs for publisher or consumer failures; check MinIO for exports |
| `AI-Live` stops after its guard | Pass `--env-var aiLive=true` and verify the services were started with a working provider |
| Cleanup stops after its guard | This is the safe default; pass `allowDestructiveCleanup=true` only for an intentional, authorized cleanup run |
| Desktop works but CLI differs | Run `npm ci` and use the local pinned CLI; confirm the same environment and folder order |

Even if the Bruno step fails, CI will still upload the `bruno-junit.xml` file. First, it locates the first failed request in the report and then associates its trace ID and timestamp with the `backend/logs/*.log` files.
