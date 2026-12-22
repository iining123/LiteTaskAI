from datetime import UTC, datetime, timedelta
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

import pytest

from billing_service.periods import compute_period


@pytest.mark.parametrize(
    ("anchor", "timezone", "instant", "key", "next_reset"),
    [
        (15, "Australia/Sydney", "2026-11-14T12:59:59Z", "2026-10-15", "2026-11-15T00:00:00+11:00"),
        (15, "Australia/Sydney", "2026-11-14T13:00:00Z", "2026-11-15", "2026-12-15T00:00:00+11:00"),
        (31, "Australia/Sydney", "2027-02-15T00:00:00Z", "2027-01-31", "2027-02-28T00:00:00+11:00"),
        (31, "Australia/Sydney", "2027-03-01T00:00:00Z", "2027-02-28", "2027-03-31T00:00:00+11:00"),
        (1, "Australia/Sydney", "2027-04-10T00:00:00Z", "2027-04-01", "2027-05-01T00:00:00+10:00"),
        (1, "UTC", "2026-11-30T23:30:00Z", "2026-11-01", "2026-12-01T00:00:00+00:00"),
        (1, "Australia/Sydney", "2026-11-30T23:30:00Z", "2026-12-01", "2027-01-01T00:00:00+11:00"),
        (29, "Australia/Sydney", "2028-02-29T13:00:00Z", "2028-02-29", "2028-03-29T00:00:00+11:00"),
    ],
)
def test_shared_period_contract(anchor, timezone, instant, key, next_reset):
    now = datetime.fromisoformat(instant)
    period_key, start, end = compute_period(anchor, timezone, now)

    assert period_key == key
    assert start.date().isoformat() == key
    assert end.isoformat() == next_reset
    assert start.hour == start.minute == start.second == start.microsecond == 0
    assert isinstance(start.tzinfo, ZoneInfo)
    assert start.tzinfo.key == end.tzinfo.key == timezone
    assert start.astimezone(UTC) <= now < end.astimezone(UTC)


@pytest.mark.parametrize("timezone", ["Australia/Sydney", "UTC", "America/New_York"])
@pytest.mark.parametrize("anchor", [1, 15, 28, 29, 30, 31])
def test_periods_are_contiguous_at_every_reset(timezone, anchor):
    instant = datetime(2026, 1, 1, tzinfo=UTC)
    for _ in range(36):
        key, start, end = compute_period(anchor, timezone, instant)
        before = end.astimezone(UTC) - timedelta(microseconds=1)
        assert compute_period(anchor, timezone, before) == (key, start, end)
        next_key, next_start, next_end = compute_period(anchor, timezone, end.astimezone(UTC))
        assert next_start == end
        assert next_key == end.date().isoformat()
        assert next_end > next_start
        instant = end.astimezone(UTC)


def test_same_instant_in_another_timezone_has_same_period():
    now = datetime(2026, 11, 14, 13, tzinfo=UTC)
    other = now.astimezone(ZoneInfo("America/New_York"))
    assert compute_period(15, "Australia/Sydney", now) == compute_period(15, "Australia/Sydney", other)


def test_dst_changes_period_duration_without_changing_midnight_boundaries():
    _, start, end = compute_period(1, "Australia/Sydney", datetime(2027, 4, 10, tzinfo=UTC))
    assert start.utcoffset() == timedelta(hours=11)
    assert end.utcoffset() == timedelta(hours=10)
    assert end.astimezone(UTC) - start.astimezone(UTC) == timedelta(days=30, hours=1)


def test_admission_and_completion_on_different_sides_of_reset():
    zone = ZoneInfo("Australia/Sydney")
    admitted_at = datetime(2026, 11, 14, 23, 59, 50, tzinfo=zone)
    completed_at = datetime(2026, 11, 15, 0, 0, 40, tzinfo=zone)
    assert compute_period(15, "Australia/Sydney", admitted_at)[0] == "2026-10-15"
    assert compute_period(15, "Australia/Sydney", completed_at)[0] == "2026-11-15"


@pytest.mark.parametrize("anchor", [0, 32, -1, True, False, 15.0, "15", None])
def test_invalid_anchor_is_rejected(anchor):
    with pytest.raises(ValueError, match="anchor_day"):
        compute_period(anchor, "UTC", datetime(2026, 11, 1, tzinfo=UTC))


def test_naive_timestamp_is_rejected():
    with pytest.raises(ValueError, match="timezone-aware"):
        compute_period(1, "UTC", datetime(2026, 11, 1))


@pytest.mark.parametrize("timezone", ["", None, 10])
def test_empty_or_nonstring_timezone_is_rejected(timezone):
    with pytest.raises(ValueError, match="IANA"):
        compute_period(1, timezone, datetime(2026, 11, 1, tzinfo=UTC))


def test_unknown_timezone_is_rejected():
    with pytest.raises(ZoneInfoNotFoundError):
        compute_period(1, "Invalid/Timezone", datetime(2026, 11, 1, tzinfo=UTC))
