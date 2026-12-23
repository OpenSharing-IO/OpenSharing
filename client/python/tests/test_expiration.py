from datetime import datetime, timedelta, timezone
from decimal import Decimal, localcontext

import pytest

from opensharing._internal.expiration import ExpirationTime


@pytest.mark.parametrize("year", [1969, 2030])
def test_compares_before_at_and_after_expiration(year):
    now = datetime(year, 1, 1, microsecond=123456, tzinfo=timezone.utc)
    expiration = ExpirationTime.from_datetime(now)
    assert not expiration.is_expired_at(now - timedelta(microseconds=1))
    assert expiration.is_expired_at(now)
    assert expiration.is_expired_at(now + timedelta(microseconds=1))


def test_preserves_digits_beyond_native_clock_precision():
    now = datetime(2030, 1, 1, microsecond=123456, tzinfo=timezone.utc)
    second = ExpirationTime.from_datetime(now).epoch_second
    expiration = ExpirationTime(second, Decimal("0.123456000000000001"))
    with localcontext() as context:
        context.prec = 2
        assert not expiration.is_expired_at(now)
        assert expiration.is_expired_at(now + timedelta(microseconds=1))


def test_equivalent_fractions_have_the_same_value():
    assert ExpirationTime(1, Decimal("0.1")) == ExpirationTime(
        1, Decimal("0.100000000000")
    )
