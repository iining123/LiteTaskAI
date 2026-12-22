"""Billing v1.1 (P5): record which path delivered each usage event (MQ or direct HTTP).

Revision ID: 0005_usage_delivery_paths
Revises: 0004_billing_usage
Create Date: 2026-11-04
"""

from collections.abc import Sequence

import sqlalchemy as sa
from alembic import op

revision: str = "0005_usage_delivery_paths"
down_revision: str | None = "0004_billing_usage"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    op.add_column("outbox", sa.Column("delivered_via", sa.String(length=10), nullable=True))
    # v1.0 rows that were waiting out a per-row backoff are due at once under the v1.1 relay.
    op.execute("UPDATE outbox SET next_attempt_at = NULL WHERE published_at IS NULL")


def downgrade() -> None:
    op.drop_column("outbox", "delivered_via")
