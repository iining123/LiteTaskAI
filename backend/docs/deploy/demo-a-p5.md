# Demo A: P5 local deployment and integration

Deployment instructions and acceptance checks for the P5 workstream.
The task sheet defines scope: four agents, SELF confirmation, noop billing, and disabled MQ,
Nacos registration and background jobs. Business API permissions still apply.

## Prerequisites and ownership

- Docker Desktop with Compose V2, Git Bash, Python 3.12, and a local demo user.
- P3 supplies the reviewed initial Alembic revision in `ai-orchestrator/migrations/versions`.
  P5 creates only the database and login. The entrypoint refuses to start without revisions.
- P1/P2/P3/P4 must complete their skeleton methods before the end-to-end smoke can pass.
- A DeepSeek key is needed by the current model configuration. Put it in `backend/.env`,
  never in tracked files. No paid model request is made by configuration checks.
- The existing Java AI/RAG service has separate provider settings: configure its
  `LITETASK_AI_API_KEY` when using the external provider in `.env.example`, or select
  a working local Ollama configuration. The Python DeepSeek key does not configure Java RAG.

## Configure and start

From Git Bash in `backend`:

```bash
cp .env.example .env  # only if .env does not already exist
# Edit .env locally: DEEPSEEK_API_KEY and any infrastructure overrides.
docker compose -f docker-compose.dev.yml config --quiet
docker compose -f docker-compose.dev.yml up -d postgres redis
bash scripts/prepare-ai-db.sh
docker compose -f docker-compose.dev.yml up -d --build ai-orchestrator gateway-service
```

Compose starts required business dependencies. Existing AI/RAG services may download their
configured local models on first start; existing launcher options still apply.
The Python container has no published host port or fixed container name. Gateway forwards
specific orchestration paths to `http://ai-orchestrator:8000`; legacy AI/RAG routes remain intact.
For host-run Gateway development, set `LITETASK_AI_ORCHESTRATOR_URL` to a reachable address;
the normal P5 path is container-to-container, not a published Python port.

```bash
docker compose -f docker-compose.dev.yml ps
docker compose -f docker-compose.dev.yml logs --tail=80 ai-orchestrator
docker compose -f docker-compose.dev.yml exec -T ai-orchestrator python -c \
  "import json,urllib.request; print(json.load(urllib.request.urlopen('http://localhost:8000/health')))"
```

Postgres init scripts run automatically only for a fresh data directory. `prepare-ai-db.sh`
also provisions an existing local volume without deleting it. Existing role passwords are not
rotated by this script; retain their configured values. Recreate the postgres container (not its
volume) when changing `AI_DATABASE_USER`/`AI_DATABASE_PASSWORD`, so its environment is current.
Supply full URL overrides for credentials that need percent-encoding.

## Seed five risk scenarios and two documents

Use a dedicated local account. The scripts reject non-loopback Gateway addresses.

```bash
export PYTHON=python  # use your Python 3.12 command/path; default is python3
export AI_DEMO_EMAIL='your-local-demo-account@example.test'
read -rsp 'Local demo password: ' AI_DEMO_PASSWORD; echo
export AI_DEMO_PASSWORD
bash scripts/seed-ai-demo.sh --register
```

Omit `--register` for an existing account. Alternatively provide `AI_DEMO_TOKEN` in the shell.
No credential is printed or written to the manifest. Rerunning the seed reuses managed records
and refreshes dates relative to today; `--today YYYY-MM-DD` fixes dates for a rehearsal.
Do not run concurrent seed processes. Duplicate matches or non-demo name collisions stop the script.

Pass `--member-email` to add a registered user to the demo workspace as a `MEMBER`.
Pass `--project-member-email` to add them to the workspace and to the demo project as a `DEVELOPER`.
Both options can be repeated for multiple users. Reruns preserve existing membership roles.
In PowerShell, set the demo owner's login variables and run this from the repository root.

```powershell
python .\backend\scripts\ai_demo.py seed --skip-age --project-member-email bob.demo@example.test
```

For a new demo member, use `--register-project-member EMAIL` with `AI_DEMO_MEMBER_PASSWORD`.
See the [README setup commands](../../../README.md#seed-demo-data-for-testing) for a fresh deployment.

Scenarios: overdue, due within three days, unassigned, no update for eight days, and explicitly
blocked. All data is created through business APIs. The final, guarded SQL adjustment changes
only the managed stale task and its activity/comment timestamps. It never changes other tasks.
`--skip-age` is available for API-only development but leaves the stale scenario incomplete.
Document uploads are asynchronous: inspect their returned/indexed status before RAG questions.
The Knowledge tool uses the existing `/ask`; Java-side model usage is outside the Python ledger.

## Gateway smoke checks

```bash
bash scripts/smoke-ai.sh --min-agents 2 --require-citation
bash scripts/smoke-ai.sh --agent-id progress --task-id YOUR_TASK_UUID
bash scripts/smoke-ai.sh --agent-id knowledge --require-citation \
  --message 'What do the login requirements say about access?'
bash scripts/smoke-ai.sh --agent-id planning --task-id YOUR_TASK_UUID --require-action \
  --message 'Propose one follow-up task for this task.'
```

`scripts/.local/ai-demo.json` stores non-secret IDs for the local rehearsal and is ignored by Git.
Override `--project-id` to use another local project. A new invocation generates a new
`clientRequestId`; supply the same `--client-request-id UUID` to exercise replay, not a new execution.
The smoke prints SSE and fails on an API error, wrong direct agent, partial/failed completion,
missing answer, missing requested evidence, or disconnect before `done`. It does not automatically
confirm write proposals. Confirm/reject and database-once checks remain explicit acceptance steps.

## Integration record

| Check | Owner dependency | Evidence / result |
|---|---|---|
| Container startup, migration, health | P3 + P5 | Pending live environment |
| Auto request shows at least two agents and citations | P1/P2/P3/P5 | Pending live environment |
| Direct task summary uses only Progress | P1/P2/P6 | Pending integration |
| Confirm once creates one task; repeat returns 40905 | P3/P4/P6 | Pending integration |
| Rejection creates no task; non-initiator cannot confirm | P3/P4/P6 | Pending integration |
| Same-user request replay does not execute twice | P1/P3 | Pending PostgreSQL test |
| Different users can reuse a clientRequestId independently | P1/P3 | Pending PostgreSQL test |
| Knowledge response has clickable source | P2/P4/P6 + existing RAG | Pending indexing |
| Usage and agent-run rows correlate with request | P2/P3/P4 | Pending SQL evidence |
| Usage page opens and clearly shows no data | P6 | Pending UI check |

Do not mark a row passed from mocked tests, health alone, or historical results.

## Local checks

```bash
python scripts/ai_demo.py --help
python -m unittest discover -s scripts/tests -v
bash -n scripts/smoke-ai.sh scripts/seed-ai-demo.sh scripts/prepare-ai-db.sh
cd ai-orchestrator
python -X utf8 -m pytest
mypy
```

Real database tests require a dedicated `TEST_DATABASE_URL`; without it they explicitly skip.
Do not use the business database as the test database. The P5 work does not implement billing,
Manager approval, cancellation, resume, new RAG APIs or P3 migrations.

### Verification on this P5 checkout

- P5 offline scripts: 16 tests passed (no real business or model calls).
- Existing Python suite: 29 passed, 9 PostgreSQL cases skipped because no dedicated test DB was configured.
- Mypy: passed for 97 source files.
- YAML structure, orchestration route order, disabled switches and container boundaries checked.
- Shell syntax and wrapper help commands passed; missing P3 migrations fail before server startup.
- Docker CLI was not available in this environment and local service ports were not listening.
  Docker Compose rendering/build, SQL execution and live end-to-end acceptance remain pending.
