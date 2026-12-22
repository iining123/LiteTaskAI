# Local infrastructure

Docker Compose runs these tools for local development:

- PostgreSQL with pgvector
- Redis 8
- RabbitMQ Management
- Nacos standalone
- MinIO S3-compatible object storage
- MailHog
- Ollama (optional; see [ollama/README.md](ollama/README.md))

## Prerequisites

- Docker Desktop or Docker Engine with Compose V2
- Bash for the helper scripts, such as Git Bash, WSL, Linux, or macOS
- `curl` for `scripts/check-infra.sh` and `scripts/check-ollama.sh`

The default settings should work on most computers. Copy `.env.example` to `.env` only
if you need to change a port, image version, or password.

The default PostgreSQL image is version 16 with pgvector. Change
`POSTGRES_IMAGE_TAG` in `.env` if you need another version.

## Start

From the repository root:

```bash
./scripts/dev-up.sh
```

The script starts the containers in this order:

```text
postgres -> redis -> rabbitmq -> nacos -> minio -> mailhog
```

Or run Docker Compose directly:

```bash
docker compose -f infra/docker-compose.infra.yml up -d
```

## Check

```bash
./scripts/check-infra.sh
```

This checks that PostgreSQL, pgvector, Redis, RabbitMQ, Nacos, MinIO, and MailHog are
working.

To start the optional Ollama service:

```bash
docker compose -f infra/docker-compose.ollama.yml up -d
./scripts/check-ollama.sh
```

Ollama will try to use the available NVIDIA GPUs. See
[ollama/README.md](ollama/README.md) for setup and model commands.

## Stop

```bash
./scripts/dev-down.sh
```

## Reset

This removes containers and named volumes, then starts a fresh environment:

```bash
./scripts/dev-reset.sh
```

## Local URLs

| Component | URL | Credentials |
| --- | --- | --- |
| PostgreSQL | `localhost:5432` | `litetask / litetask_dev_password`, db `litetask_backend` |
| Redis 8 | `localhost:6379` | password `litetask_redis_password` |
| RabbitMQ Console | `http://localhost:15672` | `litetask / litetask_dev_password` |
| Nacos Console | `http://localhost:8848/nacos` | `nacos / nacos` |
| MinIO S3 API | `http://localhost:9000` | `litetask_minio / litetask_minio_password` |
| MinIO Console | `http://localhost:9001` | `litetask_minio / litetask_minio_password` |
| MailHog | `http://localhost:8025` | none |
| Ollama | `http://localhost:11434` | optional M13 runtime, native API |
| Ollama OpenAI-compatible API | `http://localhost:11434/v1` | `/models` and `/chat/completions` |

## Check services by hand

```bash
docker compose -f infra/docker-compose.infra.yml exec -T postgres \
  psql -U litetask -d litetask_backend -c "select version();"

docker compose -f infra/docker-compose.infra.yml exec -T postgres \
  psql -U litetask -d litetask_backend -c "select extname from pg_extension where extname = 'vector';"

docker compose -f infra/docker-compose.infra.yml exec -T redis \
  redis-cli -a litetask_redis_password ping

curl -u litetask:litetask_dev_password http://localhost:15672/api/overview
curl http://localhost:8848/nacos/
curl http://localhost:9000/minio/health/ready
curl http://localhost:9001/
curl http://localhost:8025/api/v2/messages
```

The Docker Compose project is named `litetask-backend-infra`. Its network is named
`litetask-backend-net`, and Ollama uses the same network.

PostgreSQL creates five database schemas: identity, core, infra, ai, and rag. MinIO
stores files for infra-service.
