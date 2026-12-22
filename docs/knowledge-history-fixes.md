# Knowledge retrieval and complete chat history

Base: `feature/memory` at `4330797` (includes the three latest memory corrections).

## Resulting behavior

- Knowledge uses `POST /api/v1/ai/projects/{projectId}/retrieve` to receive original scoped source chunks. The existing `/ask` endpoint remains available. Retrieval keeps the existing permission and source-visibility checks and does not call the local chat model.
- Document retrieval has a 20-second timeout, no transport retries, and one call per agent run. Knowledge is eligible for only one run per request. These limits are configurable and leave other agents' defaults unchanged.
- Reopening a conversation restores persisted agent runs, citations and current action states. Late action-result messages are associated with their original request. Confirmed task cards include a task link and cannot execute again.
- Document citations open source details with an available excerpt and authenticated original-file download.
- A confirmed Delete chat action soft-deletes the current user's conversation. Existing tasks, documents, request records and usage remain. Pending action cards are withdrawn, active requests/actions block deletion, and deleted conversations cannot accept new turns.

## Implementation notes

History snapshots are loaded from requests, agent runs and action proposals in batches. Action status comes from the current action row rather than the original assistant prose. Rejected actions also append an action-result message. Existing conversations need no migration: the deletion marker uses the conversation's existing `extra` JSON field.

Deploy both ai-service and ai-orchestrator together for the new retrieval endpoint, and rebuild the frontend for the history controls. No credentials, local quota overrides, Docker data, database dumps or uploaded demonstration documents are included.

## Validation

- PostgreSQL-backed tests cover snapshot restoration, deletion ownership, active-request rejection, pending-action withdrawal and admission rejection after deletion.
- Agent/orchestration regression tests cover repeated retrieval attempts and repeated Knowledge dispatch.
- Java tests cover original-text retrieval without chat generation and permission rejection before search.
- Frontend tests cover persisted action states, task links, delayed action-result association, document-source details and explicit delete confirmation.
- Local live checks restored an existing executed task and document citations; a disposable chat returned HTTP 204 on deletion and HTTP 404 when reopened.

## Boundaries

Soft deletion removes a chat from normal access; it is not permanent data erasure. Source downloads still require current project/file permissions. Historical records can only restore metadata that was actually persisted. Retrieval latency also depends on embeddings and infrastructure; removing the extra chat generation does not guarantee a fixed response time.
