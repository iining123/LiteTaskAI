"""{name} 占位符替换，用于路径、query、链接、展示文案和确认文案。"""

import re
from collections.abc import Mapping
from typing import Any

_PLACEHOLDER = re.compile(r"\{(\w+)\}")


def placeholders(template: str) -> list[str]:
    return _PLACEHOLDER.findall(template)


def render(template: str, values: Mapping[str, Any], *, missing: str = "") -> str:
    def replace(match: re.Match[str]) -> str:
        value = values.get(match.group(1))
        return missing if value is None else str(value)

    return _PLACEHOLDER.sub(replace, template)
