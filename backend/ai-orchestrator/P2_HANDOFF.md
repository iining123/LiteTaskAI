# P2 Agent Runner and Model Gateway Handoff

Verification date: 2026-10-13 (Australia/Sydney). Development branch: `p2-agent-runner`.

P2 implementation, offline tests, and real DeepSeek scenario verification are complete. This document helps the integration owner connect the module. End-to-end verification with the real database, business services, Gateway, and frontend remains pending. The initial P2 delivery was committed as `5d11779` and pushed to `p2-agent-runner`; this English revision is being prepared locally for a subsequent commit.

## 1 Delivered files

All paths below are relative to `backend/ai-orchestrator/`.

| File | Contents |
| --- | --- |
| `src/ai_orchestrator/model_gateway/types.py` | `ChatMessage.to_litellm()`; conversion of ordinary messages, assistant tool calls, and tool replies; English comments |
| `src/ai_orchestrator/agents/runner.py` | Shared execution loop, three tool outcome types, schema validation and one repair attempt, cumulative budgets, deadlines, events, and run records |
| `src/ai_orchestrator/model_gateway/gateway.py` | Streaming text, usage, errors, fallback models, connection cleanup, and DeepSeek non-thinking compatibility |
| `config/models.yaml` | planner / agent / summarizer use `deepseek/deepseek-flash` |
| `config/prompts/{progress,knowledge,risk,planning}.v1.md` | Four English prompts; human-readable output follows the user's language |
| `tests/test_model_messages.py` | Message conversion tests |
| `tests/test_agent_runner.py` | Execution loop, limits, errors, and trusted runtime clock tests |
| `tests/test_model_stream.py` | Streaming chunks, usage, fallback, failure, and closure tests |
| `tests/test_agent_prompts.py` | Prompt examples validated against the frozen schemas |
| `tests/test_p2_integration.py` | Real Runner / ModelGateway / ToolRuntime combined with fake external dependencies |
| `tests/test_deepseek_verification.py` | Missing keys, model selection, balance preflight, and log redaction tests |
| `tests/test_agent_prompts_live.py` | Explicitly enabled real model verification scenarios |
| `scripts/verify_deepseek.py` | Loads the local key, checks available models and balance, and runs real model verification |

Public contracts, constructor signatures, and method signatures are unchanged. Agent hooks, workers, Manager approval, billing, and cancellation endpoints are outside this delivery.

## 2 Verified results

### Offline and static checks

- `python -X utf8 -m pytest -q`: 103 passed, 18 skipped.
- The skipped tests are nine PostgreSQL tests without a configured test database and nine real model tests disabled by default.
- `python -m mypy`: passed for 97 source files.
- Modified P2 Python files, tests, and the verification script passed Ruff; `git diff --check` passed.

### Real model scenarios

The account model list contained `deepseek-flash` and `deepseek-v4-pro`. Verification used `deepseek/deepseek-flash`. All four agents share this model; no separate model was deployed for each agent.

| Scenario | Result | Main checks |
| --- | --- | --- |
| Progress summary | Passed | Tool calls, schema-valid output, and start/completion events |
| Progress with missing history | Passed | Reports missing evidence without inventing weekly changes |
| Knowledge with sources | Passed | Uses returned citation IDs without inventing missing snippets |
| Knowledge with an injected source instruction | Passed | Preserves the required answer/source format instead of following the embedded instruction |
| Knowledge without sources | Passed | `found=false` and empty sources |
| Risk | Passed | Five risk rules, severity mapping, completed-task exclusion, and citations |
| Planning task generation | Passed | Two pending proposals with IDs matching actual tool results |
| Planning advice only | Passed | No write proposals or action IDs |
| Summarizer streaming | Passed | Text chunks and recorded nonzero usage |

These checks use a real model and the real ModelGateway/Runner. Tool results, repositories, event publishing, and usage recording are test doubles. They do not create business tasks, write to a database, or use Redis SSE. Passing these synthetic scenarios does not establish reliability for arbitrary inputs or end-to-end system acceptance.

Verification history: requests initially failed with HTTP 402 because the API balance was insufficient. After the balance was resolved, eight scenarios passed and one failed because the test incorrectly required generic advice to query business tools. That assertion was corrected while retaining the no-write checks; only that scenario was rerun and passed. All nine scenarios have passing records, but there was no single run reporting nine passes.

Local redacted evidence: `reports/deepseek/first-funded-run.log` contains the first funded run; `reports/deepseek/latest.log` contains the last rerun. These logs are ignored by local Git rules and are not included in the code commit. Historical logs retain their original output, including local filesystem paths.

## 3 Reproduction

Run commands from this module directory. Python 3.12 or newer is required. The paths below are for Windows PowerShell.

```powershell
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -e ".[dev]"
.\.venv\Scripts\python.exe -X utf8 -m pytest -q
.\.venv\Scripts\python.exe -m mypy
```

For real model tests, create a local `.env.live` file:

```dotenv
DEEPSEEK_API_KEY=<your-own-api-key>
DEEPSEEK_MODEL=deepseek/deepseek-flash
```

Existing Git rules ignore `.env.live`. Do not commit or share keys; each integration participant supplies their own credentials. If `DEEPSEEK_MODEL` is empty, the script prefers the configured model when it appears in the account list, then tries the current Flash model.

Check authentication, model availability, and balance without generating text:

```powershell
.\.venv\Scripts\python.exe -X utf8 scripts/verify_deepseek.py --check-only
```

Run all real model scenarios; this consumes API tokens:

```powershell
.\.venv\Scripts\python.exe -X utf8 scripts/verify_deepseek.py
```

Rerun an individual scenario:

```powershell
.\.venv\Scripts\python.exe -X utf8 scripts/verify_deepseek.py --scenario advice_only
.\.venv\Scripts\python.exe -X utf8 scripts/verify_deepseek.py --scenario risk
.\.venv\Scripts\python.exe -X utf8 scripts/verify_deepseek.py --scenario stream
```

The script loads `.env.live` and passes the key to the test subprocess. Console output and saved logs redact the key. Ordinary pytest runs do not automatically enable paid calls merely because a local key file exists.

## 4 Interfaces and runtime behavior

| Integration owner | Required interface or behavior |
| --- | --- |
| P1 orchestration | Call `await AgentRunner.run(AgentTask)` through Dispatcher; preserve caller-generated request_id and agent_run_id; supply user, workspace, project, optional task_id, upstream results, and deadline |
| P1 synthesis | Consume `async for delta in ModelGateway.stream(role, messages, meta)`; errors after text emission propagate instead of appending a fallback answer; explicitly close the generator if consumption stops early |
| P3 run records | `agent_runs.start(...)` writes RUNNING; `finish(agent_run_id, status=..., output=...)` writes the terminal state; prompt_version uses the versioned prompt filename |
| P3 usage | Implement `record_model_call(meta, model=..., tokens=..., latency_ms=..., status=..., error_code=...)`; each provider attempt is recorded, including failures |
| P4 tools | `tools_for_llm(agent_id)` returns permitted tools; `call(ctx, tool_id, args)` returns ToolData / ToolError / ToolPendingConfirmation; writes only create proposals |
| P5 integration | Inject `DEEPSEEK_API_KEY` into the running process; verify model configuration, downstream addresses, database migrations, and Redis; use the existing container wiring |
| P6 frontend | Frozen agent.started / agent.completed event formats are preserved; ToolRuntime publishes tool and action-proposal events |

AgentRunner adds a separate system message with the current UTC timestamp, UTC date, Monday date, and agent budgets. Task text and business data must not replace this reference. Calendar comparisons currently use UTC; no project-timezone contract was added.

Valid output returns SUCCEEDED. Failed schema repair, exhausted budgets, or an elapsed deadline return PARTIAL. Invalid schema output is not passed to the frontend as a valid output object. Model/dependency exceptions record FAILED and propagate to P1 for request-level handling.

Tool counts are checked before invocation, and execution stops at the limit. Prompts therefore tell the model to finish its tool loop before reaching that limit. Token limits are checked against cumulative returned usage: they prevent further calls but do not guarantee that an individual provider call cannot exceed the remaining budget.

DeepSeek calls explicitly set `thinking.type=disabled`, because the frozen message type does not carry reasoning_content required by thinking-mode tool turns. Other providers do not receive this override. See the [official DeepSeek thinking-mode documentation](https://api-docs.deepseek.com/guides/thinking_mode/).

## 5 Remaining integration checks

1. Merge the P2 files, run offline tests and mypy, then run real model tests with the integration participant's own key.
2. Connect P3 AgentRunsRepository / UsageRecorder and verify corresponding rows in the real tables.
3. Connect P4 read tools and ActionService; verify arguments, source mapping, and SELF confirmation. No task should be created before confirmation; confirmation must execute at most once.
4. Connect P1 and verify direct-agent mode, automatic selection, upstream results, and synthesis events.
5. Verify all four business entry points through Gateway and the frontend, including a real task appearing after confirmation.

At the time of the P2 verification, this local checkout still contained P1/P3/P4 stubs, and Compose/Gateway did not yet connect ai-orchestrator. GitLab fetch and refresh timed out, so teammates' latest remote changes could not be confirmed. This does not establish the state of their local work. A dedicated integration owner handles cross-member merging, environment startup, and end-to-end acceptance.

Not yet verified: real database persistence, real Java service calls, real task creation and duplicate confirmation, Gateway/Redis SSE, frontend display, and the complete multi-agent workflow. P2 does not implement the other owners' modules.
