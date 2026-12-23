from dataclasses import dataclass, field

from .expiration import ExpirationTime


@dataclass(frozen=True, slots=True)
class Profile:
    share_credentials_version: int
    endpoint: str
    bearer_token: str = field(repr=False)
    expiration_time: ExpirationTime | None = None
    iceberg_endpoint: str | None = None
