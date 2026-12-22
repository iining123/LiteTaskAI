from collections.abc import AsyncIterator
from typing import Any, cast
from uuid import UUID

from redis.asyncio import Redis

from ai_orchestrator.persistence import redis_keys

HEARTBEAT_SECONDS = 15
# XREAD blocks for up to HEARTBEAT_SECONDS, so a socket read must be allowed to wait longer.
# redis-py 8 defaults socket_timeout to 5 s, which cut the stream whenever no event arrived for
# 5 s (e.g. during document retrieval) and the browser saw "network error".
REDIS_SOCKET_TIMEOUT_SECONDS = HEARTBEAT_SECONDS + 10
REDIS_CONNECT_TIMEOUT_SECONDS = 5


def create_redis(url: str) -> Redis:
    """Redis client whose read timeout outlasts the blocking XREAD used by stream_events."""
    return Redis.from_url(
        url,
        decode_responses=True,
        socket_timeout=REDIS_SOCKET_TIMEOUT_SECONDS,
        socket_connect_timeout=REDIS_CONNECT_TIMEOUT_SECONDS,
    )


async def stream_events(redis: Redis, request_id: UUID, last_event_id: int | None) -> AsyncIterator[dict]:

    cursor = "0-0"
    last_seq = last_event_id or 0
    while True:
        batches = cast(
            Any,
            await redis.xread(
                {redis_keys.request_events(request_id): cursor},
                count=100,
                block=HEARTBEAT_SECONDS * 1000,
            ),
        )
        if not batches:
            yield {"comment": "ping"}
            continue
        for _, entries in batches:
            for stream_id, raw in entries:
                cursor = stream_id.decode() if isinstance(stream_id, bytes) else stream_id
                fields = {
                    k.decode() if isinstance(k, bytes) else k: v.decode() if isinstance(v, bytes) else v
                    for k, v in raw.items()
                }
                seq, event = int(fields["seq"]), fields["event"]
                if seq > last_seq:
                    yield {"id": str(seq), "event": event, "data": fields["data"]}
                    last_seq = seq
                if event in ("done", "error"):
                    return
