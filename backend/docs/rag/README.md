# RAG Strategy

LiteTask uses Spring AI to search project content and answer questions. Spring AI
handles the chat model, embeddings, documents, and pgvector search.

The main code is in [ai-service/rag](../../ai-service/src/main/java/com/litetask/ai/rag).
The database setup and app settings are in
[ai-service/db/migration/V2__rag_init.sql](../../ai-service/src/main/resources/db/migration/V2__rag_init.sql),
and [ai-service/application.yml](../../ai-service/src/main/resources/application.yml).

## Saving content for search

### What is saved

| Source | How it is saved | Reason |
|--------|-----------------|--------|
| Issue | One record for each issue | Issues are usually short |
| Comment | One record for each comment | Comments are usually short |
| Project document | Split into parts of about 500–800 tokens | Smaller parts are easier to search |

### How it works

1. Core publishes `rag.issue.index` or `rag.comment.index`. Infra publishes
   `rag.document.index` after an upload is committed.
2. AI service checks the event ID so it does not save the same event twice.
3. AI service gets the content from core-service or infra-service. It downloads project
   documents from object storage.
4. Issues and comments become one `Document` each. Project documents go through
   Spring AI's `TokenTextSplitter`.
5. Each document stores
   `workspaceId, projectId, sourceType, sourceId, chunkIndex, title`.
6. Old records are deleted before the new ones are saved. This stops duplicate records.
7. Spring AI creates the embeddings and saves them in `rag.rag_records`.
8. `rag.rag_index_jobs` saves the result, number of parts, time taken, and any safe
   error message.
9. Document jobs publish `rag.document.indexed` or `rag.document.failed`, allowing
   infra-service to update `infra.project_documents.status`.

### Settings

```yaml
litetask:
  ai:
    rag:
      top-k: 5                       # documents returned per query
      similarity-threshold: 0.6      # minimum cosine similarity
      document-chunk-size: 800       # tokens per chunk for project documents
      document-overlap: 100          # token overlap between chunks
      embedding-batch-size: 20       # vectors per batch insert
```

The default embedding model is `nomic-embed-text`, which makes vectors with 768
numbers. Change the model with `LITETASK_AI_EMBEDDING_MODEL`.

If the new embedding model uses a different size, all saved content must be embedded
again. Add a new column, fill it, check the records, then remove the old column and
rebuild the HNSW index. Do not remove the old column first or the search data will be
lost.

---

## Answering a question

### Steps

1. Request arrives at `POST /api/v1/ai/projects/{projectId}/ask` with `question`.
2. Check that the user can read the project.
3. Make a search request with the question and project ID.
4. Search for the closest matching content in that project.
5. Put the matching content and the user's question into the prompt.
6. Call `ChatClient.prompt(...).call()`.
7. Return `{ answer, sources: [{ sourceType, sourceId, title, score }] }`.

### Keep projects separate

Every search uses both the workspace ID and project ID. This stops content from another
project appearing in the answer. `RagFilterScopingTest` tests this rule.

---

## Prompt

### System prompt template

```text
You are a careful project assistant. Answer ONLY using the context below.
If the context does not contain the answer, say so plainly.
Be concise and reference sources by title when possible.

Context:
{retrieved chunks}

Question:
{user question}
```

### Rules

| Rule | Why |
|------|-----|
| Keep the prompt below the context-window limit | The model cannot read more than its limit |
| Add no more than the top matching parts | Keep the request small |
| Ignore weak matches | Do not use unrelated content |
| Return only the source ID and title | Do not return full document parts |
| Clean log messages before saving them | Remove secrets and prompt content |

### Safe logs

Before writing logs, `common-ai/AiLogSanitizer` removes:

- API keys (`sk-...`, `Bearer ...`, `api_key=...`).
- JWTs (`eyJ...`).
- Embedding vectors (numeric arrays of 5+ elements).
- Long quoted strings (> 80 chars) that could be a prompt fragment.

Logs can include the provider, model, time taken, result, and a short safe error message.
They do not include prompts, answers, authorization headers, or API keys.

---

## When something fails

| Problem | What happens |
|---------|-----------|
| Embedding call times out | Retry three times with backoff, then send to the DLQ and mark the index job as failed |
| pgvector connection lost | Use the same retry path; the job can be run again safely |
| Document download from S3 fails | Publish `rag.document.failed` and mark the project document as failed |
| Chat call times out at query time | Return `AI_PROVIDER_TIMEOUT` |
| Similarity threshold rejects everything | endpoint returns `{ answer: "No information found in the project documents.", sources: [] }` |

---

## Check the database by hand

```sql
-- Project-scoped records (no embedding column, no large payloads)
SELECT id, metadata->>'sourceType' AS source_type, metadata->>'sourceId' AS source_id,
       metadata->>'title' AS title, length(content) AS content_len
FROM rag.rag_records
WHERE metadata->>'projectId' = '<project-uuid>'
ORDER BY created_at DESC;

-- Indexing history for a project
SELECT id, source_type, source_id, status, chunk_count, latency_ms, error_code, created_at
FROM rag.rag_index_jobs
WHERE project_id = '<project-uuid>'
ORDER BY created_at DESC;
```

Avoid `SELECT *` on `rag.rag_records`; each embedding contains 768 numbers.

---

## Lifecycle consistency (delete / restore / purge)

The 30-day recoverable-delete feature publishes lifecycle events
(`issue.deleted` / `issue.restored` / `*.purged`, and the future `project.*` / `workspace.*`
variants) on `work.event.exchange`. ai-service consumes them on a dedicated
`ai.rag.lifecycle.queue` (the same `RagIndexConsumer` listens on both `ai.rag.queue` and
`ai.rag.lifecycle.queue`) and keeps RAG vectors in sync with the business lifecycle.

### What ai-service does per lifecycle event

| Event | RAG action |
|-------|------------|
| `{issue\|project\|workspace}.deleted` | Drop the scope's vectors immediately so deleted content is no longer retrievable. `issue.deleted` also drops the issue's Comments (matched by `metadata.issueId`). |
| `{issue\|project\|workspace}.restored` | Reindex the scope. `issue.restored` rebuilds the issue + its comments; `project.restored` rebuilds the whole project via the shared `RagReindexService.reindexProjectCore`. |
| `{issue\|project\|workspace}.purged` | Idempotent scope delete (vectors usually already gone) PLUS conversation cleanup (`ai_conversations` / `ai_messages` removed; `ai_usage_logs.conversation_id` nulled so metering survives). |

### Version guard (out-of-order events)

`rag.resource_lifecycle_state` (Flyway V4) records the latest lifecycle state + version
ai-service has applied per `(resourceType, resourceId)`. A consumer only accepts an event
whose `lifecycleVersion` is strictly greater than the stored one - so a stale delete v2
arriving after a restore v3 is ignored. The upsert is an atomic
`ON CONFLICT ... DO UPDATE ... WHERE lifecycle_version < EXCLUDED.lifecycle_version`.

### Index guard (stale async index)

Before writing vectors, `RagIndexService` checks `RagLifecycleStateService.isScopeActive`
for the source's scope (issue / project / workspace). If any ancestor is `DELETED` or
`PURGED`, the write is skipped - a stale async index job completing after a delete cannot
revive the deleted vectors.

### Scope delete SQL

`RagRecordMaintenanceRepository` is the only place that issues raw SQL against
`rag.rag_records`. The lifecycle scope deletes are metadata-scoped maintenance DELETEs (never
similarity SQL):

- `deleteIssueScope(issueId)` - `(sourceType=ISSUE AND sourceId=issueId)` OR
  `(sourceType=COMMENT AND metadata.issueId=issueId)`.
- `deleteByProject(projectId)` / `deleteByWorkspace(workspaceId)` - by metadata scope.

### Comment metadata

Every Comment document carries `metadata.issueId` (stamped by `RagDocumentBuilder`) so an
Issue scope delete can find its Comments. All documents also carry a `lifecycleVersion`
metadata field (reserved for per-vector version observability; the authoritative guard is
the `rag.resource_lifecycle_state` table above).

### Source visibility filter (plan §10.4)

Vector deletion is eventually consistent (an `rag.*.delete` MQ event can lag), so a deleted
Issue/Comment/Document's vector may briefly still match a search. `RagSearchService.retrieve`
defends against this by over-fetching `topK * 3` candidates, then batch-checking each
candidate's source is still active BEFORE building the prompt:

- ISSUE / COMMENT sources -> `POST core:/internal/api/v1/rag/sources/visibility`
  (`RagVisibilityService` checks the source row is active; for a COMMENT, also that its parent
  issue is active - an issue can be soft-deleted independently of the project).
- DOCUMENT sources -> `POST infra:/internal/api/v1/rag/documents/visibility`
  (`RagDocumentVisibilityService` checks the `project_documents` row is active).

Candidates whose sourceId is NOT in the visible set are dropped; at most `topK` visible
candidates reach the prompt. **Fail-closed**: if a visibility call fails (returns an empty
set), ALL candidates of that type are dropped - no deleted content leaks, though RAG returns
fewer results while the dependency is down. The parent project/workspace are NOT re-checked
here - the search is already scoped to an active `(workspaceId, projectId)` (an `/ask`
against a deleted project fails earlier at `getProjectContext`).

### Workspace-scope reindex (plan §10.3)

On `workspace.restored`, `RagReindexService.reindexWorkspaceScope` enumerates the workspace's
active projects (`AiCoreClient.listWorkspaceProjectIds` -> Core's
`GET /api/v1/workspaces/{id}/projects`) and calls the same `reindexProjectCore` orchestration
used by the HTTP entry and `project.restored` (no second Project-reindex implementation). A
project the restoring user cannot access is fail-closed by `reindexProjectCore` (returns 0);
the run proceeds for the rest. There is no system-actor yet - the restorer's `actorId` is
propagated from the lifecycle event (plan §1.5).
