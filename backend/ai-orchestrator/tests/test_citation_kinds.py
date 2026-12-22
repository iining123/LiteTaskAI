"""/ask returns documents, tasks and comments; each citation must carry its real kind and link."""

from pathlib import Path
from uuid import uuid4

import pytest
from pydantic import ValidationError

from ai_orchestrator.core.config_loader import load_config
from ai_orchestrator.core.config_models import CitationMapping
from ai_orchestrator.plugins import load_plugins
from ai_orchestrator.tools.citations import extract_citations


@pytest.fixture(scope="module")
def config():
    load_plugins()
    return load_config(Path(__file__).resolve().parents[1] / "config")


def test_ask_sources_keep_their_real_kind_and_link(config):
    project, doc, issue, comment, other = (str(uuid4()) for _ in range(5))
    answer = {"answer": "...", "sources": [
        {"sourceType": "DOCUMENT", "sourceId": doc, "title": "Login requirements"},
        {"sourceType": "ISSUE", "sourceId": issue, "title": "DEMO-3 Login page"},
        {"sourceType": "COMMENT", "sourceId": comment, "title": "DEMO-3 comment"},
        {"sourceType": "issue", "sourceId": other, "title": "lower-case type"},
    ]}
    mapping = config.tools["ask_project_documents"].citation
    citations = extract_citations(answer, mapping, {"projectId": project})
    assert [(c.kind, c.id, c.link) for c in citations] == [
        # Document sources open the document itself (source preview), not the project overview.
        ("DOCUMENT", f"document-{doc}", f"/projects/{project}/documents/{doc}"),
        ("TASK", f"task-{issue}", f"/projects/{project}/board?issue={issue}"),
        ("COMMENT", f"comment-{comment}", f"/projects/{project}/board"),
        ("TASK", f"task-{other}", f"/projects/{project}/board?issue={other}"),
    ]


def test_task_cited_by_ask_and_by_list_tasks_share_one_id(config):
    project, issue = str(uuid4()), str(uuid4())
    from_ask = extract_citations(
        {"sources": [{"sourceType": "ISSUE", "sourceId": issue, "title": "Login page"}]},
        config.tools["ask_project_documents"].citation, {"projectId": project},
    )
    from_list = extract_citations(
        [{"id": issue, "title": "Login page"}], config.tools["list_tasks"].citation, {"projectId": project},
    )
    assert from_ask[0].id == from_list[0].id and from_ask[0].link == from_list[0].link


@pytest.mark.parametrize("source_type", [None, "SPREADSHEET"])
def test_missing_or_unknown_type_falls_back_to_the_default(config, source_type):
    item = {"sourceId": str(uuid4()), "title": "Old index entry"}
    if source_type:
        item["sourceType"] = source_type
    [citation] = extract_citations({"sources": [item]}, config.tools["ask_project_documents"].citation, {"projectId": "p"})
    assert citation.kind == "DOCUMENT" and citation.link == "/projects/p/overview"


def test_kinds_require_kind_field():
    with pytest.raises(ValidationError, match="kind_field"):
        CitationMapping(kind="DOCUMENT", id="id", title="t", link="/x", kinds={"ISSUE": {"kind": "TASK", "link": "/y"}})
