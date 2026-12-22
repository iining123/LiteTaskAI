# Deployment

You can run LiteTask in two ways:

1. On your own computer for development.
2. On a server for production.

For local development, Docker runs the databases and other tools. Maven runs the five
backend services. Production uses the Spring `prod` profile and keeps passwords and
keys outside the code.

## 1. Local development

### Prerequisites

| Component | Recommended version |
|-----------|----------------------|
| OS | Linux / macOS / Windows (WSL2 recommended) |
| Java | 21 (set `JAVA_HOME`) |
| Maven | 3.9+ |
| Docker | Engine 24 + Compose V2 |
| `curl`, `bash`, `jq` | for the demo and health-check scripts |

### Start Docker services

```bash
./scripts/dev-up.sh
./scripts/check-infra.sh
```

The first script starts PostgreSQL, Redis, RabbitMQ, Nacos, MinIO, and MailHog. The
second script checks that they are working.

### Change local settings

You do not need a `.env` file for the normal local setup. Make one from `.env.example`
only when you need different ports, image versions, or passwords. Never commit real
passwords or API keys.

Set these two values in the terminal:

- `LITETASK_AI_API_KEY` — for the OpenAI-compatible dev provider.
- `LITETASK_STORAGE_S3_SECRET_KEY` — when pointing at a real S3.

### Start the backend

Run this once after a new checkout:

```bash
mvn install -DskipTests
```

Then open five terminals and run one service in each:

```bash
mvn -pl gateway-service spring-boot:run
mvn -pl identity-service spring-boot:run
mvn -pl core-service spring-boot:run
mvn -pl infra-service spring-boot:run
mvn -pl ai-service spring-boot:run
```

The order does not matter after Nacos has started.

#### If Nacos uses the wrong IP

Nacos may choose the wrong IP on WSL2, Docker Desktop, Hyper-V, or a computer using a
VPN. The gateway will then fail to connect to the backend services.

You can set the IP yourself. The normal local value is `127.0.0.1`.

```bash
# Force registration on loopback (single-host dev)
export LITETASK_DISCOVERY_IP=127.0.0.1
mvn -pl gateway-service spring-boot:run

# Or use the host's primary LAN IP (LAN dev / docker bridge)
export LITETASK_DISCOVERY_IP=192.168.1.20
```

If the wrong IP is already in Nacos, clear the old entries:

```bash
./scripts/nacos-cleanup.sh        # removes all LiteTask service instances
```

Restart the services, then open the
[Nacos service page](http://localhost:8848/nacos/#/serviceManagement). Each service
should appear once with the correct IP.

### Verify

```bash
curl http://localhost:8080/actuator/health  # gateway
curl http://localhost:8081/actuator/health  # identity
curl http://localhost:8082/actuator/health  # core
curl http://localhost:8083/actuator/health  # infra
curl http://localhost:8084/actuator/health  # ai
```

Each command should return `{"status":"UP"}`.

### Tear down

```bash
./scripts/dev-down.sh    # stops containers, keeps volumes
./scripts/dev-reset.sh   # stops AND removes volumes (DB wiped)
```

---

## 2. Run in production

### Docker deployment from the current checkout

The consolidated launcher builds all service images from the current working tree and
waits for the complete stack to become healthy:

```bash
# Local full-stack Docker deployment
./scripts/docker-all-up.sh dev

# Production-style Compose deployment (required secrets must be set first)
./scripts/docker-all-up.sh prod
```

By default the launcher reads `.env`. Select another env file without copying secrets
into the shell:

```bash
LITETASK_ENV_FILE=.env.production ./scripts/docker-all-up.sh prod
```

Relative env paths are resolved from the repository root and are also passed to Docker
Compose. Set `LITETASK_DOCKER_CONFIG_ONLY=true` to validate the env and resolved Compose
model without building images or changing containers.

`Dockerfile` includes every Maven reactor module, including `retention-e2e`, so Maven can
resolve the parent module graph while packaging an individual runtime service. Flyway then
applies the Core V6, Infra V6/V7, and AI V4 retention migrations when their services start.

The launcher rebuilds images by default. Set `LITETASK_DOCKER_SKIP_BUILD=true` only for an
intentional restart of previously built images.

### Retention rollout controls

Both Compose files expose the complete retention configuration. Defaults preserve the
safe staged rollout: APIs and soft deletion are active, Core purge runs in dry-run mode,
and irreversible object cleanup remains disabled.

```bash
LITETASK_RETENTION_PERIOD=P30D
LITETASK_RETENTION_PURGE_ENABLED=true
LITETASK_RETENTION_PURGE_DRY_RUN=true
LITETASK_RETENTION_OBJECT_CLEANUP_ENABLED=false
```

After reviewing the Core dry-run backlog and confirming backups/metrics, promote the
workers in this order:

```bash
# 1. Enable physical Core purge
export LITETASK_RETENTION_PURGE_DRY_RUN=false
./scripts/docker-all-up.sh prod

# 2. After purge events and cleanup tasks look healthy, enable S3 cleanup
export LITETASK_RETENTION_OBJECT_CLEANUP_ENABLED=true
./scripts/docker-all-up.sh prod
```

Do not shorten `LITETASK_RETENTION_PERIOD` on an existing deployment as an ad-hoc cleanup
mechanism. Existing rows retain their stamped `purge_after`; policy changes should follow
the migration and rollout process.

### Spring profiles

Set the Spring profile to `prod` for all five services. Swagger is off by default in
this profile. You can still change settings with environment variables.

```bash
SPRING_PROFILES_ACTIVE=prod \
LITETASK_SWAGGER_ENABLED=false \
java -jar gateway-service/target/gateway-service-1.0.0-SNAPSHOT.jar
```

If you turn Swagger on, make sure only your team can open it.

### Passwords and keys

Keep production passwords and keys in a secret manager, such as AWS Secrets Manager,
Vault, or Kubernetes Secrets. Pass them to the app as environment variables.

| Variable | Service(s) | Notes |
|----------|------------|-------|
| `SPRING_DATASOURCE_URL` | all (DB-bound) | per-service points at same DB, different schema |
| `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD` | all (DB-bound) | dedicated app role recommended |
| `SPRING_DATA_REDIS_HOST`, `SPRING_DATA_REDIS_PORT`, `SPRING_DATA_REDIS_PASSWORD` | all | |
| `SPRING_RABBITMQ_HOST`, `_PORT`, `_USERNAME`, `_PASSWORD`, `_VIRTUAL_HOST` | core, infra, ai, identity | |
| `LITETASK_JWT_SECRET` | gateway, identity | **at least 32 bytes** of high-entropy random data |
| `LITETASK_AI_API_KEY` | ai | OpenAI-compatible provider secret |
| `LITETASK_STORAGE_S3_ACCESS_KEY`, `LITETASK_STORAGE_S3_SECRET_KEY` | infra, ai | |

The example password and JWT key in the YAML files are only for local development.
Replace them in production.

### Service discovery

Set the Nacos server address on each service:

```bash
SPRING_CLOUD_NACOS_DISCOVERY_SERVER_ADDR=nacos-1.example.com:8848,nacos-2.example.com:8848
```

If you do not use Nacos, turn service discovery off. Then replace the gateway's
`lb://` routes with fixed service URLs in `gateway-service/application.yml`.

### Logging

Set `LOG_PATH` to your log directory and `LOG_FORMAT=json` to emit structured logs:

```bash
LOG_PATH=/var/log/litetask LOG_FORMAT=json \
java -jar ...
```

JSON logs include `traceId`, `userId`, `service`, `path`, `status`, `durationMs`, and
the sanitised request preview (when body logging is enabled).

---

## 3. MinIO → AWS S3 switch

To use AWS S3 instead of local MinIO, set:

```bash
LITETASK_STORAGE_TYPE=aws-s3
LITETASK_STORAGE_S3_ENDPOINT=https://s3.<region>.amazonaws.com   # or omit to use the default
LITETASK_STORAGE_S3_REGION=<region>                              # e.g. ap-southeast-2
LITETASK_STORAGE_S3_ACCESS_KEY=<aws-access-key>
LITETASK_STORAGE_S3_SECRET_KEY=<aws-secret-key>

# bucket names — must exist with the correct lifecycle / encryption policy
LITETASK_STORAGE_BUCKET_FILES=litetask-files-prod
LITETASK_STORAGE_BUCKET_DOCUMENTS=litetask-documents-prod
LITETASK_STORAGE_BUCKET_EXPORTS=litetask-exports-prod
LITETASK_STORAGE_BUCKET_RAG=litetask-rag-documents-prod
```

Notes:

- Set `path-style-access=false` (default) for AWS; MinIO requires `true`.
- Configure SSE-S3 or SSE-KMS in the bucket policy.
- Required IAM permissions are `s3:PutObject`, `s3:GetObject`, `s3:DeleteObject`, and
  `s3:ListBucket` on the configured buckets.
- Supply credentials with environment variables, IAM Roles for Service Accounts, or
  an instance profile.

### File downloads and upload size

`GET /api/v1/files/{fileId}/download` streams files through infra-service. Add
`?disposition=inline` to display images, PDF and plain text in the browser; other types still
download.

Files over 5 MB are redirected to a presigned object-store URL only when browsers can reach the
store: on AWS S3, or when `LITETASK_STORAGE_S3_PUBLIC_ENDPOINT` is set (e.g.
`https://files.example.com` behind a reverse proxy to MinIO). In the Docker stack MinIO is
`http://minio:9000`, which browsers cannot resolve, so it stays blank and everything is streamed.

Uploads are capped at 50 MB per file (`LITETASK_UPLOAD_MAX_FILE_SIZE`) and 55 MB per request
(`LITETASK_UPLOAD_MAX_REQUEST_SIZE`) in infra-service, and at 60 MB by the frontend nginx
(`client_max_body_size`). Per-category limits (20 MB attachments, 50 MB documents, 5 MB images) are
enforced by `FileValidationService`. A request over the multipart limit returns 413.

---

## 4. Database in production

| Concern | Recommendation |
|---------|----------------|
| Engine | PostgreSQL 15+ with `pgvector` 0.5+ |
| Pooling | HikariCP defaults; tune `maximumPoolSize` per service based on load |
| Backup | Daily logical (`pg_dump`) + WAL archiving; test restore quarterly |
| Vacuum | Auto-vacuum is sufficient; consider `pg_repack` on `rag.rag_records` if you delete heavily |
| Migration | Flyway runs on service startup; pin `baseline-on-migrate=false` once schemas exist |

The `infra/postgres/init/00-init.sql` script creates the five schemas and installs
pgvector. Run it once when setting up the production database. Then turn
`baseline-on-migrate` off.

---

## 5. AI provider in production

There are three options:

### A. Official OpenAI API

For a local full-stack Docker deployment, start from the secret-safe template:

```bash
cp .env.openai.example .env.openai
# Set OPENAI_API_KEY and OPENAI_CHAT_MODEL in .env.openai.
./scripts/docker-all-up-openai.sh
```

The wrapper uses OpenAI for both chat and embeddings and delegates the actual build,
Compose validation, readiness wait, and Gateway check to `docker-all-up.sh`. It accepts
another file as its first argument. In dev it applies `docker-compose.ai-api.yml`, so a
fresh OpenAI deployment neither starts nor waits for Ollama. For a production Compose
deployment (where the env file must also contain all production secrets), use:

```bash
LITETASK_DEPLOYMENT=prod ./scripts/docker-all-up-openai.sh .env.production
```

The wrapper uses these OpenAI settings:

```bash
LITETASK_AI_PROVIDER=openai
LITETASK_AI_PROFILE=openai-api
LITETASK_AI_MODEL_CHAT=openai
LITETASK_AI_MODEL_EMBEDDING=openai
LITETASK_AI_BASE_URL=https://api.openai.com
LITETASK_AI_CHAT_MODEL=<OpenAI-chat-model>
LITETASK_AI_EMBEDDING_MODEL=text-embedding-3-small
LITETASK_AI_EMBEDDING_DIMENSIONS=768
```

The dimension is required because the current RAG column is `VECTOR(768)`. OpenAI's
`text-embedding-3` models support requesting a reduced dimension; do not change this
value until the pgvector schema and existing data have been migrated together. See the
[OpenAI embeddings guide](https://developers.openai.com/api/docs/guides/embeddings#how-to-get-embeddings)
for the API's `dimensions` behavior.

### B. Other OpenAI-compatible providers

The generic launcher supports providers such as DeepSeek, Volcengine, an internal AI
gateway, or any other endpoint implementing the OpenAI-compatible Chat Completions
request/response format:

```bash
cp .env.ai-api.example .env.ai-api
# Fill in the provider URL, key, model, paths and embedding mode.
./scripts/docker-all-up-ai-api.sh
```

The important provider fields are fully env-driven:

```bash
AI_API_PROVIDER=openai-compatible
AI_API_BASE_URL=https://api.example.com
AI_API_KEY=<secret>
AI_API_CHAT_MODEL=<provider-model-name>
AI_API_COMPLETIONS_PATH=/v1/chat/completions
```

Choose one RAG embedding mode:

```bash
# Provider also offers OpenAI-compatible embeddings; Ollama is omitted in dev.
AI_API_EMBEDDING_MODE=api
AI_API_EMBEDDING_MODEL=<provider-embedding-model>
AI_API_EMBEDDINGS_PATH=/v1/embeddings
AI_API_EMBEDDING_DIMENSIONS=768

# Or keep Ollama only for embeddings when the remote provider is chat-only.
AI_API_EMBEDDING_MODE=ollama
OLLAMA_EMBEDDING_MODEL=nomic-embed-text
OLLAMA_BASE_URL=http://ollama:11434
```

If the provider's base URL includes `/v1` or another prefix, match the paths to it. For
example, use base URL `https://api.example.com/v1` with path `/chat/completions`.
Providers that do not follow the OpenAI format need their own Spring AI model starter.

### C. Self-hosted Ollama

```bash
LITETASK_AI_PROVIDER=ollama
LITETASK_AI_MODEL_CHAT=ollama
LITETASK_AI_MODEL_EMBEDDING=ollama
LITETASK_OLLAMA_BASE_URL=http://ollama.internal:11434
LITETASK_AI_CHAT_MODEL=gemma4-e2b-128k
LITETASK_AI_EMBEDDING_MODEL=nomic-embed-text
LITETASK_AI_CONTEXT_WINDOW=131072
```

GPU prerequisites and model pull steps: [docs/ai/ollama-gemma.md](../ai/ollama-gemma.md).
The Ollama compose file asks Docker to use all GPUs. NVIDIA computers also need the
NVIDIA Container Toolkit.

---

## 6. Quick test after deployment

```bash
BASE=https://<your-gateway-host>

# Health
curl -fsS $BASE/actuator/health

# Auth flow
curl -fsS -X POST $BASE/api/v1/auth/register -H "Content-Type: application/json" \
  -d '{"email":"smoke@example.com","password":"Secret1234!","displayName":"Smoke"}'

TOKEN=$(curl -s -X POST $BASE/api/v1/auth/login -H "Content-Type: application/json" \
  -d '{"email":"smoke@example.com","password":"Secret1234!"}' | jq -r '.data.accessToken')

# Authorized call
curl -fsS $BASE/api/v1/users/me -H "Authorization: Bearer $TOKEN"

# Swagger gating (should 404 in prod)
curl -s -o /dev/null -w "%{http_code}\n" $BASE/swagger-ui.html
# expected: 404
```

The last command should return 404. If it returns 200, Swagger is still on.
