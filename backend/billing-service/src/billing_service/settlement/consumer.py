import asyncio
import json
import logging

import aio_pika
from pydantic import ValidationError

from billing_service.errors import BillingError

log = logging.getLogger(__name__)


class UsageConsumer:
    def __init__(self, url, settlements, events):
        self.url = url
        self.settlements = settlements
        self.events = events

    async def handle(self, message):
        trace_id = str((message.headers or {}).get("x-trace-id", message.message_id or "mq"))
        try:
            payload = json.loads(message.body)
            if not isinstance(payload, dict):
                raise ValueError("Event must be an object")
            await self.settlements.process(payload, trace_id)
        except (ValidationError, ValueError, UnicodeDecodeError) as error:
            fields = (
                [dict(path=".".join(map(str, item["loc"])), problem=item["msg"]) for item in error.errors()]
                if isinstance(error, ValidationError)
                else [dict(path="body", problem=str(error))]
            )
            self.events.record(
                "billing.event_received",
                "REJECTED",
                trace_id,
                dict(fields=fields, unknownFields=[], unknownReason=False, schemaVersion=None),
            )
            await message.reject(requeue=False)
        except BillingError as error:
            if error.code == 40001:
                self.events.record(
                    "billing.event_received",
                    "REJECTED",
                    trace_id,
                    dict(
                        fields=[dict(path="requestId", problem=error.message)],
                        unknownFields=[],
                        unknownReason=False,
                        schemaVersion=None,
                    ),
                )
                await message.reject(requeue=False)
            else:
                await asyncio.sleep(1)
                await message.nack(requeue=True)
        except Exception:
            log.exception("Settlement deferred trace_id=%s", trace_id)
            await asyncio.sleep(1)
            await message.nack(requeue=True)
        else:
            await message.ack()

    async def dead_letter_count(self):
        """Messages waiting in the DLQ, or None when RabbitMQ cannot be asked (v1.1 5.4)."""
        try:
            async with asyncio.timeout(3):
                connection = await aio_pika.connect(self.url)
                async with connection:
                    channel = await connection.channel()
                    queue = await channel.declare_queue("billing.usage.recorded.dlq", passive=True)
                    return queue.declaration_result.message_count
        except Exception:
            log.warning("Dead-letter queue depth unavailable", exc_info=True)
            return None

    async def run(self):
        while True:
            try:
                async with await aio_pika.connect_robust(self.url) as connection:
                    channel = await connection.channel()
                    await channel.set_qos(prefetch_count=10)
                    exchange = await channel.declare_exchange(
                        "ai.event.exchange", aio_pika.ExchangeType.TOPIC, durable=True
                    )
                    await channel.declare_queue("billing.usage.recorded.dlq", durable=True)
                    queue = await channel.declare_queue(
                        "billing.usage.recorded",
                        durable=True,
                        arguments={
                            "x-dead-letter-exchange": "",
                            "x-dead-letter-routing-key": "billing.usage.recorded.dlq",
                        },
                    )
                    await queue.bind(exchange, routing_key="ai.usage.recorded")
                    async with queue.iterator() as messages:
                        async for message in messages:
                            await self.handle(message)
            except asyncio.CancelledError:
                raise
            except Exception:
                log.exception("Billing consumer reconnecting")
                await asyncio.sleep(5)
