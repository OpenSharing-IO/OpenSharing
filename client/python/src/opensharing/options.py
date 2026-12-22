from dataclasses import dataclass

from .errors import OpenSharingError


@dataclass(frozen=True, slots=True)
class ClientOptions:
    """Per-attempt connect and read inactivity limits, in seconds."""

    connect_timeout_seconds: int = 10
    read_timeout_seconds: int = 120

    def __post_init__(self) -> None:
        for field, value in (
            ("connectTimeoutSeconds", self.connect_timeout_seconds),
            ("readTimeoutSeconds", self.read_timeout_seconds),
        ):
            if type(value) is not int or not 1 <= value <= 2147483:
                raise OpenSharingError(
                    "INVALID_ARGUMENT",
                    f"{field} must be an integer between 1 and 2147483.",
                    field=field,
                )
