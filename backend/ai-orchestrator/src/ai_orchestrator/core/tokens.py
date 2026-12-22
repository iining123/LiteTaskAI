"""Rough token count used for history budgets; no tokenizer, so it runs anywhere without the model."""


def estimate_tokens(text: str) -> int:
    # CJK characters are roughly one token each; other text averages about four characters per token.
    cjk = sum(1 for ch in text if "　" <= ch <= "鿿" or "＀" <= ch <= "￯")
    return cjk + -(-(len(text) - cjk) // 4)
