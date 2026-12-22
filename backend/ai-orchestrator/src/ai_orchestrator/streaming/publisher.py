"""把 SSE 事件写入 Redis Stream，seq 在请求内递增，作为 SSE 的 id。"""

import json

from redis.asyncio import Redis

from ai_orchestrator.contracts.sse_events import SseEvent
from ai_orchestrator.persistence import redis_keys

STREAM_MAXLEN = 5000


class EventPublisher:
    def __init__(self, redis: Redis) -> None:
        self._redis = redis

    async def publish(self, event: SseEvent) -> int:
        seq = await self._redis.incr(redis_keys.request_seq(event.request_id))
        await self._redis.xadd(
            redis_keys.request_events(event.request_id),
            {"seq": seq, "event": event.event, "data": json.dumps(event.model_dump(mode="json", by_alias=True))},
            maxlen=STREAM_MAXLEN,
        )
        return seq

    async def close(self, request_id) -> None:
        """请求结束后给事件流设置过期时间。"""
        for key in (redis_keys.request_events(request_id), redis_keys.request_seq(request_id)):
            await self._redis.expire(key, redis_keys.RETAIN_AFTER_FINISH_SECONDS)
