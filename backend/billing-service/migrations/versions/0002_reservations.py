"""P2 reservation lifecycle."""

import sqlalchemy as sa
from alembic import op

revision = "0002_reservations"
down_revision = "0001_core"
branch_labels = None
depends_on = None


def upgrade():
    op.create_table(
        "reservations",
        sa.Column("id", sa.Text(), primary_key=True),
        sa.Column("request_id", sa.Uuid(), nullable=False, unique=True),
        sa.Column("workspace_id", sa.Uuid(), nullable=False),
        sa.Column("user_id", sa.Uuid(), nullable=False),
        sa.Column("period_key", sa.Text(), nullable=False),
        sa.Column("requested", sa.BigInteger(), nullable=False),
        sa.Column("granted", sa.BigInteger(), nullable=False),
        sa.Column("status", sa.Text(), nullable=False),
        sa.Column("policy_version", sa.Text(), nullable=False),
        sa.Column("created_at", sa.DateTime(timezone=True), nullable=False),
        sa.Column("expires_at", sa.DateTime(timezone=True), nullable=False),
        sa.CheckConstraint("requested >= 1 AND granted >= 0", name="ck_reservation_tokens"),
        sa.CheckConstraint("status IN ('HELD','SETTLED','RELEASED','EXPIRED')", name="ck_reservation_status"),
    )
    op.create_index("ix_reservations_expiry", "reservations", ["status", "expires_at"])


def downgrade():
    op.drop_table("reservations")
