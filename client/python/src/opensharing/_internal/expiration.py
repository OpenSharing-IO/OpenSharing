from dataclasses import dataclass
from datetime import datetime, timezone
from decimal import Decimal

_EPOCH = datetime(1970, 1, 1, tzinfo=timezone.utc)


@dataclass(frozen=True, slots=True)
class ExpirationTime:
    epoch_second: int
    fraction: Decimal = Decimal(0)

    @classmethod
    def from_datetime(cls, value: datetime) -> "ExpirationTime":
        elapsed = value - _EPOCH
        return cls(
            elapsed.days * 86400 + elapsed.seconds,
            Decimal(f"0.{elapsed.microseconds:06d}"),
        )

    def is_expired_at(self, now: datetime) -> bool:
        current = self.from_datetime(now)
        return (current.epoch_second, current.fraction) >= (
            self.epoch_second,
            self.fraction,
        )
