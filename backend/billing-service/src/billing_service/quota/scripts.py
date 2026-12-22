"""Atomic quota operations. All keys in a call share the workspace hash tag.

P3 calls settle(workspace_id, user_id, request_id, period_key,
reservation_id, billable_tokens, charge=True). P3 commits its ledger first.
Settlement never creates missing counters: recover them from the ledger first.
"""

import json
from pathlib import Path
from uuid import UUID

from billing_service import redis_keys
from billing_service.errors import BillingError

ROOT = Path(__file__).with_name("lua")


class QuotaScripts:
    def __init__(self, redis, policies=None):
        self.redis = redis
        self.policies = policies
        self.operations = {
            name: redis.register_script((ROOT / f"{name}.lua").read_text())
            for name in ("init_period", "admit", "extend", "release", "settle", "abort")
        }

    @staticmethod
    def prefix(workspace_id):
        return f"billing:{{{workspace_id}}}:"

    async def execute(self, name, keys, args):
        result = await self.operations[name](keys=keys, args=args)
        decoded = json.loads(result)
        if "error" in decoded:
            code = decoded["error"]
            data = (
                {"fields": [{"path": "requestId", "problem": decoded.get("message", "parameter mismatch")}]}
                if code == 40001 and name == "admit"
                else None
            )
            raise BillingError(code, decoded.get("message", "Quota operation rejected."), data)
        return decoded

    async def init_period(self, ws, user, period, previous, limit, cap, expiry, carry):
        return await self.execute(
            "init_period",
            [
                redis_keys.quota(ws, period),
                redis_keys.member(ws, user, period),
                redis_keys.quota(ws, previous),
            ],
            [limit, "" if cap is None else cap, expiry, int(carry)],
        )

    async def admit(
        self,
        ws,
        user,
        period,
        request,
        reservation,
        requested,
        minimum,
        version,
        ttl,
        metadata,
        parameters=None,
        deadline_ms=0,
    ):
        prefix = self.prefix(ws)
        return await self.execute(
            "admit",
            [
                redis_keys.quota(ws, period),
                redis_keys.member(ws, user, period),
                prefix + "req:" + str(request),
                prefix + "r:" + reservation,
                prefix + "pending",
            ],
            [
                requested,
                minimum,
                version,
                ttl,
                reservation,
                str(request),
                str(user),
                period,
                metadata,
                json.dumps(
                    parameters
                    or {
                        "workspaceId": str(ws),
                        "userId": str(user),
                        "requestId": str(request),
                        "requestedTokens": requested,
                    },
                    sort_keys=True,
                ),
                deadline_ms,
            ],
        )

    async def extend(self, ws, user, period, reservation, seq, requested, minimum):
        prefix = self.prefix(ws)
        return await self.execute(
            "extend",
            [
                redis_keys.quota(ws, period),
                redis_keys.member(ws, user, period),
                prefix + "r:" + reservation,
                prefix + "extend:" + reservation + ":" + str(seq),
                prefix + "pending",
            ],
            [seq, requested, minimum, reservation],
        )

    async def release(self, ws, user, period, reservation):
        prefix = self.prefix(ws)
        return await self.execute(
            "release",
            [
                redis_keys.quota(ws, period),
                redis_keys.member(ws, user, period),
                prefix + "r:" + reservation,
                prefix + "pending",
            ],
            [reservation],
        )

    async def settle(
        self,
        workspace_id: UUID,
        user_id: UUID,
        request_id: UUID,
        period_key: str,
        reservation_id: str | None,
        billable_tokens: int,
        charge: bool = True,
        current_period_key: str | None = None,
    ) -> dict:
        if type(billable_tokens) is not int or not 0 <= billable_tokens <= 9007199254740991:
            raise ValueError("billable_tokens must be a nonnegative safe integer")
        prefix = self.prefix(workspace_id)
        return await self.execute(
            "settle",
            [
                redis_keys.quota(workspace_id, period_key),
                redis_keys.member(workspace_id, user_id, period_key),
                prefix + "r:" + (reservation_id or "none"),
                prefix + "settled:" + str(request_id),
                prefix + "pending",
                redis_keys.quota(workspace_id, current_period_key or period_key),
            ],
            [
                billable_tokens if charge else 0,
                str(request_id),
                str(user_id),
                period_key,
                reservation_id or "",
                json.dumps(
                    {
                        "userId": str(user_id),
                        "periodKey": period_key,
                        "reservationId": reservation_id,
                        "billableTokens": billable_tokens,
                        "charge": charge,
                    },
                    sort_keys=True,
                ),
                current_period_key or "",
                int(
                    self.policies is not None
                    and self.policies.current.policy.overage_settlement == "carry_over"
                ),
            ],
        )

    async def abort(self, ws, user, period, request, reservation):
        prefix = self.prefix(ws)
        return await self.execute(
            "abort",
            [
                redis_keys.quota(ws, period),
                redis_keys.member(ws, user, period),
                prefix + "r:" + reservation,
                prefix + "pending",
                prefix + "req:" + str(request),
            ],
            [reservation],
        )
