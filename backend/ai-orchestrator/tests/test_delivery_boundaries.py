"""本期 MQ 关闭行为与 Java 创建任务参数的边界验证。"""
import json
from pathlib import Path
from unittest.mock import Mock
from uuid import uuid4

import pytest
from jsonschema import ValidationError, validate

from ai_orchestrator.usage.reporter import UsageReporter


@pytest.mark.asyncio
@pytest.mark.parametrize('explicit', [False, True])
async def test_disabled_reporter_returns_false_without_database_access(explicit):
    sessions = Mock(side_effect=AssertionError('MQ 关闭时不应访问数据库'))
    events = Mock()
    reporter = (UsageReporter(sessions, 'test', events, mq_enabled=False) if explicit
                else UsageReporter(sessions, 'test', events))
    assert await reporter.report(uuid4(), 'ANSWER_SAVED') is False
    sessions.assert_not_called()
    events.record.assert_not_called()


SCHEMA = json.loads((Path(__file__).resolve().parents[1] / 'config/schemas/tools/create_task.json').read_text())


@pytest.mark.parametrize('priority', ['URGENT', 'HIGH', 'MEDIUM', 'LOW'])
def test_business_priorities_are_accepted(priority):
    validate({'title': 'Test', 'priority': priority}, SCHEMA)


@pytest.mark.parametrize('priority', ['high', 'NORMAL', '', '紧急', 1, None])
def test_invalid_priority_is_rejected_before_confirmation(priority):
    with pytest.raises(ValidationError):
        validate({'title': 'Test', 'priority': priority}, SCHEMA)


def test_priority_remains_optional():
    validate({'title': 'Test'}, SCHEMA)
