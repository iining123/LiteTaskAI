# Billing service: Demo B P1

This package supplies the billing service, validated policy configuration, subscriptions and billing periods, workspace balance views, member-cap management, and integration-event infrastructure. It does not implement P2 reservations or Lua accounting, P3 settlement, P4 orchestrator admission, P5 usage publication, or P6 gateway and frontend changes.

The migration chain begins at `0001_core`. P2 adds `0002_reservations` with `down_revision = "0001_core"`; P3 adds `0003_ledger` after that. P1 owns `subscriptions`, `member_caps`, `policy_versions`, and `integration_events`.

## Deployment

Run the following commands from the repository's `backend` directory. Docker Compose reads `backend/.env` when present. Set `BILLING_DATABASE_USER` and `BILLING_DATABASE_PASSWORD` there before provisioning the database. The development defaults are `litetask_billing` and `litetask_billing_dev_password`; the database name is `litetask_billing`.

```sh
docker compose -f docker-compose.dev.yml config --quiet
docker compose -f docker-compose.dev.yml up -d --wait postgres redis
docker compose -f docker-compose.dev.yml exec -T postgres sh -c 'exec psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" -f /docker-entrypoint-initdb.d/02-billing-service.sql'
docker compose -f docker-compose.dev.yml build billing-service
docker compose -f docker-compose.dev.yml run --rm --no-deps billing-service alembic upgrade head
docker compose -f docker-compose.dev.yml up -d --no-deps billing-service
docker compose -f docker-compose.dev.yml exec -T billing-service python -c "import json, urllib.request; result=json.load(urllib.request.urlopen('http://127.0.0.1:8085/health', timeout=5)); assert result['status']=='ok'; print(result)"
```

PostgreSQL runs initialization files automatically only when its data directory is empty. The explicit `psql` command above provisions billing on an existing volume too; the script is idempotent and does not delete databases, tables, or stored data. Existing role passwords are left unchanged. Changing a configured password after provisioning also requires an intentional PostgreSQL role-password update; rerunning initialization does not rotate credentials.

These commands start only PostgreSQL, Redis, and billing. User-facing billing endpoints additionally need the existing core service for membership checks. No model, MinIO, Java build, or whole-product startup is required for the billing health check. RabbitMQ is configured for later P3 work and is not a P1 startup dependency.

Billing listens on port `8085` inside the Docker network and has no host port mapping. Its internal administration endpoints must stay internal. P6 adds the gateway route for `/api/v1/billing/**`; the route must not expose `/internal/**`.

The policy directory is mounted read-only. A named Docker volume stores `/app/state/billing.snapshot.yaml`, so a validated policy survives container replacement. Docker initializes this volume from the image directory owned by the non-root billing user, UID `10001`. Reusing an externally created volume requires granting that user write access to the state directory.

The standalone infrastructure compose file also forwards `BILLING_DATABASE_USER` and `BILLING_DATABASE_PASSWORD` to PostgreSQL. If using that deployment instead of `docker-compose.dev.yml`, run the same initialization command with `-f infra/docker-compose.infra.yml`. Do not run both infrastructure definitions on the same host ports simultaneously.

| Compose variable | Purpose |
| --- | --- |
| `BILLING_DATABASE_USER`, `BILLING_DATABASE_PASSWORD` | Dedicated billing database account |
| `BILLING_DATABASE_URL` | Override the complete SQLAlchemy PostgreSQL URL |
| `BILLING_REDIS_URL` | Override the complete Redis URL |
| `BILLING_RABBITMQ_URL` | Override the complete AMQP URL |
| `BILLING_CORE_SERVICE_URL` | Existing core service for permission checks |
| `BILLING_POLICY_SOURCE` | `file` by default; use `nacos` for live configuration |
| `BILLING_NACOS_SERVER_ADDR` | Nacos server address, default `nacos:8848` |
| `BILLING_NACOS_USERNAME`, `BILLING_NACOS_PASSWORD` | Optional Nacos authentication |

Passwords embedded in complete URLs must be URL-encoded. The service itself accepts the unprefixed process environment names listed in `.env.example`; the `BILLING_` names above avoid collisions with other services in Compose.

## Policy configuration

File mode reads `config/billing.yaml`. After editing that file, call the internal reload endpoint from inside the container:

```sh
docker compose -f docker-compose.dev.yml exec -T billing-service python -c "import urllib.request; request=urllib.request.Request('http://127.0.0.1:8085/internal/v1/admin/policy/reload', method='POST'); print(urllib.request.urlopen(request, timeout=10).read().decode())"
```

Nacos mode uses data ID `billing.yaml` and group `LITETASK`. Publish the initial configuration before first startup, set `BILLING_POLICY_SOURCE=nacos`, and recreate the billing container. The SDK listener and a periodic read detect new configuration. Invalid updates retain the previous active policy. Valid versions are stored before activation and saved as an atomic local snapshot. An unavailable Nacos server permits startup only when a valid snapshot already exists; an invalid live configuration is not silently replaced with a snapshot.

Use a new `version` for each policy change. Reusing a version for different content is rejected. Existing Redis limits are reconciled without rewriting usage or held counters.

Live reloads must retain every existing plan definition, including plans that currently have no subscriptions. Keep legacy definitions when adding plans or changing the default; this also protects subscription creation already in progress. Startup and reload validate active and pending subscription references before persisting a candidate. Removing a plan requires a coordinated migration outside live reload, after all active and pending references have been resolved.

## Interfaces for other contributors

- `billing_service.periods.compute_period(anchor_day, timezone, now)` returns `(period_key, start, next_reset_at)` with IANA-zone-aware boundaries. Supply an aware timestamp; use anchor `1` for calendar-month policies.
- `container.policies.current` exposes the immutable validated policy for P2 and P3.
- `container.subscriptions.get_or_create_subscription(workspace_id)` provides the subscription. New subscriptions use the policy default plan and local subscription day. Upgrades apply immediately; scheduled downgrades activate at the next period boundary.
- Billing counters use the shared Redis key layout in the development specification. Overview reads do not initialize quota keys.
- `container.events.record(...)` writes structured logs and queues integration events without blocking business requests. P1 emits B9 and B10; P2/P3 reuse the recorder for their own points.
- Contract fixtures belong in `backend/contracts/fixtures/`. Sender-owned fixtures and the development specification are the shared integration references.

P1 serves the documented overview, members, and member-cap routes. Frontend success responses are direct business objects, not Java-style response envelopes. Errors contain `code`, `message`, `data`, and `traceId`; `X-Trace-Id` is also returned as a response header. Trusted gateway identity headers are required for public routes, and authorization is verified against core service.

The development specification names the internal subscription-update route but does not define its request or response schema. This implementation currently accepts only `{"planName":"pro"}` at `PUT /internal/v1/admin/subscriptions/{workspaceId}` and returns the subscription plus pending-plan fields. This is a local P1 interface choice to confirm with the team before another contributor depends on it. Anchor day and timezone cannot be changed through this request. The internal policy reload returns `{"version":"..."}`; debug events return `{"items": [...]}` and require `request_id` or `trace_id`. These internal response shapes also need coordination with their consumers.

## Continuous integration and merge requests

The root `.gitlab-ci.yml` defines required `billing-tests`, `billing-types`, and `billing-lint`
jobs. They are skipped when `backend/billing-service/pyproject.toml` does not exist. Relevant
billing or contract changes trigger the jobs; manual pipelines also run them. The test job
runs the complete billing suite, including real PostgreSQL migration/repository tests and
the Nacos listener test, after waiting for PostgreSQL, Redis, and Nacos readiness. JUnit results
are retained even on failure. It does not require Docker-in-Docker or a model API key.

Python, PostgreSQL, and Redis use the existing Public ECR mirror convention. The Nacos service
uses `nacos/nacos-server:v2.3.2`; that image is still subject to Docker Hub pull availability.
Runner-side authenticated pulls or an approved registry mirror are required if its anonymous
pull quota is exhausted. Logging in inside the job script cannot fix service image pulls
that fail before the script starts.

Shared examples are under `backend/contracts/fixtures/billing_overview/`, `billing_members/`,
`billing_member_caps/`, and `billing_default_cap/`. `tests/test_contract_fixtures.py` calls the
real HTTP routes and balance service with isolated dependencies, then compares field names,
nesting, exact primitive types, and nullability against these files. It covers member/admin,
overdrawn, unlimited-cap, and empty-workspace overview scenarios and member restrictions.
Frontend CI also triggers when the P1/P6 fixture directories change. P6
must import these shared files directly and supply its own rendering tests.

Submit the P1 merge request to `feature/billing`. Require successful CI and at least one
reviewer's approval. A project Maintainer must configure protected-branch and merge-check
settings in GitLab; repository YAML does not establish those permissions. P4 owns the
whole-product `e2e_billing.sh` and its later CI integration. No remote pipeline is claimed
to have passed until this commit has been pushed and the school Runner has executed it.

### Running checks locally

Run these commands from `backend/billing-service`:

```sh
python -m pip install -e ".[dev]"
python -m pytest -m "not integration"
python -m ruff check .
python -m mypy
```

The unit and contract suite covers billing-period boundaries, policy validation and reload, permissions, strict API inputs, balance reads, subscription transitions, and telemetry failures. Real dependency tests must use dedicated test databases and Redis instances. Passing unit tests alone does not establish P2/P3 settlement behavior or full-product integration.

`tests/test_nacos_live.py` is enabled only when `BILLING_TEST_NACOS_URL` points to a dedicated test Nacos instance. It temporarily updates `billing.yaml` in group `LITETASK`, verifies a valid quota change within 10 seconds, rejects invalid content, checks an offline snapshot restart and subsequent online restart, then restores the previous test configuration. Do not point it at a shared or production configuration server.

```powershell
$env:BILLING_TEST_NACOS_URL = "http://127.0.0.1:18848"
python -m pytest tests/test_nacos_live.py -q -s
```

## Docker API smoke check

`scripts/smoke_billing.py` exercises the real billing container on `127.0.0.1:18085`, the dedicated PostgreSQL and Redis services in `compose.test.yml`, and the existing core service configured in that compose file. Supply the IDs of an existing workspace owner and workspace. The script does not log in, create users, or change core data; the operator obtains these IDs through the normal authenticated gateway first.

```powershell
docker compose -f compose.test.yml --profile service up -d --build --wait billing
$env:USER_ID = "<existing-owner-uuid>"
$env:WORKSPACE_ID = "<existing-workspace-uuid>"
$env:BILLING_SMOKE_DATABASE_URL = "postgresql://billing_test:billing_test@127.0.0.1:15435/billing_test"
$env:BILLING_SMOKE_REDIS_URL = "redis://127.0.0.1:16385/0"
$env:BILLING_SMOKE_ALLOW_WRITES = "1"
python scripts/smoke_billing.py
```

This test requires the supplied `free` and `pro` policy definitions. It checks health against real dependencies, owner permissions, overview and members, default and individual caps, null removal, invalid inputs, a rejected nonmember, immediate plan upgrade, scheduled downgrade, and persisted B10 events correlated by trace ID. It saves and restores the selected workspace's billing subscription, member-cap rows, and Redis data in a `finally` block; diagnostic events remain available for inspection. Use an idle dedicated test environment because restoration intentionally reverses that workspace's test changes.

The smoke calls billing through its loopback-only test port with trusted gateway headers, while billing performs actual authorization requests against core. It does not validate P6 gateway routing, the frontend, P2 reservations, P3 settlement, or a complete AI request.

## Verification record

After adopting the updated section 12 CI and contract requirements on 2026-11-03, a Linux
Python 3.12 container passed **285 tests, 0 skipped**, mypy for 19 source files, and Ruff.
The dependency readiness script ran against actual PostgreSQL, Redis, and Nacos containers.
The CI YAML parsed successfully locally. This is local verification of the job commands,
not a successful school GitLab pipeline result.

On 2026-11-03, the complete suite passed with **276 passed, 0 skipped** against dedicated PostgreSQL and Nacos instances. Ruff passed, and mypy passed for all 19 source files. The suite uses fake Redis for isolated unit cases; the Docker API smoke separately verifies actual Redis behavior.

```powershell
docker compose -f compose.test.yml --profile nacos up -d --wait postgres redis nacos
$env:BILLING_TEST_DATABASE_URL = "postgresql://billing_test:billing_test@127.0.0.1:15435/billing_test"
$env:BILLING_TEST_NACOS_URL = "http://127.0.0.1:18848"
python -m pytest -q
python -m ruff check .
python -m mypy
```

The final rebuilt billing image also passed every check in `scripts/smoke_billing.py` using an existing workspace owner authenticated through the real gateway. The service's own membership checks reached the real core service. The test restored the dedicated billing workspace state afterward.

A separate one-off container check used Nacos mode, a fresh dedicated billing database, and a named snapshot volume. The container ran as UID `10001`, accepted a valid quota update in 0.69 seconds, retained its previous policy after an invalid update, restarted successfully from its persisted snapshot while the dedicated Nacos container was stopped, and resumed hot reload in 1.05 seconds after Nacos recovered. The temporary billing container, database, and volume were removed, and the original dedicated Nacos configuration was restored. This was a real container smoke check in addition to the SDK-level Nacos test.
