import json
from pathlib import Path

import pytest
import yaml
from pydantic import ValidationError

from billing_service.policy.models import BillingPolicy, parse_policy

CONFIG_PATH = Path(__file__).resolve().parents[1] / "config" / "billing.yaml"


@pytest.fixture
def policy_data():
    return yaml.safe_load(CONFIG_PATH.read_text(encoding="utf-8"))


def test_repository_policy_and_serialization():
    policy = parse_policy(CONFIG_PATH.read_text(encoding="utf-8"))
    assert policy.default_plan == "free"
    assert policy.plans["free"]["AI_REQUEST"].quota == 1_000_000
    assert policy.plans["pro"]["AI_REQUEST"].quota == 2_000_000
    assert policy.timezone_default == "Australia/Sydney"
    assert policy.policy.charge_on == ("SUCCEEDED", "PARTIAL", "CANCELLED")
    assert BillingPolicy.model_validate_json(policy.model_dump_json()) == policy
    assert parse_policy(yaml.safe_dump(policy.model_dump(mode="json"))) == policy
    assert json.loads(policy.model_dump_json())["capabilities"]["AI_REQUEST"]["unit"] == "token"


@pytest.mark.parametrize(
    "path,value",
    [
        (("plans", "free", "AI_REQUEST", "quota"), -1),
        (("plans", "free", "AI_REQUEST", "quota"), True),
        (("plans", "free", "AI_REQUEST", "quota"), "200000"),
        (("plans", "free", "AI_REQUEST", "quota"), 1.5),
        (("weights", "output"), True),
        (("weights", "output"), "1.0"),
        (("weights", "output"), -0.1),
        (("weights", "output"), float("nan")),
        (("weights", "output"), float("inf")),
        (("timezone_default",), "Mars/Olympus"),
        (("timezone_default",), "+11:00"),
        (("default_plan",), "missing"),
        (("version",), " "),
        (("policy", "rollover"), True),
        (("policy", "rollover"), 0),
        (("policy", "min_admit_tokens"), False),
        (("policy", "min_admit_tokens"), 0),
        (("policy", "max_overdraft_tokens"), -1),
        (("policy", "max_overdraft_tokens"), True),
        (("policy", "reservation_ttl_seconds"), 0),
        (("policy", "reservation_ttl_seconds"), "1800"),
        (("policy", "reset_anchor"), "daily"),
        (("policy", "overage"), "hard"),
        (("policy", "overage_settlement"), "drop"),
        (("policy", "platform_pays"), ["UNKNOWN"]),
        (("policy", "charge_on"), ["UNKNOWN"]),
        (("policy", "charge_on"), ["SUCCEEDED", "SUCCEEDED"]),
        (("policy", "charge_on"), [{"status": "SUCCEEDED"}]),
        (("policy", "charge_on"), [True]),
        (("policy", "charge_on"), "SUCCEEDED"),
        (("capabilities", "AI_REQUEST", "unit"), "USD"),
    ],
)
def test_invalid_values_are_rejected(policy_data, path, value):
    target = policy_data
    for part in path[:-1]:
        target = target[part]
    target[path[-1]] = value
    with pytest.raises(ValidationError):
        BillingPolicy.model_validate(policy_data)


@pytest.mark.parametrize(
    "path",
    [(), ("weights",), ("policy",), ("plans", "free", "AI_REQUEST"), ("capabilities", "AI_REQUEST")],
)
def test_unknown_fields_are_rejected(policy_data, path):
    target = policy_data
    for part in path:
        target = target[part]
    target["unexpected"] = 1
    with pytest.raises(ValidationError, match="Extra inputs are not permitted"):
        BillingPolicy.model_validate(policy_data)


@pytest.mark.parametrize(
    "path", [("weights", "output"), ("capabilities", "AI_REQUEST"), ("plans", "free", "AI_REQUEST")]
)
def test_missing_required_configuration_is_rejected(policy_data, path):
    target = policy_data
    for part in path[:-1]:
        target = target[part]
    del target[path[-1]]
    with pytest.raises(ValidationError):
        BillingPolicy.model_validate(policy_data)


def test_plan_references_must_be_declared(policy_data):
    policy_data["plans"]["free"]["UNKNOWN"] = {"quota": 1}
    with pytest.raises(ValidationError, match="unknown capabilities"):
        BillingPolicy.model_validate(policy_data)


@pytest.mark.parametrize(
    "text",
    [
        "",
        "null",
        "[]",
        "version: a\nversion: b\n",
        "weights:\n  output: 1\n  output: 2\n",
        "1: value\n",
        "true: value\n",
        "policy: &p\n  policy: *p\n",
        "x: &defaults {quota: 1}\ny: {<<: *defaults, quota: 2}\n",
        "{version: [",
        "version: !!python/object:builtins.object {}",
    ],
)
def test_malformed_or_ambiguous_yaml_is_rejected(text):
    with pytest.raises((ValueError, yaml.YAMLError)):
        parse_policy(text)


def test_nested_values_cannot_be_mutated(policy_data):
    policy = BillingPolicy.model_validate(policy_data)
    with pytest.raises(ValidationError):
        policy.version = "changed"
    with pytest.raises(TypeError):
        policy.plans["other"] = {}
    with pytest.raises(TypeError):
        policy.plans["free"]["OTHER"] = policy.plans["free"]["AI_REQUEST"]
    with pytest.raises(TypeError):
        policy.capabilities["OTHER"] = policy.capabilities["AI_REQUEST"]
    with pytest.raises(ValidationError):
        policy.plans["free"]["AI_REQUEST"].quota = 1
    with pytest.raises(ValidationError):
        policy.weights.output = 2
    with pytest.raises(TypeError):
        policy.policy.charge_on[0] = "FAILED"
    policy_data["plans"]["free"]["AI_REQUEST"]["quota"] = 1
    assert policy.plans["free"]["AI_REQUEST"].quota == 1_000_000


def test_supported_options_and_zero_values(policy_data):
    policy_data["policy"]["reset_anchor"] = "calendar_month"
    policy_data["policy"]["overage_settlement"] = "invoice"
    policy_data["policy"]["max_overdraft_tokens"] = 0
    policy_data["plans"]["free"]["AI_REQUEST"]["quota"] = 0
    policy_data["weights"]["input_cache_hit"] = 0
    policy = BillingPolicy.model_validate(policy_data)
    assert policy.policy.reset_anchor == "calendar_month"
    assert policy.plans["free"]["AI_REQUEST"].quota == 0
    assert policy.weights.input_cache_hit == 0.0
