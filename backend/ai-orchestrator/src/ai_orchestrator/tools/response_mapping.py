"""把业务 API 的返回压成 Agent 需要的样子：取数据、留字段、限条数、限字符（tools.yaml response）。"""

import json
from dataclasses import dataclass
from typing import Any

from ai_orchestrator.core.config_models import ResponseMapping


@dataclass(frozen=True)
class MappedResult:
    data: Any
    count: int
    truncated: bool


def get_path(obj: Any, dotted: str) -> Any:
    for part in dotted.split(".") if dotted else []:
        if not isinstance(obj, dict):
            return None
        obj = obj.get(part)
    return obj


def _project(item: Any, fields: list[str] | None) -> Any:
    if fields is None or not isinstance(item, dict):
        return item
    return {f: get_path(item, f) for f in fields}


def map_response(body: Any, mapping: ResponseMapping) -> MappedResult:
    data = get_path(body, mapping.data_path)
    if not isinstance(data, list):
        projected = _project(data, mapping.keep_fields)
        text = json.dumps(projected, ensure_ascii=False, default=str)
        truncated = len(text) > mapping.max_chars
        return MappedResult(data=text[: mapping.max_chars] if truncated else projected, count=1, truncated=truncated)

    items = [_project(i, mapping.keep_fields) for i in data[: mapping.max_items]]
    truncated = len(data) > len(items)
    while items and len(json.dumps(items, ensure_ascii=False, default=str)) > mapping.max_chars:
        items.pop()
        truncated = True
    return MappedResult(data=items, count=len(items), truncated=truncated)
