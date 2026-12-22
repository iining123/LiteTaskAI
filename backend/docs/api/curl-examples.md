# API curl Examples

Every example targets the gateway at `http://localhost:8080`. Paths and request bodies
match the controllers in this repo as of 2026-06-22 — re-export the OpenAPI specs (see
[integration-tests/bruno/README.md](../../integration-tests/bruno/README.md)) after any controller change.

`BASE` and `TOKEN` are reused throughout; capture them first:

```bash
BASE=http://localhost:8080

# Register
curl -X POST $BASE/api/v1/auth/register \
  -H "Content-Type: application/json" \
  -d '{"email":"adam@example.com","password":"Secret1234!","displayName":"Adam"}'

# Login → ApiResponse<{accessToken, refreshToken, expiresAt, ...}>
TOKEN=$(curl -s -X POST $BASE/api/v1/auth/login \
  -H "Content-Type: application/json" \
  -d '{"email":"adam@example.com","password":"Secret1234!"}' | jq -r '.data.accessToken')

USER_ID=$(curl -s $BASE/api/v1/auth/me -H "Authorization: Bearer $TOKEN" \
  | jq -r '.data.userId')
```

---

## Identity (`/api/v1/auth/**`)

```bash
# Register
curl -X POST $BASE/api/v1/auth/register \
  -H "Content-Type: application/json" \
  -d '{"email":"adam@example.com","password":"Secret1234!","displayName":"Adam"}'

# Login → returns accessToken + refreshToken
curl -X POST $BASE/api/v1/auth/login \
  -H "Content-Type: application/json" \
  -d '{"email":"adam@example.com","password":"Secret1234!"}'

# Current user (identity-service, not core /api/v1/users/me)
curl $BASE/api/v1/auth/me -H "Authorization: Bearer $TOKEN"

# Refresh
curl -X POST $BASE/api/v1/auth/refresh \
  -H "Content-Type: application/json" \
  -d '{"refreshToken":"<refresh-token>"}'

# Change password (authenticated)
curl -X POST $BASE/api/v1/auth/change-password \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"oldPassword":"Secret1234!","newPassword":"NewSecret1234!"}'

# Logout (revokes refresh token server-side)
curl -X POST $BASE/api/v1/auth/logout \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"refreshToken":"<refresh-token>"}'

# Forgot password — generates a single-use token and emails it via MailHog
curl -X POST $BASE/api/v1/auth/forgot-password \
  -H "Content-Type: application/json" \
  -d '{"email":"adam@example.com"}'

# Reset password
curl -X POST $BASE/api/v1/auth/reset-password \
  -H "Content-Type: application/json" \
  -d '{"token":"<reset-token>","newPassword":"NewSecret1234!"}'
```

---

## Workspaces (`/api/v1/workspaces/**`)

```bash
# Create
curl -X POST $BASE/api/v1/workspaces \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"name":"My Workspace","description":"Demo workspace"}'

# List
curl "$BASE/api/v1/workspaces?page=1&size=20" \
  -H "Authorization: Bearer $TOKEN"

# Get / update / delete
curl $BASE/api/v1/workspaces/<workspaceId>             -H "Authorization: Bearer $TOKEN"
curl -X PATCH $BASE/api/v1/workspaces/<workspaceId>    -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" -d '{"name":"Renamed"}'
curl -X DELETE $BASE/api/v1/workspaces/<workspaceId>   -H "Authorization: Bearer $TOKEN"

# Members
curl $BASE/api/v1/workspaces/<workspaceId>/members -H "Authorization: Bearer $TOKEN"

curl -X POST $BASE/api/v1/workspaces/<workspaceId>/members \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"userId":"<userId>","role":"MEMBER"}'

curl -X PATCH $BASE/api/v1/workspaces/<workspaceId>/members/<memberId> \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"role":"ADMIN"}'

curl -X DELETE $BASE/api/v1/workspaces/<workspaceId>/members/<memberId> \
  -H "Authorization: Bearer $TOKEN"

# Trash (soft-deleted workspaces recoverable for 30 days) - workspace OWNER only
curl "$BASE/api/v1/workspaces/trash?page=1&size=20" -H "Authorization: Bearer $TOKEN"

# Restore (must run before purge_after; 410 RESOURCE_RESTORE_EXPIRED once expired)
curl -X POST $BASE/api/v1/workspaces/<workspaceId>/restore -H "Authorization: Bearer $TOKEN"
```

---

## Projects (`/api/v1/workspaces/{wsId}/projects` + `/api/v1/projects/**`)

Projects are nested under a workspace for **create** and **list**; everything else uses
the flat `/api/v1/projects/{projectId}` form.

```bash
# Create (nested) — body has no workspaceId since it comes from the path
curl -X POST $BASE/api/v1/workspaces/<workspaceId>/projects \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"name":"Demo Project","identifier":"DEMO","description":"..."}'

# List by workspace (nested)
curl "$BASE/api/v1/workspaces/<workspaceId>/projects?page=1&size=20" \
  -H "Authorization: Bearer $TOKEN"

# Get / update / delete (flat)
curl $BASE/api/v1/projects/<projectId>              -H "Authorization: Bearer $TOKEN"
curl -X PATCH $BASE/api/v1/projects/<projectId>     -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" -d '{"name":"Renamed"}'
curl -X DELETE $BASE/api/v1/projects/<projectId>    -H "Authorization: Bearer $TOKEN"

# Members
curl $BASE/api/v1/projects/<projectId>/members      -H "Authorization: Bearer $TOKEN"
curl -X POST $BASE/api/v1/projects/<projectId>/members \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"userId":"<userId>","role":"MEMBER"}'

# Issue states (per-project state column)
curl $BASE/api/v1/projects/<projectId>/issue-states  -H "Authorization: Bearer $TOKEN"

# Trash (soft-deleted projects in a workspace; workspace OWNER/ADMIN sees all, a PROJECT_ADMIN sees
# only their own - plan §2.6)
curl "$BASE/api/v1/workspaces/<workspaceId>/projects/trash?page=1&size=20" \
  -H "Authorization: Bearer $TOKEN"

# Restore (PROJECT_ADMIN or workspace OWNER/ADMIN; parent workspace must be active)
curl -X POST $BASE/api/v1/projects/<projectId>/restore -H "Authorization: Bearer $TOKEN"

# Issue-state trash + restore (PROJECT_ADMIN only)
curl "$BASE/api/v1/projects/<projectId>/issue-states/trash?page=1&size=20" \
  -H "Authorization: Bearer $TOKEN"
curl -X POST $BASE/api/v1/issue-states/<stateId>/restore -H "Authorization: Bearer $TOKEN"

# Issue-label trash + restore (PROJECT_ADMIN only; name stays reserved during the 30-day window)
curl "$BASE/api/v1/projects/<projectId>/issue-labels/trash?page=1&size=20" \
  -H "Authorization: Bearer $TOKEN"
curl -X POST $BASE/api/v1/issue-labels/<labelId>/restore -H "Authorization: Bearer $TOKEN"
```

---

## Issues (`/api/v1/projects/{projectId}/issues` for create/list, `/api/v1/issues/**` for the rest)

```bash
# Create (nested under project) — priority ∈ URGENT|HIGH|MEDIUM|LOW
curl -X POST $BASE/api/v1/projects/<projectId>/issues \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"title":"Add login button","description":"...","priority":"HIGH"}'

# List
curl "$BASE/api/v1/projects/<projectId>/issues?page=1&size=20" \
  -H "Authorization: Bearer $TOKEN"

# Get / update / delete
curl $BASE/api/v1/issues/<issueId>                  -H "Authorization: Bearer $TOKEN"
curl -X PATCH $BASE/api/v1/issues/<issueId>         -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" -d '{"title":"Updated title","priority":"MEDIUM"}'
curl -X DELETE $BASE/api/v1/issues/<issueId>        -H "Authorization: Bearer $TOKEN"

# Change state (PATCH, body { stateId })
curl -X PATCH $BASE/api/v1/issues/<issueId>/state \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"stateId":"<stateId>"}'

# Replace assignees (PATCH, body { assigneeIds })
curl -X PATCH $BASE/api/v1/issues/<issueId>/assignees \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"assigneeIds":["<userId>"]}'

# Replace labels (PATCH, body { labelIds })
curl -X PATCH $BASE/api/v1/issues/<issueId>/labels \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"labelIds":["<labelId>"]}'

# Activity feed
curl $BASE/api/v1/issues/<issueId>/activities       -H "Authorization: Bearer $TOKEN"

# Trash (soft-deleted issues in a project; PROJECT_ADMIN sees all, a member sees only their own)
curl "$BASE/api/v1/projects/<projectId>/issues/trash?page=1&size=20" \
  -H "Authorization: Bearer $TOKEN"

# Restore (creator or PROJECT_ADMIN; parent project/workspace must be active)
curl -X POST $BASE/api/v1/issues/<issueId>/restore -H "Authorization: Bearer $TOKEN"
```

---

## Comments (`/api/v1/issues/{issueId}/comments`, `/api/v1/comments/**`)

```bash
# Create — body field is `content` (not `body`); optional `mentionedUserIds`
curl -X POST $BASE/api/v1/issues/<issueId>/comments \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"content":"@[Adam](user:<userId>) please review","mentionedUserIds":["<userId>"]}'

# List
curl $BASE/api/v1/issues/<issueId>/comments         -H "Authorization: Bearer $TOKEN"

# Update — body field is `content`
curl -X PATCH $BASE/api/v1/comments/<commentId> \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"content":"edited"}'

# Delete (soft-delete)
curl -X DELETE $BASE/api/v1/comments/<commentId>    -H "Authorization: Bearer $TOKEN"

# Reactions
curl -X POST $BASE/api/v1/comments/<commentId>/reactions \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"reaction":"+1"}'

# Trash (soft-deleted comments under an issue; PROJECT_ADMIN sees all, a member sees only their own)
curl "$BASE/api/v1/issues/<issueId>/comments/trash?page=1&size=20" \
  -H "Authorization: Bearer $TOKEN"

# Restore (author or PROJECT_ADMIN; parent issue/project/workspace must be active)
curl -X POST $BASE/api/v1/comments/<commentId>/restore -H "Authorization: Bearer $TOKEN"
```

---

## Issue attachments (`/api/v1/issues/{issueId}/attachments`) — owned by **infra-service**

Returned `data.fileId`, not `data.id`.

```bash
# Upload attachment
curl -X POST $BASE/api/v1/issues/<issueId>/attachments \
  -H "Authorization: Bearer $TOKEN" \
  -F "file=@/path/to/file.png" \
  -F "workspaceId=<workspaceId>" \
  -F "projectId=<projectId>"

# List
curl $BASE/api/v1/issues/<issueId>/attachments      -H "Authorization: Bearer $TOKEN"
```

---

## Files (`/api/v1/files/**`)

```bash
# Generic upload (no binding); category ∈ AVATAR|ICON|ISSUE_ATTACHMENT|PROJECT_DOCUMENT|TEMP
curl -X POST $BASE/api/v1/files/upload \
  -H "Authorization: Bearer $TOKEN" \
  -F "file=@/path/to/file.png" \
  -F "category=TEMP" \
  -F "workspaceId=<workspaceId>" \
  -F "projectId=<projectId>"

# Avatar
curl -X POST $BASE/api/v1/files/avatars \
  -H "Authorization: Bearer $TOKEN" \
  -F "file=@/path/to/avatar.png"

# Workspace / project icon
curl -X POST $BASE/api/v1/files/icons \
  -H "Authorization: Bearer $TOKEN" \
  -F "file=@/path/to/icon.png" \
  -F "targetId=<workspaceId-or-projectId>" \
  -F "isWorkspace=true"

# Metadata
curl $BASE/api/v1/files/<fileId>                    -H "Authorization: Bearer $TOKEN"

# Download (302 to presigned URL or 200 with stream)
curl -L -O $BASE/api/v1/files/<fileId>/download     -H "Authorization: Bearer $TOKEN"

# Delete
curl -X DELETE $BASE/api/v1/files/<fileId>          -H "Authorization: Bearer $TOKEN"

# Trash (soft-deleted files in a project; PROJECT_ADMIN sees all, a member sees only their own.
# A Workspace OWNER/ADMIN who is not a project member passes workspaceId to authorize.)
curl "$BASE/api/v1/files/trash?projectId=<projectId>&workspaceId=<workspaceId>&page=1&size=20" \
  -H "Authorization: Bearer $TOKEN"

# Restore (uploader or Workspace/Project admin; confirms the S3 object still exists)
curl -X POST $BASE/api/v1/files/<fileId>/restore -H "Authorization: Bearer $TOKEN"
```

---

## Project documents (`/api/v1/projects/{projectId}/documents`) — owned by **infra-service**

Returned `data.documentId`, not `data.id`. Upload triggers async RAG indexing via
`rag.document.index`.

```bash
# Upload — multipart fields: file, workspaceId, title
curl -X POST $BASE/api/v1/projects/<projectId>/documents \
  -H "Authorization: Bearer $TOKEN" \
  -F "file=@/path/to/spec.md" \
  -F "workspaceId=<workspaceId>" \
  -F "title=Project Spec"

# List
curl "$BASE/api/v1/projects/<projectId>/documents?pageNum=1&pageSize=10" \
  -H "Authorization: Bearer $TOKEN"

# Delete
curl -X DELETE $BASE/api/v1/projects/<projectId>/documents/<documentId> \
  -H "Authorization: Bearer $TOKEN"

# Trash (soft-deleted documents in a project; PROJECT_ADMIN sees all, a member sees only their own.
# A Workspace OWNER/ADMIN who is not a project member passes workspaceId to authorize.)
curl "$BASE/api/v1/projects/<projectId>/documents/trash?workspaceId=<workspaceId>&page=1&size=20" \
  -H "Authorization: Bearer $TOKEN"

# Restore (uploader or Workspace/Project admin; re-publishes rag.document.index)
curl -X POST $BASE/api/v1/projects/<projectId>/documents/<documentId>/restore \
  -H "Authorization: Bearer $TOKEN"
```

---

## Notifications (`/api/v1/notifications/**`)

```bash
# Paged list
curl "$BASE/api/v1/notifications?page=1&size=20" \
  -H "Authorization: Bearer $TOKEN"

# Unread count
curl $BASE/api/v1/notifications/unread-count        -H "Authorization: Bearer $TOKEN"

# Mark single read
curl -X PATCH $BASE/api/v1/notifications/<notificationId>/read \
  -H "Authorization: Bearer $TOKEN"

# Mark all read
curl -X PATCH $BASE/api/v1/notifications/read-all   -H "Authorization: Bearer $TOKEN"
```

---

## Exports (`/api/v1/exports/**`)

```bash
# Create CSV / XLSX export
curl -X POST $BASE/api/v1/exports/issues \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"workspaceId":"<wsId>","projectId":"<projectId>","format":"CSV"}'

# Poll
curl $BASE/api/v1/exports/<jobId>                   -H "Authorization: Bearer $TOKEN"

# Download when status=SUCCESS and downloadable=true
curl -L -O $BASE/api/v1/exports/<jobId>/download    -H "Authorization: Bearer $TOKEN"
```

---

## AI (`/api/v1/ai/**`)

```bash
# Open-ended assist
curl -X POST $BASE/api/v1/ai/assist \
  -H "Authorization: Bearer $TOKEN" \
  -H "X-User-Id: $USER_ID" \
  -H "Content-Type: application/json" \
  -d '{"prompt":"Plan a login feature in 3 steps."}'

# SSE streaming assist — use curl -N
curl -N -X POST $BASE/api/v1/ai/assist/stream \
  -H "Authorization: Bearer $TOKEN" \
  -H "X-User-Id: $USER_ID" \
  -H "Content-Type: application/json" \
  -d '{"prompt":"Plan a login feature."}'

# Issue generation
curl -X POST $BASE/api/v1/ai/issues/generate \
  -H "Authorization: Bearer $TOKEN" \
  -H "X-User-Id: $USER_ID" \
  -H "Content-Type: application/json" \
  -d '{"projectId":"<projectId>","requirement":"Audit history","expectedCount":3}'

# Breakdown an issue
curl -X POST $BASE/api/v1/ai/issues/<issueId>/breakdown \
  -H "Authorization: Bearer $TOKEN" \
  -H "X-User-Id: $USER_ID" \
  -H "Content-Type: application/json" \
  -d '{"maxSubIssues":4}'

# Summarize issue + comments
curl -X POST $BASE/api/v1/ai/issues/<issueId>/summarize \
  -H "Authorization: Bearer $TOKEN" \
  -H "X-User-Id: $USER_ID" \
  -H "Content-Type: application/json" \
  -d '{}'

# Weekly report
curl -X POST $BASE/api/v1/ai/projects/<projectId>/weekly-report \
  -H "Authorization: Bearer $TOKEN" \
  -H "X-User-Id: $USER_ID" \
  -H "Content-Type: application/json" \
  -d '{}'

# Project Q&A (RAG)
curl -X POST $BASE/api/v1/ai/projects/<projectId>/ask \
  -H "Authorization: Bearer $TOKEN" \
  -H "X-User-Id: $USER_ID" \
  -H "Content-Type: application/json" \
  -d '{"question":"Which auth provider does the spec recommend?"}'

# Reindex (admin: force full reindex of a project)
curl -X POST $BASE/api/v1/ai/projects/<projectId>/rag/reindex \
  -H "Authorization: Bearer $TOKEN" \
  -H "X-User-Id: $USER_ID"

# Provider info (read-only, no secrets)
curl $BASE/api/v1/ai/providers/current              -H "Authorization: Bearer $TOKEN"
```

---

## Response envelope

All endpoints return `ApiResponse<T>`:

```json
{
  "code": "OK",
  "message": "ok",
  "data": { ... },
  "traceId": "abc-123"
}
```

Errors:

```json
{
  "code": "WORKSPACE_NOT_FOUND",
  "message": "workspace.not.found",
  "data": null,
  "traceId": "abc-123"
}
```

Paginated:

```json
{
  "code": "OK",
  "data": {
    "items": [...],
    "total": 42,
    "page": 1,
    "size": 20
  }
}
```