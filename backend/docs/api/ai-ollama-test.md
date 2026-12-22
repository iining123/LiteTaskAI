# AI provider integration test

M14 routes all chat operations through the same `LlmClient` abstraction. Main code contains
only the Spring AI implementation; `FakeLlmClient` lives under `src/test` and cannot be selected
by dev or production.

## OpenAI-compatible dev provider

The `dev` profile defaults to:

```text
base URL: https://ark.cn-beijing.volces.com/api/coding/v3
model: minimax-m3
provider log tag: openai-compatible
```

Set the secret in the shell. Do not put it in `.env.example`, YAML, curl history, screenshots,
or source control.

```powershell
$env:LITETASK_AI_API_KEY = '<your-key>'
$env:SPRING_PROFILES_ACTIVE = 'dev'
mvn -pl ai-service spring-boot:run
```

Optional overrides:

```powershell
$env:LITETASK_AI_BASE_URL = 'https://ark.cn-beijing.volces.com/api/coding/v3'
$env:LITETASK_AI_COMPLETIONS_PATH = '/chat/completions'
$env:LITETASK_AI_CHAT_MODEL = 'minimax-m3'
$env:LITETASK_AI_PROVIDER = 'openai-compatible'
```

If `LITETASK_AI_API_KEY` is missing, the dev profile fails during configuration. There is no
mock/fake fallback.

## API checks

All examples call ai-service on port `8084`. Supply a real user UUID and IDs the user can access.

```powershell
$headers = @{
  'Content-Type' = 'application/json'
  'X-User-Id' = '<user-uuid>'
}

Invoke-RestMethod -Method Post -Uri 'http://localhost:8084/api/v1/ai/assist' `
  -Headers $headers -Body '{"prompt":"Reply with a short M14 readiness check."}'

Invoke-RestMethod -Method Post -Uri 'http://localhost:8084/api/v1/ai/issues/generate' `
  -Headers $headers -Body '{"projectId":"<project-uuid>","requirement":"Add audit history","expectedCount":3}'

Invoke-RestMethod -Method Post -Uri 'http://localhost:8084/api/v1/ai/issues/<issue-uuid>/breakdown' `
  -Headers $headers -Body '{"hint":"backend first","maxSubIssues":4}'

Invoke-RestMethod -Method Post -Uri 'http://localhost:8084/api/v1/ai/issues/<issue-uuid>/summarize' `
  -Headers $headers -Body '{"comments":"Summarize current progress and blockers."}'

Invoke-RestMethod -Method Post -Uri 'http://localhost:8084/api/v1/ai/projects/<project-uuid>/weekly-report' `
  -Headers $headers -Body '{"activitySummary":"API work completed","issuesSummary":"Two items remain"}'
```

Swagger UI is available at `http://localhost:8084/swagger-ui.html`.

## Opt-in local Ollama test

The local Ollama integration test remains available and is skipped unless explicitly enabled:

```powershell
$env:LITETASK_RUN_OLLAMA_TESTS = 'true'
$env:LITETASK_OLLAMA_BASE_URL = 'http://localhost:11434'
$env:LITETASK_AI_BASE_URL = 'http://localhost:11434/v1'
$env:LITETASK_AI_API_KEY = 'ollama-local'
$env:LITETASK_AI_CHAT_MODEL = 'gemma4-e2b-128k'
mvn -pl ai-service -Pintegration-tests -Dit.test=OllamaAiIntegrationTest verify
```

Normal unit and CI test runs use test-only fakes and never contact Ollama.

## Safe invocation logs

Inspect `logs/ai-service/ai-invocation.log`. Each completed call records:

```text
provider, model, latencyMs, success, jsonParseStatus, errorCode, errorMessageSummary
```

Only prompt/response digests are logged. Full prompts, full model responses, Authorization
headers, and API keys are forbidden. Structured issue generation and breakdown log
`jsonParseStatus=success` or `failure`; other operations use `not_applicable`.
