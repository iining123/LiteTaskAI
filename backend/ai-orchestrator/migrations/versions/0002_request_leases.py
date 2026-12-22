"""Add request leases and the request state transition log.

Revision ID: 0002_request_leases
Revises: 0001_initial_persistence
Create Date: 2026-10-19
"""

from collections.abc import Sequence

import sqlalchemy as sa
from alembic import op
from sqlalchemy.dialects import postgresql

revision: str = "0002_request_leases"
down_revision: str | None = "0001_initial_persistence"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    op.add_column("ai_requests", sa.Column("owner", sa.String(length=100), nullable=True))
    op.add_column("ai_requests", sa.Column("heartbeat_at", sa.DateTime(timezone=True), nullable=True))
    op.create_table(
        "ai_request_transitions",
        sa.Column("id", sa.BigInteger(), primary_key=True, autoincrement=True),
        sa.Column(
            "request_id", postgresql.UUID(as_uuid=True), sa.ForeignKey("ai_requests.id"), nullable=False
        ),
        sa.Column("from_state", sa.String(length=20), nullable=True),
        sa.Column("to_state", sa.String(length=20), nullable=False),
        sa.Column("reason", sa.String(length=200), nullable=False),
        sa.Column("actor", sa.String(length=100), nullable=False),
        sa.Column("created_at", sa.DateTime(timezone=True), nullable=False, server_default=sa.text("now()")),
    )
    op.create_index("ix_request_transitions_request", "ai_request_transitions", ["request_id", "id"])


def downgrade() -> None:
    op.drop_index("ix_request_transitions_request", table_name="ai_request_transitions")
    op.drop_table("ai_request_transitions")
    op.drop_column("ai_requests", "heartbeat_at")
    op.drop_column("ai_requests", "owner")
