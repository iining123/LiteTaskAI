"""Billing v1.1 (P3): expiry reviews for reservations that expired without settlement."""

import sqlalchemy as sa
from alembic import op

revision = "0004_expiry_reviews"
down_revision = "0003_ledger"
branch_labels = None
depends_on = None


def upgrade():
    op.create_table(
        "expiry_reviews",
        sa.Column("reservation_id", sa.Text(), primary_key=True),
        sa.Column("request_id", sa.Uuid(), nullable=False, unique=True),
        sa.Column("workspace_id", sa.Uuid(), nullable=False),
        sa.Column("user_id", sa.Uuid(), nullable=False),
        sa.Column("granted_tokens", sa.BigInteger(), nullable=False),
        sa.Column("expired_at", sa.DateTime(timezone=True), nullable=False),
        sa.Column("status", sa.Text(), nullable=False),
        sa.Column("attempts", sa.Integer(), nullable=False, server_default="0"),
        sa.Column("next_check_at", sa.DateTime(timezone=True), nullable=False),
        sa.Column("result", sa.Text()),
        sa.Column("created_at", sa.DateTime(timezone=True), server_default=sa.func.now(), nullable=False),
        sa.Column("resolved_at", sa.DateTime(timezone=True)),
        sa.CheckConstraint(
            "status IN ('PENDING','RECOVERED','RESOLVED','UNVERIFIABLE')", name="ck_expiry_review_status"
        ),
    )
    op.create_index("ix_expiry_reviews_due", "expiry_reviews", ["status", "next_check_at"])


def downgrade():
    op.drop_table("expiry_reviews")
