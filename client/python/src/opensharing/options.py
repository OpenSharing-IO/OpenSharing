from dataclasses import dataclass


@dataclass(frozen=True, slots=True)
class ClientOptions:
    """Per-attempt connect and read inactivity limits, in seconds."""

    connect_timeout_seconds: int = 10
    read_timeout_seconds: int = 120

    def __post_init__(self) -> None:
        for name in ("connect_timeout_seconds", "read_timeout_seconds"):
            value = getattr(self, name)
            if type(value) is not int:
                raise TypeError(f"{name} must be an integer.")
            if not 1 <= value <= 2147483:
                raise ValueError(f"{name} must be between 1 and 2147483.")
