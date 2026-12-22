"""P3 durable events, append-only ledger and settlement recovery."""

import sqlalchemy as sa
from alembic import op
from sqlalchemy.dialects import postgresql

revision = "0003_ledger"
down_revision = "0002_reservations"
branch_labels = None
depends_on = None


def upgrade():
    op.create_table(
        "usage_events",
        sa.Column("request_id", sa.Uuid(), primary_key=True),
        sa.Column("payload", postgresql.JSONB(), nullable=False),
        sa.Column("applied_at", sa.DateTime(timezone=True)),
        sa.Column("settlement_result", postgresql.JSONB()),
        sa.Column("created_at", sa.DateTime(timezone=True), server_default=sa.func.now(), nullable=False),
    )
    op.create_table(
        "ledger_entries",
        sa.Column("request_id", sa.Uuid(), primary_key=True),
        sa.Column("entry_type", sa.Text(), primary_key=True),
        sa.Column("id", sa.Uuid(), nullable=False, unique=True),
        sa.Column("workspace_id", sa.Uuid(), nullable=False),
        sa.Column("user_id", sa.Uuid(), nullable=False),
        *(
            sa.Column(name, sa.Text(), nullable=False)
            for name in ("period_key", "capability", "payer", "termination_reason", "policy_version")
        ),
        *(
            sa.Column(name, sa.BigInteger(), nullable=False)
            for name in (
                "input_cache_hit",
                "input_cache_miss",
                "output",
                "reasoning",
                "billable_tokens",
                "granted_tokens",
                "quota_limit",
            )
        ),
        sa.Column("reservation_id", sa.Text()),
        sa.Column("created_at", sa.DateTime(timezone=True), server_default=sa.func.now(), nullable=False),
    )
    op.create_index("ix_ledger_workspace_period", "ledger_entries", ["workspace_id", "period_key"])
    op.execute("""
        CREATE FUNCTION billing_immutable_ledger() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN RAISE EXCEPTION 'Ledger entries are append only'; END $$
    """)
    op.execute("""
        CREATE TRIGGER immutable_ledger BEFORE UPDATE OR DELETE ON ledger_entries
        FOR EACH ROW EXECUTE FUNCTION billing_immutable_ledger()
    """)


def downgrade():
    op.drop_table("ledger_entries")
    op.drop_table("usage_events")
    op.execute("DROP FUNCTION billing_immutable_ledger()")
