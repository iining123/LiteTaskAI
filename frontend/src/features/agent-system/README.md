# agent-system: Multi-Agent Frontend for the AI Panel

This module integrates with `backend/ai-orchestrator`. The event protocol is defined in `types.ts`, which maps directly to the backend's `contracts/sse_events.py`.

| File | Purpose |
| --- | --- |
| `types.ts` | SSE event and API types |
| `api.ts` | Request submission with fetch-based SSE streaming, reconnection and stream resumption, cancellation, and approval or rejection of write operations |
| `state.ts` | Reduces the event stream into UI state, routes concurrent events to their cards by `agentRunId`, and ignores unknown events |
| `components/AgentPanel.tsx` | An event-driven panel with one card per Agent |
| `components/ConfirmCard.tsx` | A generic confirmation card driven by the tool's confirmation text and editable fields; adding a write tool does not require frontend changes |
| `components/AnswerView.tsx` | The combined answer, including its body, supporting evidence, and notices |
| `renderers/` | A registry of Agent output renderers, selected by the `renderer` field in `agents.yaml`; a generic renderer is used when no dedicated component exists |

Adding an Agent does not require frontend changes. To give an Agent a dedicated output view, add an entry to `renderers/registry.ts`.
