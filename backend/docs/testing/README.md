# Backend Testing Guide

LiteTask uses several test layers because the backend has several components and no
single runner can cover all logic checks and real cross-service behaviour. Run all
commands in this document from the `backend/` directory unless a command changes
directory explicitly.

The root Maven configuration is the source of Java test discovery:

- Maven Surefire runs the default test suite and excludes `*IntegrationTest` and `*IT`.
- The `integration-tests` Maven profile enables Failsafe for `*IntegrationTest` and
  `*IT`.
- Gateway smoke and Bruno run against five live services through port `8080`.
- Real model calls are opt-in and are not part of the deterministic CI suite.

See the [Bruno collection guide](../../integration-tests/bruno/README.md) for request
ordering, environment variables, and safety switches.

---

## Test matrix

| Layer | Purpose | Dependencies | Command |
|-------|---------|--------------|---------|
| Java unit/component | Business rules, controllers, configuration, serialization, OpenAPI, application contexts with mocks/fakes | Java 21, Maven 3.9+; Docker is needed for the Testcontainers-backed context checks | `mvn test` |
| Java integration | Real database, pgvector, RabbitMQ, MinIO, migrations, messaging, retention, and cross-service acceptance | Java 21, Maven 3.9+, running Docker daemon | `mvn -Pintegration-tests verify` |
| Gateway smoke | Service registration, aggregated OpenAPI, auth, and Gateway routing | Local infrastructure and all five services | `./scripts/smoke-gateway.sh` |
| Bruno API | Ordered positive, negative, file, notification, export, and AI contract flows | Running five-service stack, Node.js 20 | `cd integration-tests/bruno && npm ci && npm test` |
| Live AI | Actual Ollama/OpenAI-compatible model connectivity and model-backed API behaviour | Configured provider and model | Explicit opt-in; see [Live AI tests](#live-ai-tests) |

`mvn verify` without `-Pintegration-tests` only runs the default Surefire suite. Use
the profile when an integration result is required.

---

## Prerequisites

- Java 21 and Maven 3.9+.
- Docker Engine or Docker Desktop with Compose V2.
- Bash and `curl` for the infrastructure and smoke scripts. On Windows, use WSL2 or
  another Bash environment for these scripts.
- Node.js 20 and npm for Bruno CLI tests.
- Enough Docker memory for PostgreSQL/pgvector, RabbitMQ, Redis, MinIO, Toxiproxy, and
  the service JVMs used by the cross-service retention suite.

Confirm the basic toolchain before diagnosing a test failure:

```bash
java -version
mvn -version
docker version
docker compose version
node --version
```

---

## Java unit and component tests

The default suite is run by Maven Surefire. It includes:

- Pure unit tests for application services, utilities, parsers, mappers, retention
  clocks, quota logic, and RAG orchestration.
- Controller tests with mocked collaborators.
- Spring application-context and OpenAPI contract/export tests.
- Serialization, security, logging-sanitization, MQ-envelope, and configuration tests.

Run the entire default suite:

```bash
mvn test
```

Run the same lifecycle used by the normal backend build:

```bash
mvn clean verify
```

Run tests for one module and its reactor dependencies:

```bash
mvn -pl core-service -am test
```

Run one test class. The two failure switches prevent dependency modules selected by
`-am` from failing merely because they do not contain that class:

```bash
mvn -pl core-service -am test \
  -Dtest=IssueApplicationServiceTest \
  -DfailIfNoTests=false \
  -Dsurefire.failIfNoSpecifiedTests=false
```

Some default-named context tests, especially `InfraApplicationTests`, purposely use
Testcontainers. Tests annotated with `@Testcontainers(disabledWithoutDocker = true)`
are skipped when Docker is unavailable. A green run with skipped container tests is not
equivalent to the full CI signal, so keep Docker running for pre-push verification.

### OpenAPI exports

Each service has an `*OpenApiExportTest` that starts the service on a random port,
requests `/v3/api-docs`, and updates `docs/api/openapi/<service>-openapi.json`. Run all
default tests to check every export, or target a service:

```bash
mvn -pl core-service -am test \
  -Dtest='*OpenApiExportTest' \
  -DfailIfNoTests=false \
  -Dsurefire.failIfNoSpecifiedTests=false
```

Please review the generated OpenAPI diff file and the controller changes that caused the diff.

---

## Java integration tests

The root `integration-tests` profile binds Maven Failsafe to `integration-test` and
`verify`. It includes classes ending in `IntegrationTest` or `IT`, which Surefire
deliberately excludes.

Run the complete suite:

```bash
mvn -Pintegration-tests verify
```

Run one module's integration tests plus the required reactor modules:

```bash
mvn -pl core-service -am -Pintegration-tests verify
```

Do not substitute `mvn test -Pintegration-tests`: Failsafe executes in the later
`integration-test` and `verify` phases.

The integration suite uses Testcontainers to provide configuration for its own isolated dependencies;

Do not start `scripts/dev-up.sh` for this layer. Depending on the module, it will do the following:

- PostgreSQL schemas and Flyway migrations.
- MyBatis mappers and transaction rollback.
- RabbitMQ topology, consumers, retries, DLQs, and idempotency.
- MinIO object lifecycle and pgvector retrieval/indexing.
- Gateway routing with a mock backend.
- RAG lifecycle behaviour across PostgreSQL and RabbitMQ.

`retention-e2e/RetentionCrossServiceE2eIT` is the heaviest test. It creates PostgreSQL,
RabbitMQ, Redis, MinIO, and Toxiproxy containers; launches Gateway, Core, Infra, and AI
as separate executable JAR processes on free ports; and uses a local fake Ollama server.
It tests delete/restore/purge and failure recovery without requiring a real model or the
development Compose stack.

Maven reports are written under each module:

```text
<module>/target/surefire-reports/
<module>/target/failsafe-reports/
```

---

## Full-stack smoke and API tests

Use this layer when changes may affect routing, discovery, authentication, migration, files, messaging, or public API contracts.

Start the development infrastructure and five services:

```bash
./scripts/dev-up.sh
./scripts/check-infra.sh
./scripts/dev-services-up.sh
```

The service launcher rebuilds the current checkout unless
`LITETASK_SKIP_BUILD=true` is set. Logs are written to `logs/<service>.log`.

Run the Gateway smoke:

```bash
./scripts/smoke-gateway.sh
```

It verifies:

1. Nacos reports all five services as healthy.
2. Gateway serves the Identity, Core, Infra, AI, and Gateway OpenAPI documents.
3. Registration and login work through Gateway.
4. An authenticated request routes successfully to both Core and Infra.

Then run the Bruno collection:

```bash
cd integration-tests/bruno
npm ci
npm test
```

The default Bruno run does not call a real AI model and does not execute guarded cleanup.
It does create and mutate local test data. For reports, live AI, cleanup, and individual
folder commands, use the [Bruno collection guide](../../integration-tests/bruno/README.md).

Stop the stack after testing:

```bash
./scripts/dev-services-down.sh
./scripts/dev-down.sh
```

Run the stop commands from `backend/`; the preceding Bruno example changes directory.

---

## Live AI tests

Real-time model testing is separated from deterministic contract testing, so normal builds do not depend on the provider's latency, credentials, quotas, or model outputs.

### Ollama connectivity

`OllamaAiIntegrationTest` only runs when `LITETASK_RUN_OLLAMA_TESTS=true`. With a local
Ollama model already available:

```bash
LITETASK_RUN_OLLAMA_TESTS=true \
LITETASK_OLLAMA_BASE_URL=http://localhost:11434 \
LITETASK_AI_BASE_URL=http://localhost:11434/v1 \
LITETASK_AI_CHAT_MODEL=gemma4-e2b-128k \
mvn -Pintegration-tests verify
```

This adds real Ollama native and OpenAI-compatible endpoint checks to the integration
suite.

### Bruno model-backed endpoints

Start the five services with the intended AI provider, then explicitly select the
`AI-Live` folder and pass `aiLive=true`. The collection must first create the Identity,
Core, and Infra state on which the AI requests depend:

```bash
cd integration-tests/bruno
npx bru run Identity Core Infra AI-Live \
  --env local \
  --env-var aiLive=true \
  --bail
```

Live responses can vary in wording. Assertions should validate stable contracts such as
status, response shape, required IDs, and SSE framing rather than exact prose.

---

## Python services and demo scripts

The Maven commands above do not test the Python services. Use Python 3.12+ and
install each service's `.[dev]` in its own virtual environment. Keep the entire
checkout: tests read shared fixtures outside the service directory.

From `backend/ai-orchestrator`, after activating its environment:

```bash
python -m pip install -e ".[dev]"
python -m pytest -ra
python -m mypy
```

Database-backed Orchestrator tests require `TEST_DATABASE_URL`, for example
`postgresql+asyncpg://test_user:test_password@127.0.0.1:15436/ai_test`.
Provision that disposable database separately; the example is not a running service.
Use `TEST_REDIS_URL` for a dedicated Redis test instance where required. Inspect
the `-ra` summary for prerequisites and skips. Real model tests in
`tests/test_agent_prompts_live.py` require both `RUN_LIVE_MODEL_TESTS=1` and
`DEEPSEEK_API_KEY`. They consume provider credit and are disabled by default.

From `backend/billing-service`, after activating a separate environment:

```bash
python -m pip install -e ".[dev]"
python -m pytest -ra
python -m mypy
python -m ruff check .
```

For dedicated local billing dependencies, from that same directory:

```bash
docker compose -f compose.test.yml --profile nacos --profile mq up -d --wait postgres redis nacos rabbitmq
export BILLING_TEST_DATABASE_URL=postgresql+asyncpg://billing_test:billing_test@127.0.0.1:15435/billing_test
export BILLING_TEST_REDIS_URL=redis://127.0.0.1:16385/0
export BILLING_TEST_NACOS_URL=http://127.0.0.1:18848
export BILLING_TEST_RABBITMQ_URL=amqp://billing_test:billing_test@127.0.0.1:15685/
python -m pytest -ra
docker compose -f compose.test.yml --profile nacos --profile mq down
```

These are Bash commands; in PowerShell use `$env:NAME = 'value'` for each export.
The URLs belong only to the disposable test stack. Database tests can recreate
tables, Redis tests change counters, and the Nacos test temporarily updates policy.
Never supply business database, Redis, RabbitMQ or Nacos addresses. Missing optional
dependency settings cause explicit skips; document these with the result.

Offline demo-script checks, from `backend/`:

```bash
python -m unittest discover -s scripts/tests -v
```

These check seed/smoke helper behaviour with controlled inputs; they do not prove
that a live deployment, upload, model call or browser flow works. Use the
[manual acceptance guide](manual-acceptance.md) for those checks.

Test totals, JUnit reports and manual results are different from line/branch
coverage. No coverage percentage is claimed here. To reproduce a recorded result,
record the commit, command, dependency settings, pass/fail/skip totals and report
location. Never include credentials in the report.

## CI gates

### GitLab course repository

The root `.gitlab-ci.yml` is the course repository's active pipeline definition:

| Jobs | Checks |
|------|--------|
| `frontend-lint`, `frontend-tests`, `frontend-build` | ESLint, Vitest with JUnit output, TypeScript and Vite production build |
| `orchestrator-tests`, `orchestrator-types` | pytest with isolated PostgreSQL/Redis, and mypy |
| `billing-tests`, `billing-types`, `billing-lint` | pytest with dedicated PostgreSQL/Redis/Nacos/RabbitMQ, mypy and Ruff |
| `java-unit-tests` | Default Maven test suite; not the complete Java integration profile |
| `build-frontend`, `build-ai-orchestrator`, `build-billing-service`, `build-java-service` | Build eight application images with Kaniko; do not publish images |

Jobs are selected by changed paths; a passing pipeline may not have run every job.
Manual branch pipelines select the test jobs. Image builds run on `develop` and
when the configured Dockerfile/CI paths change. JUnit reports are retained for
frontend, Python and Java test jobs. A green pipeline is not evidence of a live
provider call, browser acceptance, or the complete Maven integration suite.

### GitHub production workflow

The production workflow splits backend verification into independent jobs:

| Job | What it runs | Output on GitHub Actions |
|-----|--------------|--------------------------|
| `backend` | Starts development infrastructure, then `mvn clean verify` for the default Surefire suite and build | Five service JAR artifacts |
| `backend-smoke` | Starts infrastructure and the downloaded service JARs, runs Gateway smoke, then pinned Bruno CLI 4.0.0 | Bruno JUnit XML; infrastructure/service logs on failure |
| `backend-it` | Runs `mvn -Pintegration-tests verify` against Testcontainers | Surefire and Failsafe reports |

The production publish job depends on both `backend-smoke` and `backend-it`, as well as
the frontend job. Bruno CI deliberately leaves `aiLive` and
`allowDestructiveCleanup` unset, so provider calls and cleanup do not enter the stable
gate.

---

## Adding or changing tests

- Put fast deterministic tests in a class ending in `Test`.
- Use `IntegrationTest` or `IT` when the test needs real infrastructure, migrations,
  messaging, multiple processes, or eventual consistency.
- Use Testcontainers for isolated Java integration dependencies. Do not couple those
  tests to a developer's existing Compose data.
- Replace real model calls in deterministic tests with the existing stubs/fakes. Keep
  provider connectivity checks behind an explicit opt-in.
- Avoid fixed sleeps for asynchronous behaviour. Use Awaitility in Java or bounded
  request polling in Bruno.
- Add Bruno requests to the correct folder, assign a deterministic `seq`, assert both
  HTTP status and response contract, and capture created IDs in a post-response script.
- Never commit API keys, JWTs, passwords other than documented local test fixtures, or
  generated environment state.
- Update the relevant OpenAPI export and Bruno request when a public controller contract
  changes.

---

## Troubleshooting

### Tests are skipped

Search the Maven output for `Tests run` and `Skipped`. Container-backed tests marked
`disabledWithoutDocker` skip when Docker cannot be reached. Start Docker and rerun.
The Ollama connectivity test also skips unless `LITETASK_RUN_OLLAMA_TESTS=true`.

### Testcontainers cannot start

Run the `docker version` command in the same shell that started Maven. On Docker Desktop, verify that:

The engine is running and Docker integration is enabled for the current WSL distribution. Before repeatedly pulling pgvector, RabbitMQ, MinIO, or Toxiproxy images, check that you have sufficient disk space.

### Gateway smoke returns 504 or times out

Inspect `logs/*.log` and verify Nacos has one reachable registration per service. Remove
stale registrations and restart:

```bash
LITETASK_DISCOVERY_IP=127.0.0.1 ./scripts/nacos-cleanup.sh
./scripts/dev-services-down.sh
./scripts/dev-services-up.sh
```

### An asynchronous test times out

Check the first upstream failure rather than increasing the polling limit immediately:

- RabbitMQ connection and queue/DLQ state.
- Consumer exceptions in `logs/core-service.log`, `logs/infra-service.log`, or
  `logs/ai-service.log`.
- PostgreSQL migration state.
- MinIO reachability and bucket/object creation.

Polling constraints exist to transform stalled workflows into actionable failures, rather than allowing CI to hang indefinitely.
