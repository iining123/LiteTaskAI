import sqlalchemy as sa
from alembic import op
from sqlalchemy.dialects import postgresql

revision = "0001_core"
down_revision = None
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.create_table(
        "subscriptions",
        sa.Column("workspace_id", sa.Uuid(), primary_key=True),
        sa.Column("plan_name", sa.Text(), nullable=False),
        sa.Column("anchor_day", sa.Integer(), nullable=False),
        sa.Column("timezone", sa.Text(), nullable=False),
        sa.Column("pending_plan_name", sa.Text(), nullable=True),
        sa.Column("pending_effective_at", sa.DateTime(timezone=True), nullable=True),
        sa.Column("created_at", sa.DateTime(timezone=True), server_default=sa.func.now(), nullable=False),
        sa.Column("updated_at", sa.DateTime(timezone=True), server_default=sa.func.now(), nullable=False),
        sa.CheckConstraint("anchor_day BETWEEN 1 AND 31", name="ck_subscription_anchor"),
        sa.CheckConstraint(
            "(pending_plan_name IS NULL) = (pending_effective_at IS NULL)",
            name="ck_subscription_pending_pair",
        ),
    )
    op.create_table(
        "member_caps",
        sa.Column("workspace_id", sa.Uuid(), primary_key=True),
        sa.Column("subject", sa.Text(), primary_key=True),
        sa.Column("cap", sa.BigInteger(), nullable=True),
        sa.Column("updated_at", sa.DateTime(timezone=True), server_default=sa.func.now(), nullable=False),
        sa.CheckConstraint("cap IS NULL OR cap >= 0", name="ck_member_cap_nonnegative"),
    )
    op.create_table(
        "policy_versions",
        sa.Column("version", sa.Text(), primary_key=True),
        sa.Column("document", postgresql.JSONB(), nullable=False),
        sa.Column("source", sa.Text(), nullable=False),
        sa.Column("created_at", sa.DateTime(timezone=True), server_default=sa.func.now(), nullable=False),
    )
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
    op.drop_table("policy_versions")
    op.drop_table("member_caps")
    op.drop_table("subscriptions")
