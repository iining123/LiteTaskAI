"""RabbitMQ 发布端。只声明 exchange；billing 的队列和绑定由 billing 自己声明（billing 文档 3.2）。

Messages are published mandatory with returns raised: if no queue is bound yet (billing not
deployed), RabbitMQ returns the message instead of dropping it, publish raises, and the event
stays in the outbox to be retried.
"""

import json

import aio_pika

from ai_orchestrator.contracts.usage_recorded import EXCHANGE


class RabbitPublisher:
    def __init__(self, url: str) -> None:
        self._url = url
        self._connection: aio_pika.abc.AbstractRobustConnection | None = None
        self._exchange: aio_pika.abc.AbstractExchange | None = None

    @property
    def started(self) -> bool:
        return self._exchange is not None

    async def start(self) -> None:
        self._connection = await aio_pika.connect_robust(self._url)
        channel = await self._connection.channel(publisher_confirms=True, on_return_raises=True)
        self._exchange = await channel.declare_exchange(EXCHANGE, aio_pika.ExchangeType.TOPIC, durable=True)

    async def publish(
        self, routing_key: str, message_id: str, payload: dict, *, trace_id: str | None = None,
    ) -> None:
        """Returns once the broker confirms the message; raises if it is returned or not confirmed."""
        assert self._exchange is not None, "RabbitPublisher 未启动"
        message = aio_pika.Message(
            body=json.dumps(payload).encode(),
            content_type="application/json",
            message_id=message_id,
            delivery_mode=aio_pika.DeliveryMode.PERSISTENT,
            headers={"x-trace-id": trace_id} if trace_id else None,
        )
        await self._exchange.publish(message, routing_key=routing_key, mandatory=True)

    async def close(self) -> None:
        if self._connection is not None:
            await self._connection.close()
