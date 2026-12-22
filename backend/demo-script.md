# LiteTask Backend Demo Script

Here's an end-to-end demo flow that exercises every microservice and major capability. Assumesinfrastructure and all 5 services are started (`./scripts/dev-up.sh` + `mvn spring-boot:run` on each service).

The full flow takes about 15 – 20 minutes. Before recording or assessment, reset PostgreSQL with `./scripts/dev-reset.sh` so that the demo starts with clean.

The examples use the Gateway and cover all five backend services. If a controller or request model changes, update this script and re-run the OpenAPI export tests described in docs/api/bruno/README.md.

---

## Prerequisites

- Infrastructure running: `./scripts/check-infra.sh` returns all-green.
- All 5 services started on ports 8080–8084.
- A real AI provider configured (OpenAI-compatible or Ollama). For the OpenAI-compatible
  dev profile, set `LITETASK_AI_API_KEY` in the shell. For local Ollama, see
  [docs/ai/ollama-gemma.md](docs/ai/ollama-gemma.md).

You can run every step either:

1. **From the Gateway aggregated Swagger UI** at <http://localhost:8080/swagger-ui.html>
   (recommended for live demos), or
2. **From curl** (recommended for unattended scripts and CI).

---

## Demo flow (14 steps)

### 0. Login and capture token

Pick the Swagger UI **identity-service** definition, call `POST /api/v1/auth/login`, click
**Authorize**, paste the returned `accessToken` (without `Bearer `), and close the dialog.

Or via curl:

```bash
BASE=http://localhost:8080

curl -s -X POST $BASE/api/v1/auth/register \
  -H "Content-Type: application/json" \
  -d '{"email":"adam@example.com","password":"Secret1234!","displayName":"Adam"}'

TOKEN=$(curl -s -X POST $BASE/api/v1/auth/login \
  -H "Content-Type: application/json" \
  -d '{"email":"adam@example.com","password":"Secret1234!"}' | jq -r '.data.accessToken')

echo "TOKEN=$TOKEN"
```

The remaining curl examples assume `$BASE` and `$TOKEN` are set.

### 1. Register user `Adam`

Already done above. The response shape is `ApiResponse<UserAuthDto>`.

### 2. Get current user profile

```bash
USER_ID=$(curl -s $BASE/api/v1/auth/me -H "Authorization: Bearer $TOKEN" \
  | jq -r '.data.userId')

echo "USER_ID=$USER_ID"
```

### 3. Create a workspace

```bash
WS=$(curl -s -X POST $BASE/api/v1/workspaces \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"name":"Acme Workspace","description":"Demo workspace"}' \
  | jq -r '.data.id')

echo "WORKSPACE=$WS"
```

### 4. Create a project (under the workspace)

```bash
PROJ=$(curl -s -X POST "$BASE/api/v1/workspaces/$WS/projects" \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"name":"Demo Project","identifier":"DEMO"}' \
  | jq -r '.data.id')

echo "PROJECT=$PROJ"
```

### 5. Create an Issue (under the project)

`CreateIssueRequest` fields: `title`, `description`, `stateId?`, `priority?`,
`assigneeIds?`, `labelIds?`, `startDate?`, `dueDate?`. Priority is one of
`URGENT|HIGH|MEDIUM|LOW`.

```bash
ISSUE=$(curl -s -X POST "$BASE/api/v1/projects/$PROJ/issues" \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"title":"Add login button","description":"Sign-in button on the home page.","priority":"HIGH"}' \
  | jq -r '.data.id')

echo "ISSUE=$ISSUE"
```

### 6. Assign an owner (PATCH /issues/{id}/assignees, body `assigneeIds`)

```bash
curl -s -X PATCH "$BASE/api/v1/issues/$ISSUE/assignees" \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d "{\"assigneeIds\":[\"$USER_ID\"]}" | jq
```

### 7. Post a comment with @mention (`content` field, optional `mentionedUserIds`)

`CommentApplicationService` **drops self-mentions** so the comment author never gets a
notification for mentioning themselves. To make the notification step below actually fire,
register a second user, add them to the project, then have Adam mention that user.

```bash
# 7a. Register the second user `Bob` (separate identity, separate token).
curl -s -X POST $BASE/api/v1/auth/register \
  -H "Content-Type: application/json" \
  -d '{"email":"bob@example.com","password":"Secret1234!","displayName":"Bob"}' >/dev/null

BOB_TOKEN=$(curl -s -X POST $BASE/api/v1/auth/login \
  -H "Content-Type: application/json" \
  -d '{"email":"bob@example.com","password":"Secret1234!"}' | jq -r '.data.accessToken')

BOB_ID=$(curl -s $BASE/api/v1/auth/me -H "Authorization: Bearer $BOB_TOKEN" \
  | jq -r '.data.userId')

echo "BOB_ID=$BOB_ID"

# 7b. Add Bob to the workspace first. Project membership can only be granted to existing workspace members, so this step must come before /projects/{id}/members. WorkspaceRole is OWNER | ADMIN | MEMBER | VIEWER.
curl -s -X POST "$BASE/api/v1/workspaces/$WS/members" \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d "{\"userId\":\"$BOB_ID\",\"role\":\"MEMBER\"}" | jq

# 7c. Add Bob to the project. ProjectRole is PROJECT_ADMIN | DEVELOPER | VIEWER — there is **no** MEMBER. DEVELOPER is the standard contributor role (see core/domain/permission/ProjectRole).
curl -s -X POST "$BASE/api/v1/projects/$PROJ/members" \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d "{\"userId\":\"$BOB_ID\",\"role\":\"DEVELOPER\"}" | jq

# 7d. Adam mentions Bob in a comment. The mention format `@[Name](user:uuid)` is the canonical form MentionParser recognises.
curl -s -X POST "$BASE/api/v1/issues/$ISSUE/comments" \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d "{\"content\":\"@[Bob](user:$BOB_ID) can you review this?\",\"mentionedUserIds\":[\"$BOB_ID\"]}" | jq
```

Mentioning a workspace member triggers a `notification.comment.mentioned` event published to
`notification.exchange`; infra-service consumes it and writes a notification row that Bob
can fetch via `GET /api/v1/notifications` with his own token.

### 8. Upload an attachment

Endpoint: `POST /api/v1/issues/{issueId}/attachments`, multipart form fields
`file`, `workspaceId`, `projectId`. The response carries `data.fileId` (not `data.id`).

```bash
echo "demo attachment" > /tmp/demo.txt

FILE_ID=$(curl -s -X POST "$BASE/api/v1/issues/$ISSUE/attachments" \
  -H "Authorization: Bearer $TOKEN" \
  -F "file=@/tmp/demo.txt" \
  -F "workspaceId=$WS" \
  -F "projectId=$PROJ" \
  | jq -r '.data.fileId')

echo "FILE=$FILE_ID"
```

### 9. View notifications

Bob is the mentioned user, so the notification is delivered to Bob's inbox (not Adam's):

```bash
curl -s "$BASE/api/v1/notifications?page=1&size=10" \
  -H "Authorization: Bearer $BOB_TOKEN" | jq
```

Expect at least one `mention` notification from step 7c. Switching the header to
`Bearer $TOKEN` (Adam) returns an empty list — that confirms the self-mention drop.

### 10. AI summarize Issue

```bash
curl -s -X POST "$BASE/api/v1/ai/issues/$ISSUE/summarize" \
  -H "Authorization: Bearer $TOKEN" \
  -H "X-User-Id: $USER_ID" \
  -H "Content-Type: application/json" \
  -d '{}' | jq
```

Observe `provider`, `model`, `latencyMs`, `success`, and `jsonParseStatus` in `logs/ai-service/ai-invocation.log`. The log contains no raw prompts, model responses, Authorization headers, or API keys.

### 11. Upload a project document (RAG)

Endpoint: `POST /api/v1/projects/{projectId}/documents`, multipart fields `file`, `workspaceId`, `title`. Response carries `data.documentId`.

```bash
cat > /tmp/spec.md <<'EOF'
# Demo Spec
- The login button must be visible on the home page.
- Use OAuth2 with Google as the primary provider.
- Logout must clear the refresh token from the server.
EOF

DOC_ID=$(curl -s -X POST "$BASE/api/v1/projects/$PROJ/documents" \
  -H "Authorization: Bearer $TOKEN" \
  -F "file=@/tmp/spec.md" \
  -F "workspaceId=$WS" \
  -F "title=Demo Spec" \
  | jq -r '.data.documentId')

echo "DOCUMENT=$DOC_ID"
```

Wait 6 to 12 seconds while ai-service consumes `rag.document.index` and writes embeddings to `rag.rag_records`.

### 12. Ask via RAG

```bash
curl -s -X POST "$BASE/api/v1/ai/projects/$PROJ/ask" \
  -H "Authorization: Bearer $TOKEN" \
  -H "X-User-Id: $USER_ID" \
  -H "Content-Type: application/json" \
  -d '{"question":"Which provider is used for login?"}' | jq
```

Expect `answer` plus `sources` referencing the demo spec.

### 13. SSE streaming assist

```bash
curl -N -X POST "$BASE/api/v1/ai/assist/stream" \
  -H "Authorization: Bearer $TOKEN" \
  -H "X-User-Id: $USER_ID" \
  -H "Content-Type: application/json" \
  -d '{"prompt":"Plan a login feature in three steps."}'
```

`-N` disables buffering. You should see `metadata`, multiple `delta`, then `done`.

### 14. Create an export task and download CSV

```bash
JOB=$(curl -s -X POST "$BASE/api/v1/exports/issues" \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d "{\"workspaceId\":\"$WS\",\"projectId\":\"$PROJ\",\"format\":\"CSV\"}" \
  | jq -r '.data.id')

# Poll until status=SUCCESS
while true; do
  STATUS=$(curl -s "$BASE/api/v1/exports/$JOB" \
    -H "Authorization: Bearer $TOKEN" | jq -r '.data.status')
  echo "Export status: $STATUS"
  [ "$STATUS" = "SUCCESS" ] && break
  [ "$STATUS" = "FAILED" ] && { echo "Export failed"; break; }
  sleep 2
done

curl -s -L "$BASE/api/v1/exports/$JOB/download" \
  -H "Authorization: Bearer $TOKEN" \
  -o /tmp/export.csv

head -5 /tmp/export.csv
```

---

## Swagger UI flow (alternative)

For a live recorded demo, drive the same flow through <http://localhost:8080/swagger-ui.html>:

1. Open the page; the top-right definition selector lists `gateway-service`,
   `identity-service`, `core-service`, `infra-service`, `ai-service`.
2. Select **identity-service**, call `POST /api/v1/auth/register`, then
   `POST /api/v1/auth/login`. Copy `accessToken` from the response.
3. Click **Authorize**, paste only the JWT (no `Bearer ` prefix), click **Authorize**, close.
4. Switch to **core-service**, work through workspace → project → issue → comment.
5. Switch to **infra-service**, upload a file and read notifications.
6. Switch to **ai-service**, run `assist`, `summarize`, `projects/{projectId}/ask`. Note
   that SSE `POST /api/v1/ai/assist/stream` is documented in Swagger but cannot be driven
   interactively — use curl with `-N` instead.
7. Switch back to **infra-service** for `POST /api/v1/exports/issues`, poll the job, and
   download.

---

## Verification checklist

- Steps 1–14 complete with HTTP 2xx.
- `logs/ai-service/ai-invocation.log` does **not** contain raw prompts, model
      responses, `LITETASK_AI_API_KEY`, or `Authorization:` headers.
- `logs/gateway-service/*.log` masks `Authorization` to a prefix/suffix preview.
- `core.local_outbox_events` shows `status=PUBLISHED` for issue/comment events.
- `rag.rag_index_jobs` shows `status=INDEXED` for the project document.
- `infra.export_jobs` shows `status=SUCCESS` for the export.
- `curl http://localhost:8080/v3/api-docs/identity` returns `200` (gateway proxies it).
- `curl http://localhost:8080/v3/api-docs/core`, `/infra`, `/ai` all return `200`.
- `logs/*/request.log` does not contain `rejected value [<password>]` from validation errors.

---

## Reset

To restart the full demo from a clean state:

```bash
./scripts/dev-reset.sh
```

This drops PostgreSQL data and re-runs all Flyway migrations on next service startup.