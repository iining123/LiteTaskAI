from collections.abc import Mapping
from types import MappingProxyType
from typing import Annotated, Literal, Self
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

import yaml
from pydantic import BaseModel, ConfigDict, Field, field_serializer, field_validator, model_validator
from yaml.nodes import MappingNode, Node, ScalarNode, SequenceNode

NonNegativeInt = Annotated[int, Field(ge=0)]
Weight = Annotated[float, Field(ge=0, allow_inf_nan=False)]
TerminationReason = Literal[
    "ANSWER_SAVED", "USER_CANCELLED", "REQUEST_FAILED", "STALE_REQUEST", "ADMISSION_FAILED"
]
RequestStatus = Literal["SUCCEEDED", "PARTIAL", "FAILED", "CANCELLED"]


class StrictModel(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True, strict=True)


class Capability(StrictModel):
    unit: Literal["token"]


class TokenWeights(StrictModel):
    input_cache_hit: Weight
    input_cache_miss: Weight
    output: Weight
    reasoning: Weight


class PlanQuota(StrictModel):
    quota: NonNegativeInt


class PolicyOptions(StrictModel):
    reset_anchor: Literal["subscription_day", "calendar_month"]
    rollover: Literal[False]
    min_admit_tokens: Annotated[int, Field(ge=1)]
    platform_pays: tuple[TerminationReason, ...]
    charge_on: tuple[RequestStatus, ...]
    overage: Literal["soft"]
    max_overdraft_tokens: NonNegativeInt
    overage_settlement: Literal["carry_over", "invoice"]
    reservation_ttl_seconds: Annotated[int, Field(ge=1)]

    @field_validator("rollover", mode="before")
    @classmethod
    def validate_rollover(cls, value: object) -> object:
        if type(value) is not bool:
            raise ValueError("rollover must be a boolean")
        return value

    @field_validator("platform_pays", "charge_on", mode="before")
    @classmethod
    def freeze_sequences(cls, value: object) -> object:
        if not isinstance(value, (list, tuple)):
            raise ValueError("The value must be an array")
        if any(not isinstance(item, str) for item in value):
            raise ValueError("Array values must be strings")
        if len(value) != len(set(value)):
            raise ValueError("Duplicate values are not allowed")
        return tuple(value)


class BillingPolicy(StrictModel):
    version: Annotated[str, Field(min_length=1)]
    timezone_default: str
    capabilities: Mapping[str, Capability]
    weights: TokenWeights
    plans: Mapping[str, Mapping[str, PlanQuota]]
    default_plan: Annotated[str, Field(min_length=1)]
    policy: PolicyOptions

    @field_validator("version", "default_plan")
    @classmethod
    def validate_identifier(cls, value: str) -> str:
        if not value.strip() or value != value.strip():
            raise ValueError("The value must be nonempty and have no surrounding whitespace")
        return value

    @field_validator("timezone_default")
    @classmethod
    def validate_timezone(cls, value: str) -> str:
        try:
            ZoneInfo(value)
        except (ZoneInfoNotFoundError, ValueError) as exc:
            raise ValueError("timezone_default must be a valid IANA timezone") from exc
        return value

    @model_validator(mode="after")
    def validate_references(self) -> Self:
        if "AI_REQUEST" not in self.capabilities:
            raise ValueError("capabilities must define AI_REQUEST")
        if self.default_plan not in self.plans:
            raise ValueError("default_plan must reference a configured plan")
        for name in (*self.capabilities, *self.plans):
            if not name.strip() or name != name.strip():
                raise ValueError("Configuration names must be nonempty and have no surrounding whitespace")
        for name, quotas in self.plans.items():
            if "AI_REQUEST" not in quotas:
                raise ValueError(f"Plan {name!r} must define AI_REQUEST")
            unknown = set(quotas) - set(self.capabilities)
            if unknown:
                raise ValueError(f"Plan {name!r} references unknown capabilities: {sorted(unknown)}")
        object.__setattr__(self, "capabilities", MappingProxyType(dict(self.capabilities)))
        object.__setattr__(
            self,
            "plans",
            MappingProxyType({name: MappingProxyType(dict(value)) for name, value in self.plans.items()}),
        )
        return self

    @field_serializer("capabilities")
    def serialize_capabilities(self, value: Mapping[str, Capability]) -> dict[str, dict[str, str]]:
        return {name: {"unit": capability.unit} for name, capability in value.items()}

    @field_serializer("plans")
    def serialize_plans(
        self, value: Mapping[str, Mapping[str, PlanQuota]]
    ) -> dict[str, dict[str, dict[str, int]]]:
        return {
            name: {capability: {"quota": quota.quota} for capability, quota in quotas.items()}
            for name, quotas in value.items()
        }


def _validate_yaml_node(node: Node, ancestors: set[int]) -> None:
    if id(node) in ancestors:
        raise ValueError("Cyclic YAML aliases are not allowed")
    ancestors = ancestors | {id(node)}
    if isinstance(node, MappingNode):
        seen: set[str] = set()
        for key, value in node.value:
            if not isinstance(key, ScalarNode) or key.tag != "tag:yaml.org,2002:str":
                raise ValueError("YAML mapping keys must be strings")
            if key.value in seen:
                raise ValueError(f"Duplicate YAML key: {key.value}")
            seen.add(key.value)
            _validate_yaml_node(value, ancestors)
    elif isinstance(node, SequenceNode):
        for value in node.value:
            _validate_yaml_node(value, ancestors)


def parse_policy(text: str) -> BillingPolicy:
    node = yaml.compose(text, Loader=yaml.SafeLoader)
    if not isinstance(node, MappingNode):
        raise ValueError("The policy must be a YAML object")
    _validate_yaml_node(node, set())
    return BillingPolicy.model_validate(yaml.safe_load(text))
