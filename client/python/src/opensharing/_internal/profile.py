from dataclasses import dataclass, field

from datetime import datetime


@dataclass(frozen=True, slots=True)
class Profile:
    share_credentials_version: int
    endpoint: str
    bearer_token: str = field(repr=False)
    expiration_time: datetime | None = None
    expiration_time_text: str | None = field(default=None, repr=False)
