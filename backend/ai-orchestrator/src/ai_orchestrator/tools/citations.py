"""按 tools.yaml 的 citation 规则，从 Tool 结果里提取前端可点击的依据。"""

from typing import Any

from ai_orchestrator.contracts.common import Citation
from ai_orchestrator.core.config_models import CitationMapping
from ai_orchestrator.tools.response_mapping import get_path
from ai_orchestrator.tools.templates import render


def extract_citations(data: Any, mapping: CitationMapping, context_vars: dict[str, str]) -> list[Citation]:
    if mapping.items_path:
        data = get_path(data, mapping.items_path)
    items = data if isinstance(data, list) else [data]
    citations: list[Citation] = []
    for item in items:
        if not isinstance(item, dict):
            continue
        ref_id = get_path(item, mapping.id)
        title = get_path(item, mapping.title)
        if ref_id is None or title is None:
            continue
        values = {**context_vars, **{k: v for k, v in item.items() if not isinstance(v, (dict, list))}}
        values["id"] = ref_id
        kind, link = mapping.kind, mapping.link
        if mapping.kind_field:
            source = get_path(item, mapping.kind_field)
            rule = {key.upper(): value for key, value in mapping.kinds.items()}.get(str(source).upper())
            if rule is not None:
                kind, link = rule.kind, rule.link
        citations.append(
            Citation(
                id=f"{kind.lower()}-{ref_id}",
                kind=kind,
                ref_id=str(ref_id),
                title=str(title),
                snippet=get_path(item, mapping.snippet) if mapping.snippet else None,
                link=render(link, values),
            )
        )
    return citations
