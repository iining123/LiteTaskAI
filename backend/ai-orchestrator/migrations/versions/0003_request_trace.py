"""Add the request trace (one row per step) and engineers' verdicts on it.

Revision ID: 0003_request_trace
Revises: 0002_request_leases
Create Date: 2026-10-29
"""

from collections.abc import Sequence

import sqlalchemy as sa
from alembic import op
from sqlalchemy.dialects import postgresql

revision: str = "0003_request_trace"
down_revision: str | None = "0002_request_leases"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    op.create_table(
        "ai_trace_steps",
        sa.Column("id", sa.BigInteger(), primary_key=True, autoincrement=True),
        sa.Column(
            "request_id", postgresql.UUID(as_uuid=True), sa.ForeignKey("ai_requests.id"), nullable=False
        ),
        sa.Column(
            "parent_id", sa.BigInteger(), sa.ForeignKey("ai_trace_steps.id", ondelete="CASCADE"), nullable=True
        ),
        sa.Column("kind", sa.String(length=20), nullable=False),
        sa.Column("name", sa.String(length=100), nullable=False),
        sa.Column("round", sa.Integer(), nullable=True),
        sa.Column("agent_run_id", postgresql.UUID(as_uuid=True), nullable=True),
        sa.Column("prompt_version", sa.String(length=200), nullable=True),
        sa.Column("model", sa.String(length=100), nullable=True),
        sa.Column("input", postgresql.JSONB(), nullable=True),
        sa.Column("output", postgresql.JSONB(), nullable=True),
        sa.Column("status", sa.String(length=20), nullable=False),
        sa.Column("error", sa.Text(), nullable=True),
        sa.Column("started_at", sa.DateTime(timezone=True), nullable=False, server_default=sa.text("now()")),
        sa.Column("finished_at", sa.DateTime(timezone=True), nullable=True),
    )
    op.create_index("ix_trace_steps_request", "ai_trace_steps", ["request_id", "id"])
    op.create_table(
        "ai_trace_verdicts",
        sa.Column("id", sa.BigInteger(), primary_key=True, autoincrement=True),
        sa.Column(
            "request_id", postgresql.UUID(as_uuid=True), sa.ForeignKey("ai_requests.id"), nullable=False
        ),
        sa.Column("step_id", sa.BigInteger(), sa.ForeignKey("ai_trace_steps.id"), nullable=True),
        sa.Column("verdict", sa.String(length=10), nullable=False),
        sa.Column("error_type", sa.String(length=50), nullable=True),
        sa.Column("note", sa.Text(), nullable=True),
        sa.Column("reviewer", sa.String(length=100), nullable=False),
        sa.Column("created_at", sa.DateTime(timezone=True), nullable=False, server_default=sa.text("now()")),
    )
    op.create_index("ix_trace_verdicts_request", "ai_trace_verdicts", ["request_id"])
    op.add_column(
        "usage_records",
        sa.Column(
            "trace_step_id",
            sa.BigInteger(),
            sa.ForeignKey("ai_trace_steps.id", ondelete="SET NULL"),
            nullable=True,
        ),
    )


def downgrade() -> None:
    op.drop_column("usage_records", "trace_step_id")
    op.drop_index("ix_trace_verdicts_request", table_name="ai_trace_verdicts")
    op.drop_table("ai_trace_verdicts")
    op.drop_index("ix_trace_steps_request", table_name="ai_trace_steps")
    op.drop_table("ai_trace_steps")
