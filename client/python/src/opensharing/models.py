from collections.abc import Iterable, Mapping
from dataclasses import dataclass, field
from types import MappingProxyType
from typing import Generic, TypeVar

from .errors import OpenSharingError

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
        snapshot = None if items is None else tuple(items)
        if snapshot is None or any(item is None for item in snapshot):
            raise OpenSharingError(
                "INVALID_ARGUMENT",
                "items must be non-null and contain no null elements.",
                field="items",
            )
        object.__setattr__(self, "items", snapshot)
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
            snapshot = dict(self.properties)
            if any(key is None or value is None for key, value in snapshot.items()):
                raise OpenSharingError(
                    "INVALID_ARGUMENT",
                    "properties must not contain null keys or values.",
                    field="properties",
                )
            object.__setattr__(self, "properties", MappingProxyType(snapshot))
