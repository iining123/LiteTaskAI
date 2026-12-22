"""Finished requests used by the usage-event tests and by the shared examples for billing (P3).

backend/contracts/fixtures/usage_recorded/<name>.json is exactly build_usage_event() of the scenario
with the same name; tests/test_usage_reporter.py fails if either side changes alone. Identifiers
are fixed so the examples stay stable.
"""

from dataclasses import dataclass, field
from datetime import UTC, datetime, timedelta
from pathlib import Path
from uuid import UUID

from ai_orchestrator.persistence.models import AiRequest, UsageRecord

FIXTURES = Path(__file__).resolve().parents[2] / "contracts" / "fixtures"
CAPABILITY = "AI_REQUEST"

WORKSPACE = UUID("2b6c1f0e-8d4a-4c3e-9a51-6f2d7e8a9b10")
USER = UUID("7c9e6679-7425-40de-944b-e07fc1f90ae7")
PROJECT = UUID("a3bb189e-8bf9-3888-9912-ace4e6543002")
CONVERSATION = UUID("0f8fad5b-d9cb-469f-a165-70867728950e")
STARTED = datetime(2026, 11, 14, 12, 59, 50, tzinfo=UTC)  # 23:59:50 in Sydney, the day before a reset


@dataclass
class Scenario:
    name: str
    request: AiRequest
    termination_reason: str
    records: list[UsageRecord] = field(default_factory=list)


def _id(n: int) -> UUID:
    return UUID(f"00000000-0000-4000-8000-{n:012d}")


def _model(request: AiRequest, n: int, agent_id: str | None, hit: int, miss: int, output: int,
           status: str = "SUCCEEDED", error_code: str | None = None) -> UsageRecord:
    return UsageRecord(
        id=_id(100 + n), request_id=request.id, agent_run_id=_id(200 + n) if agent_id else None,
        user_id=request.user_id, workspace_id=request.workspace_id, project_id=request.project_id,
        kind="MODEL", agent_id=agent_id, model="deepseek/deepseek-flash", provider="deepseek", tool_id=None,
        input_cache_hit_tokens=hit, input_cache_miss_tokens=miss, output_tokens=output, reasoning_tokens=0,
        latency_ms=800 + n, status=status, error_code=error_code, dimensions={},
        created_at=request.started_at + timedelta(seconds=n),
    )


def _tool(request: AiRequest, n: int, agent_id: str, tool_id: str, *, metered: bool) -> UsageRecord:
    return UsageRecord(
        id=_id(100 + n), request_id=request.id, agent_run_id=_id(200 + n),
        user_id=request.user_id, workspace_id=request.workspace_id, project_id=request.project_id,
        kind="TOOL", agent_id=agent_id, model=None, provider=None, tool_id=tool_id,
        input_cache_hit_tokens=0, input_cache_miss_tokens=0, output_tokens=0, reasoning_tokens=0,
        latency_ms=300 + n, status="SUCCEEDED", error_code=None,
        dimensions={} if metered else {"metered": False},
        created_at=request.started_at + timedelta(seconds=n),
    )


def _request(n: int, *, status: str, state: str, reservation: str | None, mode: str | None,
             agent: str | None = None, seconds: int = 40) -> AiRequest:
    return AiRequest(
        id=_id(n), client_request_id=_id(50 + n), user_id=USER, workspace_id=WORKSPACE, project_id=PROJECT,
        conversation_id=CONVERSATION, requested_agent_id=agent, mode=mode, state=state, status=status,
        reservation_id=reservation, budget={}, started_at=STARTED,
        finished_at=STARTED + timedelta(seconds=seconds),
    )


def scenarios() -> dict[str, Scenario]:
    succeeded = _request(1, status="SUCCEEDED", state="COMPLETED", reservation="rsv_00000001", mode="RISK_ANALYSIS")
    partial = _request(2, status="PARTIAL", state="COMPLETED", reservation="rsv_00000002", mode="TASK_BREAKDOWN")
    cancelled = _request(3, status="CANCELLED", state="CANCELLED", reservation="rsv_00000003", mode="CHAT",
                         seconds=8)
    failed = _request(4, status="FAILED", state="FAILED", reservation="rsv_00000004", mode=None,
                      agent="risk", seconds=12)
    # Admitted while billing was unreachable (fail-open), so there is no reservation.
    stale = _request(5, status="FAILED", state="FAILED", reservation=None, mode="CHAT", seconds=95)
    admission_failed = _request(6, status="FAILED", state="FAILED", reservation="rsv_00000006", mode=None,
                                seconds=1)
    return {
        "succeeded": Scenario("succeeded", succeeded, "ANSWER_SAVED", [
            _model(succeeded, 1, None, 0, 900, 30),
            _model(succeeded, 2, "risk", 1200, 3100, 640),
            _tool(succeeded, 3, "risk", "list_tasks", metered=True),
            _tool(succeeded, 4, "risk", "ask_project_documents", metered=False),
            _model(succeeded, 5, "risk", 2400, 800, 420),
            _model(succeeded, 6, None, 0, 2600, 900),
        ]),
        "partial": Scenario("partial", partial, "ANSWER_SAVED", [
            _model(partial, 1, None, 0, 850, 25),
            _model(partial, 2, "planning", 600, 2400, 1500),
            _tool(partial, 3, "planning", "list_tasks", metered=True),
            _model(partial, 4, None, 0, 1900, 700),
        ]),
        "cancelled": Scenario("cancelled", cancelled, "USER_CANCELLED", [
            _model(cancelled, 1, None, 0, 880, 28),
            _model(cancelled, 2, "knowledge", 300, 1500, 210),
        ]),
        "failed": Scenario("failed", failed, "REQUEST_FAILED", [
            _model(failed, 1, "risk", 0, 2100, 380),
            _model(failed, 2, "risk", 0, 0, 0, status="FAILED", error_code="APIConnectionError"),
        ]),
        "stale": Scenario("stale", stale, "STALE_REQUEST", [
            _model(stale, 1, None, 0, 870, 26),
            _model(stale, 2, "knowledge", 500, 1800, 0),
        ]),
        "admission_failed": Scenario("admission_failed", admission_failed, "ADMISSION_FAILED", []),
    }
