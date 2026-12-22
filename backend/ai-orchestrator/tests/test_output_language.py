import json
from types import SimpleNamespace
import pytest
from ai_orchestrator.agents.output_language import english_output_check
from ai_orchestrator.model_gateway.checked import OutputRejected


def check(messages, output):
    return english_output_check(lambda reply: json.loads(reply.content), messages)(SimpleNamespace(content=json.dumps(output)))


def test_generated_chinese_explanation_is_rejected():
    with pytest.raises(OutputRejected, match='English'):
        check([], {'summary': '\u9879\u76ee\u5df2\u5b8c\u6210'})


def test_english_explanation_preserves_chinese_source_title():
    title = '\u53d1\u5e03\u624b\u518c'
    tool = SimpleNamespace(role='tool', content=json.dumps({'title': title}))
    assert check([tool], {'answer': 'According to ' + title + ', approval is required.'})


def test_explicit_literal_title_is_preserved():
    user = SimpleNamespace(role='user', content='Create a task titled "\u53d1\u5e03\u68c0\u67e5".')
    assert check([user], {'title': '\u53d1\u5e03\u68c0\u67e5', 'description': 'Check release readiness.'})
