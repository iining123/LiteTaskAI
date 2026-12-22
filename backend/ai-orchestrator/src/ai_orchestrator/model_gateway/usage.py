"""把各服务商的 usage 统一成四类 token。

- DeepSeek：prompt_cache_hit_tokens / prompt_cache_miss_tokens
- OpenAI 兼容：prompt_tokens_details.cached_tokens
- 推理 token 包含在 completion_tokens 里，这里拆开，保证四类相加等于总量
"""

from typing import Any

from ai_orchestrator.contracts.common import TokenUsage


def _get(obj: Any, *path: str) -> Any:
    for key in path:
        if obj is None:
            return None
        obj = obj.get(key) if isinstance(obj, dict) else getattr(obj, key, None)
    return obj


def normalize_usage(usage: Any) -> TokenUsage:
    prompt = _get(usage, "prompt_tokens") or 0
    completion = _get(usage, "completion_tokens") or 0
    cache_hit = _get(usage, "prompt_cache_hit_tokens")
    if cache_hit is None:
        cache_hit = _get(usage, "prompt_tokens_details", "cached_tokens") or 0
    cache_miss = _get(usage, "prompt_cache_miss_tokens")
    if cache_miss is None:
        cache_miss = max(prompt - cache_hit, 0)
    reasoning = _get(usage, "completion_tokens_details", "reasoning_tokens") or 0
    return TokenUsage(
        input_cache_hit=cache_hit,
        input_cache_miss=cache_miss,
        output=max(completion - reasoning, 0),
        reasoning=reasoning,
    )
