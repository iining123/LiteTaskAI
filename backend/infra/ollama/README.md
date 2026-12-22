# Local Ollama setup

This folder sets up Gemma 4 E2B in Ollama. The model can read up to 128k tokens.

## Prerequisites

- Docker Desktop or Docker Engine with Compose V2
- Bash and `curl` for `scripts/check-ollama.sh`
- NVIDIA GPU support configured for Docker Desktop or the NVIDIA Container Toolkit
- Enough VRAM/RAM for Gemma 4 E2B and `num_ctx 131072`

The model name may be different on your computer. Run `ollama list` and use the exact
name shown there.

## Start Ollama with Docker

The full development stack provisions both required models automatically through the
one-shot `ollama-init` service. Run this from `backend/`:

```bash
docker compose -f docker-compose.dev.yml up -d --build
```

On a cold cache this pulls roughly 7.5 GB before `ai-service` and `gateway-service`
start. Subsequent runs reuse `infra/data/ollama`.

For the standalone Ollama stack, run this from `backend/`:

```bash
docker compose -f infra/docker-compose.ollama.yml up -d
```

If the shared network does not exist yet, start the base infra once first:

```bash
./scripts/dev-up.sh
```

The service will try to use an NVIDIA GPU. It also uses settings that lower memory use.
Run `docker logs litetask-ollama` or `nvidia-smi` while the model is answering to check
GPU use.

## Pull and create the 128k model profile

```bash
docker compose -f infra/docker-compose.ollama.yml exec -T ollama ollama pull gemma4:e2b
docker compose -f infra/docker-compose.ollama.yml exec -T ollama \
  ollama create gemma4-e2b-128k -f /ollama/Modelfile.gemma4-e2b-128k
```

If Ollama is installed on your computer, you can also run:

```bash
ollama pull gemma4:e2b
ollama create gemma4-e2b-128k -f infra/ollama/Modelfile.gemma4-e2b-128k
```

Inside the container, the `infra/ollama` folder is available at `/ollama`.

## Configure ai-service

Put these values in `.env` to use local Ollama:

```dotenv
LITETASK_AI_PROVIDER=ollama
LITETASK_AI_PROFILE=ollama-local
LITETASK_AI_MODEL_CHAT=ollama
LITETASK_AI_MODEL_EMBEDDING=ollama
LITETASK_AI_BASE_URL=http://localhost:11434/v1
LITETASK_AI_API_KEY=ollama-local
LITETASK_OLLAMA_BASE_URL=http://localhost:11434
LITETASK_AI_CHAT_MODEL=gemma4-e2b-128k
LITETASK_AI_EMBEDDING_MODEL=nomic-embed-text
LITETASK_AI_CONTEXT_WINDOW=131072
LITETASK_AI_MAX_OUTPUT_TOKENS=4096
LITETASK_AI_TIMEOUT=180s
```

Ollama does not need an API key. Some client code still asks for one, so this setup uses
`ollama-local` as a fake local value.

## OpenAI-compatible API

Ollama also provides an API that uses the OpenAI request format:

```bash
curl http://localhost:11434/v1/models \
  -H 'Authorization: Bearer ollama-local'

curl http://localhost:11434/v1/chat/completions \
  -H 'Authorization: Bearer ollama-local' \
  -H 'Content-Type: application/json' \
  -d '{
    "model": "gemma4-e2b-128k",
    "messages": [{"role": "user", "content": "Reply ok."}],
    "stream": false
  }'
```

To make ai-service connect to this API:

```dotenv
LITETASK_AI_PROVIDER=ollama-openai-compatible
LITETASK_AI_MODEL_CHAT=openai
LITETASK_AI_MODEL_EMBEDDING=ollama
LITETASK_AI_BASE_URL=http://localhost:11434/v1
LITETASK_AI_API_KEY=ollama-local
LITETASK_AI_CHAT_MODEL=gemma4-e2b-128k
```

## Check

```bash
./scripts/check-ollama.sh
```

The script checks that:

1. `/api/tags` is reachable.
2. The chat model exists.
3. The normal Ollama chat API returns a response.
4. `/v1/models` works.
5. `/v1/chat/completions` works.
6. ai-service shows the AI provider in its health result, if ai-service is running.

## Stop

```bash
docker compose -f infra/docker-compose.ollama.yml down
```

## Local URLs

| Component | URL | Notes |
| --- | --- | --- |
| Ollama native API | `http://localhost:11434` | `/api/tags`, `/api/chat` |
| OpenAI-compatible API | `http://localhost:11434/v1` | `/models`, `/chat/completions` |
| ai-service health | `http://localhost:8084/actuator/health` | includes Ollama health when service is running |

## Troubleshooting

- **Model missing:** run `ollama list` and set `LITETASK_AI_CHAT_MODEL` to the exact name.
- **GPU not found:** check that `nvidia-smi` works and Docker has GPU support.
  `docker logs litetask-ollama` shows the selected compute backend.
- **Not enough memory or slow answers:** lower `LITETASK_AI_CONTEXT_WINDOW`.
- **Timeouts:** increase `LITETASK_AI_READ_TIMEOUT` and `LITETASK_AI_TIMEOUT`.
- **API key is not in the logs:** this is normal. The logs only show basic model and
  timing information.
