from typing import Annotated, Literal
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field, field_validator

Tokens = Annotated[int, Field(ge=1, le=9007199254740991)]


class StrictBody(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


class Admit(StrictBody):
    requestId: UUID
    workspaceId: UUID
    userId: UUID
    capability: Literal["AI_REQUEST"]
    mode: Literal["CHAT", "DIRECT"]
    requestedTokens: Tokens

    @field_validator("requestId", "workspaceId", "userId", mode="before")
    @classmethod
    def uuid_string(cls, value):
        if isinstance(value, UUID):
            return value
        if not isinstance(value, str):
            raise ValueError("must be a canonical UUID string")
        parsed = UUID(value)
        if str(parsed) != value:
            raise ValueError("must be a lowercase hyphenated UUID")
        return parsed


class Extend(StrictBody):
    reservationId: Annotated[str, Field(min_length=1, max_length=256)]
    extendSeq: Tokens
    requestedTokens: Tokens


class Release(StrictBody):
    reservationId: Annotated[str, Field(min_length=1, max_length=256)]
    reason: Literal[
        "ANSWER_SAVED",
        "USER_CANCELLED",
        "REQUEST_FAILED",
        "STALE_REQUEST",
        "ADMISSION_FAILED",
        "ADMISSION_NOT_CREATED",
    ]


class Confirm(StrictBody):
    requestId: UUID
    workspaceId: UUID
    userId: UUID
    capability: Annotated[str, Field(min_length=1)]
    quantity: Tokens
    reservationId: str | None

    @field_validator("requestId", "workspaceId", "userId", mode="before")
    @classmethod
    def uuid_string(cls, value):
        return Admit.uuid_string(value)
