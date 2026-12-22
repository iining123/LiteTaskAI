import asyncio
import os

import asyncpg
import httpx
from redis.asyncio import Redis
from redis.exceptions import RedisError


async def wait_for_dependencies():
    database = os.environ["BILLING_TEST_DATABASE_URL"].replace("postgresql+asyncpg://", "postgresql://", 1)
    nacos = os.environ["BILLING_TEST_NACOS_URL"].rstrip("/")
    async with (
        Redis.from_url(
            os.environ["BILLING_TEST_REDIS_URL"], socket_connect_timeout=2, socket_timeout=2
        ) as redis,
        httpx.AsyncClient(timeout=2) as http,
    ):
        async with asyncio.timeout(120):
            while True:
                try:
                    connection = await asyncpg.connect(database, timeout=2)
                    await connection.close()
                    await redis.ping()
                    response = await http.get(nacos + "/nacos/v1/console/health/readiness")
                    response.raise_for_status()
                    return
                except (OSError, TimeoutError, asyncpg.PostgresError, RedisError, httpx.HTTPError):
                    await asyncio.sleep(1)


if __name__ == "__main__":
    try:
        asyncio.run(wait_for_dependencies())
    except TimeoutError:
        raise SystemExit("CI PostgreSQL, Redis, or Nacos did not become ready within 120 seconds") from None
