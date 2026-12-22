
This is a guide to quickly view and test LiteTask AI’s backend APIs through Swagger and OpenAPI. 
It explains how to access the API documentation for the Gateway and individual backend services, use a JWT token to test protected endpoints, and check the AI streaming function with curl since Swagger does not display live SSE responses effectively. 
It also briefly demonstrates environment settings and some common connection problems, helping developers to understand how the frontend communicates with LiteTask AI’s backend services.

# Swagger / OpenAPI

LiteTask enables Swagger UI and OpenAPI docs by default for `dev` and `local` style runs. The `prod` profile disables them by default.

## Access URLs

Gateway aggregated Swagger UI:

- `http://localhost:8080/swagger-ui.html`
- `http://localhost:8080/swagger-ui/index.html`

Gateway aggregated OpenAPI entries:

- Gateway: `http://localhost:8080/v3/api-docs/gateway`
- Identity: `http://localhost:8080/v3/api-docs/identity`
- Core: `http://localhost:8080/v3/api-docs/core`
- Infra: `http://localhost:8080/v3/api-docs/infra`
- AI: `http://localhost:8080/v3/api-docs/ai`

Direct service Swagger UI, useful during local service development:

- Identity service: `http://localhost:8081/swagger-ui.html`
- Core service: `http://localhost:8082/swagger-ui.html`
- Infra service: `http://localhost:8083/swagger-ui.html`
- AI service: `http://localhost:8084/swagger-ui.html`

## JWT Authorize

1. Open the gateway Swagger UI.
2. Select the service document from the top-right Swagger UI definition selector.
3. Click `Authorize`.
4. Paste only the JWT value into the `bearerAuth` field. Do not include the `Bearer ` prefix.
5. Click `Authorize`, then close the dialog and call protected APIs.

Swagger UI sends the token as:

```http
Authorization: Bearer <jwt>
```

## Profiles

Swagger is enabled by default outside `prod`:

```yaml
springdoc:
  api-docs:
    enabled: true
  swagger-ui:
    enabled: true
```

With `prod`, Swagger is disabled unless explicitly overridden:

```bash
SPRING_PROFILES_ACTIVE=prod
```

For a controlled temporary override, set:

```bash
LITETASK_SWAGGER_ENABLED=true
```

## AI provider debugging with local Ollama

The read-only provider endpoint exposes the active model metadata. M14's `dev` profile defaults to the configured OpenAI-compatible provider; the following is the optional local Ollama configuration:

```bash
curl http://localhost:8084/api/v1/ai/providers/current
```

The response includes `provider`, `baseUrl`, `chatModel`, `contextWindow`, `maxOutputTokens`, `timeout`, stream/json capability flags and `profile`. It never includes `api-key`, `secret`, `Authorization`, raw prompts or model responses.

The default local profile uses:

```text
provider=ollama
baseUrl=http://localhost:11434/v1
chatModel=gemma4-e2b-128k
contextWindow=131072
profile=ollama-local
```

Swagger UI can call `/api/v1/ai/providers/current` directly. For local Ollama model calls, first run `docker compose -f infra/docker-compose.ollama.yml up -d` and `./scripts/check-ollama.sh`; see `docs/ai/ollama-gemma.md` for the full setup. Default tests use test-only fakes/stubs and do not require local Ollama.

Ollama also exposes OpenAI-compatible endpoints directly at `http://localhost:11434/v1/models` and `http://localhost:11434/v1/chat/completions`. To make ai-service use the Spring AI OpenAI client against Ollama, set `LITETASK_AI_MODEL_CHAT=openai`, `LITETASK_AI_BASE_URL=http://localhost:11434/v1`, and the non-secret placeholder `LITETASK_AI_API_KEY=ollama-local`.

## SSE streaming endpoint (`POST /api/v1/ai/assist/stream`)

The AI assist endpoint has a streaming counterpart that returns `text/event-stream`. Swagger UI can display the operation definition but cannot drive the stream interactively — the UI captures the entire response as a single body, so you only see the events after the server closes the stream, and you cannot resume or cancel mid-flight.

For interactive testing use one of the following instead:

```bash
# curl: -N disables buffering so deltas appear as they arrive.
curl -N -X POST http://localhost:8080/api/v1/ai/assist/stream \
  -H "Authorization: Bearer <jwt>" \
  -H "Content-Type: application/json" \
  -d '{"prompt": "Plan a login feature"}'
```



### Event sequence

A successful stream emits events in this order, separated by blank lines:

```
event: metadata
data: {"conversationId":"...","provider":"ollama","model":"gemma","timeoutSeconds":120}

event: delta
data: {"text":"Hello"}

event: delta
data: {"text":" world"}

event: done
data: {"finishReason":"stop","totalChars":11,"deltaCount":2,"totalTokens":33}
```

A failed stream emits `metadata` then `error` (no `done`):

```
event: metadata
data: {"conversationId":"...","provider":"ollama","model":"gemma","timeoutSeconds":120}

event: error
data: {"errorCode":"AI_PROVIDER_TIMEOUT","message":"ai.provider.timeout"}
```

`errorCode` mirrors the same codes you would see in `ApiResponse.code` from the synchronous `/assist` endpoint (`AI_PROVIDER_FAILURE`, `AI_PROVIDER_TIMEOUT`, etc.), making client-side error handling identical for both shapes.


Sensitive content is never logged: `sse-stream.log` records lifecycle summaries (`stream_start`, `stream_delta_summary`, `stream_done`, `stream_error`, `stream_client_disconnect`, `stream_client_timeout`) but never the raw delta tokens or the accumulated assistant text.

### Concurrency caps

The endpoint enforces three concurrent-stream caps backed by atomic Redis Lua scripts:

| Scope     | Default | Property                                       |
|-----------|---------|------------------------------------------------|
| Per user  | 2       | `litetask.ai.sse.max-concurrent-per-user`      |
| Per workspace (when scoped) | 8 | `litetask.ai.sse.max-concurrent-per-workspace` |
| Per project (when scoped)   | 4 | `litetask.ai.sse.max-concurrent-per-project`   |

Set any cap to `0` to disable that scope. Acquire is all-or-nothing: if any scope is over its cap, slots already taken in earlier scopes are rolled back atomically and the request is rejected with `AI_SSE_CONCURRENCY_EXCEEDED` (HTTP 429).