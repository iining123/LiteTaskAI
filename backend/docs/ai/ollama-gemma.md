# M13: Local Ollama + Gemma 4 E2B

M13 adds a reproducible optional local AI runtime for ai-service, with Google Gemma 4 E2B exposed through both the native Ollama API and the OpenAI-compatible `/v1` API. M14's `dev` profile now defaults chat to the configured cloud OpenAI-compatible endpoint; use the overrides below when testing Ollama.

The canonical context window for this milestone is **131072 tokens (128k)**, matching the published context limit of the `gemma4:e2b` Ollama model.

## Quick start

```bash
./scripts/setup-ollama.sh   # one command: start container, pull gemma4:e2b, build the 128k alias, pull nomic-embed-text
./scripts/check-ollama.sh   # end-to-end probe (native /api/chat + OpenAI-compatible /v1/chat/completions)
```

`setup-ollama.sh` is idempotent — every step checks for an existing artifact and prints
`[SKIP]` if it's already there. First-run wall-clock is dominated by the ~7.2 GB chat
model pull; subsequent runs finish in under a second.

The sections below explain what the script does and how to run the individual steps when
you need to debug them.

## Prerequisites

- Docker Desktop or Docker Engine with Compose V2
- Bash and `curl`
- NVIDIA GPU support configured for Docker Desktop or the NVIDIA Container Toolkit
- Enough VRAM/RAM for Gemma 4 E2B and 128k context

The official Ollama source tag is `gemma4:e2b`. This repository creates the local alias `gemma4-e2b-128k`; set `LITETASK_AI_CHAT_MODEL` to that alias after creation.

## Manual steps (what `setup-ollama.sh` does)

If you need to run a step individually — to debug a pull, to use a different base model,
or to operate without the script — these are the same commands the one-click script
issues, in the same order.

### Start Ollama

```bash
docker compose -f infra/docker-compose.ollama.yml up -d
```

The Compose service declares `gpus: all`, which requests all available NVIDIA GPU devices. Flash Attention, q8 KV cache and one parallel request are enabled by default to reduce the memory pressure of a 128k context. While a request is running, use `nvidia-smi` or inspect `docker logs litetask-ollama` to confirm that Ollama selected the GPU backend.

If the external `litetask-backend-net` network does not exist yet, start the base infra first:

```bash
./scripts/dev-up.sh
```

### Create the 128k model profile

```bash
docker compose -f infra/docker-compose.ollama.yml exec -T ollama ollama pull gemma4:e2b
docker compose -f infra/docker-compose.ollama.yml exec -T ollama \
  ollama create gemma4-e2b-128k -f /ollama/Modelfile.gemma4-e2b-128k
```

The Modelfile sets:

```text
PARAMETER num_ctx 131072
PARAMETER temperature 0.2
PARAMETER top_p 0.9
```

Host-side Ollama CLI users can run the same create step directly:

```bash
ollama pull gemma4:e2b
ollama create gemma4-e2b-128k -f infra/ollama/Modelfile.gemma4-e2b-128k
```

## ai-service configuration

Default M13 values are also listed in `.env.example`:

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
LITETASK_AI_READ_TIMEOUT=180s
```

`spring.ai.ollama.*` is used for the native Spring AI Ollama starter. `spring.ai.openai.*` remains configured for the OpenAI-compatible fallback endpoint at `http://localhost:11434/v1`.

Do not put real provider secrets in `.env.example`. Local Ollama does not require a real API key; `ollama-local` is only a non-secret placeholder for clients that require a value.

## Verify Ollama directly

Native Ollama endpoint:

```bash
curl http://localhost:11434/api/chat \
  -H 'Content-Type: application/json' \
  -d '{
    "model":"gemma4-e2b-128k",
    "messages":[{"role":"user","content":"用一句话说明 litetask 是什么"}],
    "stream":false
  }'
```

OpenAI-compatible endpoint:

```bash
curl http://localhost:11434/v1/models \
  -H 'Authorization: Bearer ollama-local'

curl http://localhost:11434/v1/chat/completions \
  -H 'Authorization: Bearer ollama-local' \
  -H 'Content-Type: application/json' \
  -d '{
    "model":"gemma4-e2b-128k",
    "messages":[{"role":"user","content":"用一句话说明 litetask 是什么"}],
    "temperature":0.2
  }'
```

To route ai-service chat calls through Spring AI's OpenAI-compatible client instead of `OllamaChatModel`, use:

```dotenv
LITETASK_AI_PROVIDER=ollama-openai-compatible
LITETASK_AI_MODEL_CHAT=openai
LITETASK_AI_MODEL_EMBEDDING=ollama
LITETASK_AI_BASE_URL=http://localhost:11434/v1
LITETASK_AI_API_KEY=ollama-local
LITETASK_AI_CHAT_MODEL=gemma4-e2b-128k
```

When these Ollama overrides are active, the native Spring AI Ollama client remains the preferred local route. Both routes use the same GPU-backed Ollama model.

End-to-end script:

```bash
./scripts/check-ollama.sh
```

## Verify ai-service

When ai-service is running:

```bash
curl http://localhost:8084/actuator/health
curl http://localhost:8084/api/v1/ai/providers/current
```

Startup and health logs include provider metadata:

```text
provider=ollama baseUrl=http://localhost:11434/v1 model=gemma4-e2b-128k contextWindow=131072 healthLatencyMs=...
```

Logs must never contain `LITETASK_AI_API_KEY`, `api-key`, Authorization headers, raw prompts or raw model responses.

## Tests

Default test runs do not require local Ollama:

```bash
mvn -pl ai-service -am test
```

Real Ollama integration tests are opt-in only:

```bash
LITETASK_RUN_OLLAMA_TESTS=true mvn -pl ai-service -Dtest=Ollama*IntegrationTest test
```

## Troubleshooting

- **`model not found`**: run `ollama list`, then set `LITETASK_AI_CHAT_MODEL` to the exact local tag.
- **Slow health checks or timeouts**: increase `LITETASK_AI_READ_TIMEOUT` or reduce context for a smaller local machine.
- **GPU not detected**: confirm `nvidia-smi` works on the host and Docker has GPU support enabled. Inspect `docker logs litetask-ollama` for the selected compute backend.
- **Out of memory**: 128k context still has a significant KV-cache cost. Lower `LITETASK_AI_CONTEXT_WINDOW` for local experimentation if necessary.
- **OpenAI-compatible endpoint fails**: verify your Ollama version exposes `/v1/chat/completions`; the native `/api/chat` path is still the primary Spring AI Ollama path.
