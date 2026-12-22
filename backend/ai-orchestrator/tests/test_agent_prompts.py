import json
import re
from pathlib import Path

import pytest
from jsonschema import Draft202012Validator, FormatChecker

from ai_orchestrator.core.config_loader import load_config
from ai_orchestrator.plugins import load_plugins


@pytest.mark.parametrize("agent_id", ["progress", "knowledge", "risk", "planning"])
def test_prompt_examples_match_the_frozen_output_schema(agent_id):
    load_plugins()
    config = load_config(Path(__file__).resolve().parents[1] / "config")
    agent = config.agents[agent_id]
    examples = re.findall(r"```json\s*(.*?)\s*```", config.prompts[agent.prompt], flags=re.DOTALL)
    assert examples, "Each prompt needs a schema-valid output example"
    validator = Draft202012Validator(config.schemas[agent.output_schema], format_checker=FormatChecker())
    for example in examples:
        validator.validate(json.loads(example))
