"""Billing phase 1 (P5): usage-reporting outbox fields, statistics indexes and integration events.

Revision ID: 0004_billing_usage
Revises: 0003_request_trace
Create Date: 2026-11-03
"""

from collections.abc import Sequence

import sqlalchemy as sa
from alembic import op
from sqlalchemy.dialects import postgresql

revision: str = "0004_billing_usage"
down_revision: str | None = "0003_request_trace"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    op.add_column("outbox", sa.Column("trace_id", sa.String(length=100), nullable=True))
    op.add_column("outbox", sa.Column("next_attempt_at", sa.DateTime(timezone=True), nullable=True))
    op.create_unique_constraint("uq_outbox_event_message", "outbox", ["event_type", "message_id"])

    # Statistics filter requests by owner or workspace and their start time (section 4.3).
    # usage_records.request_id is already indexed by ix_usage_request.
    op.create_index("ix_ai_requests_user_started", "ai_requests", ["user_id", "started_at"])
    op.create_index("ix_ai_requests_workspace_started", "ai_requests", ["workspace_id", "started_at"])
    # The request list shows each request's question.
    op.create_index("ix_messages_request", "messages", ["request_id"])

    op.create_table(
        "integration_events",
        sa.Column("id", sa.BigInteger(), primary_key=True, autoincrement=True),
        sa.Column("occurred_at", sa.DateTime(timezone=True), nullable=False),
        sa.Column("service", sa.Text(), nullable=False),
        sa.Column("point", sa.Text(), nullable=False),
        sa.Column("outcome", sa.Text(), nullable=False),
        sa.Column("request_id", sa.Uuid(), nullable=True),
        sa.Column("reservation_id", sa.Text(), nullable=True),
        sa.Column("workspace_id", sa.Uuid(), nullable=True),
        sa.Column("user_id", sa.Uuid(), nullable=True),
        sa.Column("trace_id", sa.Text(), nullable=False),
        sa.Column("latency_ms", sa.Integer(), nullable=True),
        sa.Column("detail", postgresql.JSONB(), nullable=False),
        sa.CheckConstraint(
            "outcome IN ('OK', 'DENY', 'FAIL_OPEN', 'CONTRACT_ERROR', 'RETRY', "
            "'DUPLICATE', 'REJECTED', 'MISMATCH', 'ERROR')",
            name="ck_integration_event_outcome",
        ),
    )
    op.create_index("ix_integration_events_request_time", "integration_events", ["request_id", "occurred_at"])
    op.create_index("ix_integration_events_trace_time", "integration_events", ["trace_id", "occurred_at"])
    op.create_index("ix_integration_events_occurred_at", "integration_events", ["occurred_at"])


def downgrade() -> None:
    op.drop_table("integration_events")
    op.drop_index("ix_messages_request", table_name="messages")
    op.drop_index("ix_ai_requests_workspace_started", table_name="ai_requests")
    op.drop_index("ix_ai_requests_user_started", table_name="ai_requests")
    op.drop_constraint("uq_outbox_event_message", "outbox", type_="unique")
    op.drop_column("outbox", "next_attempt_at")
    op.drop_column("outbox", "trace_id")
