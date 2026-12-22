"""跨契约共用的模型。对外字段一律 camelCase。"""

from typing import Literal
from uuid import UUID

from pydantic import BaseModel, ConfigDict
from pydantic.alias_generators import to_camel


class CamelModel(BaseModel):
    model_config = ConfigDict(alias_generator=to_camel, populate_by_name=True)


class TokenUsage(CamelModel):
    """四类 token（文档 7.1）。DeepSeek 按缓存命中输入、缓存未命中输入、输出分别计价。"""

    input_cache_hit: int = 0
    input_cache_miss: int = 0
    output: int = 0
    reasoning: int = 0

    @property
    def total(self) -> int:
        return self.input_cache_hit + self.input_cache_miss + self.output + self.reasoning

    def __add__(self, other: "TokenUsage") -> "TokenUsage":
        return TokenUsage(
            input_cache_hit=self.input_cache_hit + other.input_cache_hit,
            input_cache_miss=self.input_cache_miss + other.input_cache_miss,
            output=self.output + other.output,
            reasoning=self.reasoning + other.reasoning,
        )


class Citation(CamelModel):
    id: str
    kind: Literal["TASK", "COMMENT", "DOCUMENT"]
    ref_id: UUID | str
    title: str
    snippet: str | None = None
    link: str


class Notice(CamelModel):
    kind: Literal["INSUFFICIENT_INFO", "SCOPE_LIMITED", "PARTIAL_SOURCE_FAILURE", "CONFLICT"]
    message: str


RunStatus = Literal["SUCCEEDED", "PARTIAL", "FAILED", "CANCELLED"]
