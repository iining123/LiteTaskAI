
from ai_orchestrator.context.base import HistoryMessage, MemoryContext
from ai_orchestrator.context.truncate import TruncateStrategy
from ai_orchestrator.core.config_models import CitationMapping, ResponseMapping
from ai_orchestrator.model_gateway.usage import normalize_usage
from ai_orchestrator.orchestration.state_machine import RELEASE_ON, TERMINAL, sources
from ai_orchestrator.orchestration.state_machine import RequestState as S
from ai_orchestrator.tools.citations import extract_citations
from ai_orchestrator.tools.response_mapping import map_response
from ai_orchestrator.tools.templates import render


def test_state_machine_routes():
    assert sources(S.RUNNING) == {S.ADMITTED}
    assert sources(S.COMPLETED) == {S.SYNTHESIZING}
    assert sources(S.FAILED) == sources(S.CANCELLED) == {S.ADMITTED, S.RUNNING, S.SYNTHESIZING}
    assert sources(S.ADMITTED) == set()  # requests are created ADMITTED, never moved there
    assert TERMINAL == {S.COMPLETED, S.FAILED, S.CANCELLED}
    assert RELEASE_ON <= TERMINAL


def test_truncate_keeps_latest_within_budget():
    history = [HistoryMessage("user", str(i), tokens=10) for i in range(5)]
    kept = TruncateStrategy().trim(MemoryContext(None, [], candidates=tuple(history)), token_budget=25)
    assert [m.content for m in kept.recent] == ["3", "4"]
    assert kept.dropped_messages == 3 and kept.notes is None


def test_deepseek_usage_is_split_into_four_classes():
    usage = {
        "prompt_tokens": 100, "completion_tokens": 50,
        "prompt_cache_hit_tokens": 60, "prompt_cache_miss_tokens": 40,
        "completion_tokens_details": {"reasoning_tokens": 20},
    }
    tokens = normalize_usage(usage)
    assert (tokens.input_cache_hit, tokens.input_cache_miss, tokens.output, tokens.reasoning) == (60, 40, 30, 20)
    assert tokens.total == 150


def test_response_mapping_projects_and_limits():
    body = {"data": {"items": [{"id": i, "title": f"t{i}", "state": {"name": "Doing"}, "noise": "x"} for i in range(5)]}}
    result = map_response(body, ResponseMapping(data_path="data.items", keep_fields=["id", "state.name"], max_items=3))
    assert result.count == 3 and result.truncated
    assert result.data[0] == {"id": 0, "state.name": "Doing"}


def test_citation_link_uses_item_and_context():
    mapping = CitationMapping(kind="TASK", id="id", title="title", link="/projects/{projectId}/board?issue={id}")
    [c] = extract_citations([{"id": "i1", "title": "支付联调"}], mapping, {"projectId": "p1"})
    assert c.link == "/projects/p1/board?issue=i1" and c.id == "task-i1"


def test_template_leaves_missing_values_empty():
    assert render("创建任务「{title}」{x}", {"title": "A"}) == "创建任务「A」"


def test_request_state_is_only_written_by_the_requests_repository():
    """Patrol for the single state-change entry: RequestsRepository.transition()."""
    import inspect
    import re
    from pathlib import Path

    from ai_orchestrator.persistence.repositories.requests import RequestsRepository

    assert "state" not in inspect.signature(RequestsRepository.update).parameters
    src = Path(__file__).resolve().parents[1] / "src" / "ai_orchestrator"
    owner = src / "persistence" / "repositories" / "requests.py"
    names = "|".join(S)
    writes = re.compile(
        rf"\.state\s*=(?!=)|\bstate\s*=\s*(?:[\"'](?:{names})[\"']|S\.|RequestState\.)|values\(\s*state\s*="
    )
    offenders = [
        f"{path.relative_to(src)}:{number}"
        for path in src.rglob("*.py")
        if path != owner
        for number, line in enumerate(path.read_text().splitlines(), 1)
        if writes.search(line)
    ]
    assert offenders == [], "request state must change through RequestsRepository.transition()"


def test_migration_revision_ids_fit_alembic_version_column():
    """alembic_version.version_num is VARCHAR(32); a longer id fails the deploy-time upgrade."""
    import re
    from pathlib import Path

    versions = Path(__file__).resolve().parents[1] / "migrations" / "versions"
    revisions = {
        path.name: re.search(r'^revision: str = "([^"]+)"', path.read_text(), re.MULTILINE).group(1)
        for path in versions.glob("*.py")
    }
    assert revisions and all(len(revision) <= 32 for revision in revisions.values()), revisions
