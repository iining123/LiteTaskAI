# LiteTask

This directory contains the related services for LiteTask AI. The backend is built with
Spring Boot and Spring Cloud and is divided into five services: Gateway, Identity, Core,
Infrastructure, and AI.

---

## Backend Architecture

```mermaid
graph TD
    Client[Web / Mobile Client] --> Gateway[gateway-service :8080]
    Gateway --> Identity[identity-service :8081]
    Gateway --> Core[core-service :8082]
    Gateway --> Infra[infra-service :8083]
    Gateway --> AI[ai-service :8084]
    Identity --> Redis[Redis 8]
    Identity --> PostgreSQL[(PostgreSQL)]
    Core --> Redis
    Core --> PostgreSQL
    Core --> RabbitMQ[RabbitMQ]
    Infra --> Redis
    Infra --> PostgreSQL
    Infra --> RabbitMQ
    Infra --> MinIO[MinIO S3 API]
    AI --> PostgreSQL
    AI --> Ollama[Ollama / OpenAI-compatible API]
    AI --> RabbitMQ
    AI --> MinIO
    RabbitMQ --> Infra
```

Component summaries:

| Service                 | Port | Responsibility |
|------------------|------|-----------------------|
|  gateway-service | 8080 | Route aggregation, JWT validation, rate limiting, traceId propagation, aggregated Swagger UI |
| identity-service | 8081 | Registration, login, refresh token, password reset, authentication logging |
| core-service     | 8082 | User profiles, Workspaces, Projects, Issues, Comments, Labels, Activity log, Local outbox events |
| infra-service    | 8083 | File upload/download (MinIO / AWS S3), Notifications, Email (MailHog), Async export jobs |
| ai-service       | 8084 | AI chat (Spring AI ChatClient), SSE streaming, RAG (pgvector), AI usage logging |

(Due to the time limit, some of the functions are not achieved fully and could be improved in the future work.)


---

## Quick Start

### Prerequisites

- **Java 21** (sdkman / adoptium / homebrew)
- **Apache Maven 3.9+**
- **Docker Desktop** with Compose V2 (Linux / macOS / Windows)
- **Node.js 20+** and npm (for Bruno API tests)
- **curl**, **bash**

### 1. Start infrastructure

To start the whole local stack in one go (infra + Ollama + all five services):

```bash
./scripts/dev-all-up.sh
```

Set `OLLAMA_SKIP_PULL=true` if you want the launcher to start Ollama without downloading
missing model weights on a cold machine.

Or start each layer separately:

```bash
./scripts/dev-up.sh
```

This starts PostgreSQL (with pgvector), Redis, RabbitMQ, Nacos, MinIO, and MailHog. Check status:

```bash
./scripts/check-infra.sh
```

For the optional local AI runtime (Ollama + Gemma 4 E2B):

```bash
./scripts/setup-ollama.sh   # pull base model + build gemma4-e2b-128k + pull embedding model
./scripts/check-ollama.sh   # end-to-end probe
```

`setup-ollama.sh` is idempotent — re-running skips work that is already done. The first
run downloads ~7.5 GB of model weights.

See [docs/ai/ollama-gemma.md](docs/ai/ollama-gemma.md) for full Ollama setup.

### 2. Build and start services

First install the common modules (required for first-time builds from a clean checkout):

```bash
mvn install -DskipTests
```

Then bring up all five services with one command:

```bash
./scripts/dev-services-up.sh   # builds any missing jars, starts gateway/identity/core/infra/ai, waits for each port
./scripts/dev-services-down.sh # graceful stop
```

The launcher writes per-service logs to `logs/<service>.log` and PIDs to
`logs/<service>.pid` so the matching `down` script can stop them. It also performs a
quick aggregated-OpenAPI smoke through the gateway and reports any service that did not
become reachable.

> **One-off rebuild & restart of a single service for hot-iteration** — when you want to re-run a single service against live code without restarting the other four, use `mvn -pl <service> spring-boot:run` in a dedicated terminal after stopping just that service's PID from `logs/<service>.pid`.

> Each service registers with Nacos at startup. The gateway discovers them via `lb://` URIs and picks up registrations lazily, so launch order doesn't matter once Nacos is up — the script kicks off identity/core/infra/ai/gateway in parallel.

> On WSL2 / multi-NIC hosts all five services honor `LITETASK_DISCOVERY_IP` (default `127.0.0.1`) so they register a reachable address with Nacos instead of a host-only IP. If the gateway starts routing to stale/unreachable instances (random `504`/timeouts on aggregated OpenAPI), stop the services, run `LITETASK_DISCOVERY_IP=127.0.0.1 ./scripts/nacos-cleanup.sh` to purge old registrations, then restart.

### 3. Demo walkthrough

```bash
# Register
curl -X POST http://localhost:8080/api/v1/auth/register \
  -H "Content-Type: application/json" \
  -d '{"email":"adam@example.com","password":"Secret1234!","displayName":"Adam"}'

# Login
TOKEN=$(curl -s -X POST http://localhost:8080/api/v1/auth/login \
  -H "Content-Type: application/json" \
  -d '{"email":"adam@example.com","password":"Secret1234!"}' | jq -r '.data.accessToken')

# Create workspace
WS=$(curl -s -X POST http://localhost:8080/api/v1/workspaces \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"name":"My Workspace","description":"Demo workspace"}' | jq -r '.data.id')

# Create project under the workspace
PROJ=$(curl -s -X POST "http://localhost:8080/api/v1/workspaces/$WS/projects" \
  -H "Authorization: Bearer $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"name":"Demo Project","identifier":"DEMO"}' | jq -r '.data.id')
```

See [demo-script.md](demo-script.md) for the full 14-step demo.

---

## Services

| # | Service | Tech | Port | Swagger |
|---|---------|------|------|---------|
| 1 | **gateway-service** | Spring Cloud Gateway, WebFlux | 8080 | [aggregated Swagger UI](http://localhost:8080/swagger-ui.html) |
| 2 | **identity-service** | Spring Boot, MyBatis-Plus, Flyway | 8081 | [direct Swagger](http://localhost:8081/swagger-ui.html) |
| 3 | **core-service** | Spring Boot, MyBatis-Plus, Flyway, RabbitMQ | 8082 | [direct Swagger](http://localhost:8082/swagger-ui.html) |
| 4 | **infra-service** | Spring Boot, MyBatis-Plus, Flyway, RabbitMQ, S3 SDK | 8083 | [direct Swagger](http://localhost:8083/swagger-ui.html) |
| 5 | **ai-service** | Spring Boot, Spring AI, RabbitMQ, pgvector | 8084 | [direct Swagger](http://localhost:8084/swagger-ui.html) |

### Gateway routes

The gateway evaluates routes in declared order and uses explicit `order` overrides for the cross-cutting subpaths (`/api/v1/projects/*/documents`, `/api/v1/issues/*/attachments`) that belong to infra-service even though their prefix would otherwise match core-service.

| Path prefix | Target service |
|-------------|---------------|
| `/api/v1/auth/**` | identity-service |
| `/api/v1/issues/*/attachments/**`, `/api/v1/projects/*/documents/**` | infra-service (declared first to win against the core catch-all) |
| `/api/v1/users/**`, `/api/v1/workspaces/**`, `/api/v1/projects/**`, `/api/v1/issues/**`, `/api/v1/comments/**` | core-service |
| `/api/v1/files/**`, `/api/v1/notifications/**`, `/api/v1/exports/**` | infra-service |
| `/api/v1/ai/**` | ai-service |
| `/v3/api-docs/{identity,core,infra,ai}` | corresponding service's OpenAPI (gateway's own docs live at `/v3/api-docs/gateway`) |

---

## Testing

Run the following commands from `backend/`.

The default unit and component suite:

```bash
mvn test
```

The integration suite, which requires a running Docker daemon for Testcontainers:

```bash
mvn -Pintegration-tests verify
```

For full-stack checks, start the infrastructure and all five services before running
the Gateway smoke and Bruno API suites:

```bash
./scripts/dev-all-up.sh
./scripts/smoke-gateway.sh
cd integration-tests/bruno
npm ci
npm test
```

The default Bruno run creates local test data but does not call a live AI model or run
the guarded cleanup collection. See the
[Backend Testing Guide](docs/testing/README.md) for prerequisites, targeted Maven
commands, CI coverage, live AI tests, and troubleshooting. See the
[Bruno Collection Guide](integration-tests/bruno/README.md) for collection ordering,
environment variables, and opt-in cleanup.

---

## Documentation

| Document | Description |
|----------|-------------|
| [docs/testing/README.md](docs/testing/README.md) | Unit, integration, smoke, Bruno, live AI, and CI test guide |
| [integration-tests/bruno/README.md](integration-tests/bruno/README.md) | Bruno API collection usage, ordering, and safety switches |
| [docs/api/swagger.md](docs/api/swagger.md) | Swagger UI setup, JWT Authorize, SSE debugging, OpenAPI endpoints |
| [docs/api/openapi/](docs/api/openapi/) | Exported OpenAPI JSON for all 5 services |
| [docs/api/curl-examples.md](docs/api/curl-examples.md) | Core API curl examples |
| [docs/api/ai-ollama-test.md](docs/api/ai-ollama-test.md) | AI provider integration testing |
| [docs/db/README.md](docs/db/README.md) | Database schema and table documentation |
| [docs/mq/README.md](docs/mq/README.md) | RabbitMQ exchange / queue / routing key documentation |
| [docs/rag/README.md](docs/rag/README.md) | RAG indexing, retrieval, and prompt strategy |
| [docs/deploy/README.md](docs/deploy/README.md) | Local and production deployment configuration |
| [docs/ai/ollama-gemma.md](docs/ai/ollama-gemma.md) | Ollama + Gemma 4 E2B local setup |

---

## Tech Stacks

| Category | Choice |
|----------|--------|
| **Language** | Java 21 |
| **Framework** | Spring Boot 3, Spring Cloud Gateway, Spring AI |
| **Database** | PostgreSQL 16 + pgvector |
| **ORM** | MyBatis-Plus |
| **Migration** | Flyway |
| **Cache** | Redis 8 |
| **Message Queue** | RabbitMQ (topic exchange + DLQ) |
| **Service Discovery** | Nacos |
| **Object Storage** | MinIO (dev) / AWS S3 (prod) |
| **AI** | Spring AI ChatClient + Ollama / OpenAI-compatible provider |
| **Vector Store** | pgvector (HNSW cosine) |
| **Auth** | JWT (bearer token) |
| **Email Dev** | MailHog |
| **API Docs** | Springdoc OpenAPI + Swagger UI (aggregated at Gateway) |
| **Build** | Maven multi-module |

---

## License

[GNU Affero General Public License v3.0](LICENSE)
