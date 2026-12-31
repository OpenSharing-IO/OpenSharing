from collections.abc import Iterable, Mapping
from dataclasses import dataclass, field, fields
from types import MappingProxyType
from typing import Generic, TypeVar

T = TypeVar("T")


@dataclass(frozen=True, slots=True)
class PageRequest:
    max_results: int | None = None
    page_token: str | None = None


@dataclass(frozen=True)
class Page(Generic[T]):
    items: tuple[T, ...]
    next_page_token: str | None = None

    def __init__(self, items: Iterable[T], next_page_token: str | None = None) -> None:
        object.__setattr__(self, "items", tuple(items))
        object.__setattr__(self, "next_page_token", next_page_token)


@dataclass(frozen=True, slots=True)
class Share:
    name: str
    id: str | None = None
    display_name: str | None = None
    comment: str | None = None
    properties: Mapping[str, str] | None = field(default=None, hash=False)

    def __post_init__(self) -> None:
        if self.properties is not None:
            object.__setattr__(
                self, "properties", MappingProxyType(dict(self.properties))
            )

    def __reduce__(self) -> tuple:
        return type(self), tuple(
            dict(self.properties)
            if item.name == "properties" and self.properties is not None
            else getattr(self, item.name)
            for item in fields(self)
        )


@dataclass(frozen=True, slots=True)
class Schema:
    name: str
    share: str
