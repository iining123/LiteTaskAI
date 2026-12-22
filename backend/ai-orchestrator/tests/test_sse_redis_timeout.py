"""The SSE reader blocks on XREAD; the Redis socket read timeout must outlast that block."""

from ai_orchestrator.streaming.sse import HEARTBEAT_SECONDS, create_redis


def test_read_timeout_outlasts_the_blocking_xread() -> None:
    redis = create_redis("redis://localhost:6379/0")
    connection = redis.connection_pool.make_connection()

    # redis-py 8 defaults to 5 s; anything at or below the XREAD block cuts live streams.
    assert connection.socket_timeout is not None
    assert connection.socket_timeout > HEARTBEAT_SECONDS
    assert connection.socket_connect_timeout is not None
    assert redis.connection_pool.connection_kwargs["decode_responses"] is True
