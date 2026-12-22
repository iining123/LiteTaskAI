from calendar import monthrange
from datetime import UTC, datetime
from zoneinfo import ZoneInfo


def _boundary(month_index: int, anchor_day: int, zone: ZoneInfo) -> datetime:
    year, month_offset = divmod(month_index, 12)
    month = month_offset + 1
    day = min(anchor_day, monthrange(year, month)[1])
    return datetime(year, month, day, tzinfo=zone)


def compute_period(anchor_day: int, timezone: str, now: datetime) -> tuple[str, datetime, datetime]:
    if type(anchor_day) is not int or not 1 <= anchor_day <= 31:
        raise ValueError("anchor_day must be an integer between 1 and 31")
    if not isinstance(now, datetime) or now.tzinfo is None or now.utcoffset() is None:
        raise ValueError("now must be a timezone-aware datetime")
    if not isinstance(timezone, str) or not timezone:
        raise ValueError("timezone must be an IANA timezone name")
    zone = ZoneInfo(timezone)
    local_now = now.astimezone(zone)
    month_index = local_now.year * 12 + local_now.month - 1
    start = _boundary(month_index, anchor_day, zone)
    if now.astimezone(UTC) < start.astimezone(UTC):
        month_index -= 1
        start = _boundary(month_index, anchor_day, zone)
    next_reset_at = _boundary(month_index + 1, anchor_day, zone)
    return start.date().isoformat(), start, next_reset_at
