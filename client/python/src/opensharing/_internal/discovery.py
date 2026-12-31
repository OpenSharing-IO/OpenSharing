from collections.abc import Callable
from typing import TypeVar

from ..errors import OpenSharingError
from ..models import Asset, AssetType, Page, Schema, Share, Table, Volume

T = TypeVar("T")


def _invalid() -> OpenSharingError:
    return OpenSharingError(
        "INVALID_RESPONSE", "Invalid OpenSharing discovery response.", http_status=200
    )


def _string(data: dict, field: str) -> str | None:
    value = data.get(field)
    if value is None:
        return None
    if not isinstance(value, str):
        raise _invalid()
    return value


def _required_string(data: dict, field: str) -> str:
    value = _string(data, field)
    if value is None:
        raise _invalid()
    return value


def _page(data: object, decode_item: Callable[[object], T]) -> Page[T]:
    if not isinstance(data, dict):
        raise _invalid()
    items = data.get("items")
    if items is None:
        items = []
    if not isinstance(items, list):
        raise _invalid()
    token = _string(data, "nextPageToken")
    return Page((decode_item(item) for item in items), token or None)


def _share(data: object) -> Share:
    if not isinstance(data, dict):
        raise _invalid()
    properties = data.get("properties")
    if properties is not None and (
        not isinstance(properties, dict)
        or not all(isinstance(value, str) for value in properties.values())
    ):
        raise _invalid()
    return Share(
        name=_required_string(data, "name"),
        id=_string(data, "id"),
        display_name=_string(data, "displayName"),
        comment=_string(data, "comment"),
        properties=properties,
    )


def _schema(data: object) -> Schema:
    if not isinstance(data, dict):
        raise _invalid()
    return Schema(_required_string(data, "name"), _required_string(data, "share"))


def decode_share(data: object) -> Share:
    if not isinstance(data, dict):
        raise _invalid()
    return _share(data.get("share"))


def decode_shares(data: object) -> Page[Share]:
    return _page(data, _share)


def decode_schemas(data: object) -> Page[Schema]:
    return _page(data, _schema)


def _strings(data: dict, field: str) -> tuple[str, ...] | None:
    value = data.get(field)
    if value is None:
        return None
    if not isinstance(value, list) or not all(isinstance(item, str) for item in value):
        raise _invalid()
    return tuple(value)


def decode_asset(asset_type: AssetType, data: object) -> Asset:
    if not isinstance(data, dict):
        raise _invalid()
    name = _required_string(data, "name")
    share = _required_string(data, "share")
    schema = _required_string(data, "schema")
    share_id, asset_id = _string(data, "shareId"), _string(data, "id")
    if asset_type is AssetType.TABLE:
        return Table(
            name=name,
            share=share,
            schema=schema,
            location=_string(data, "location"),
            share_id=share_id,
            id=asset_id,
            auxiliary_locations=_strings(data, "auxiliaryLocations"),
            access_modes=_strings(data, "accessModes"),
            format=_strings(data, "format"),
        )
    if asset_type is AssetType.VOLUME:
        return Volume(
            name,
            share,
            schema,
            _required_string(data, "storageLocation"),
            share_id,
            asset_id,
        )
    raise AssertionError("AssetType decoder is not implemented.")


def decode_assets(asset_type: AssetType, data: object) -> Page[Asset]:
    return _page(data, lambda item: decode_asset(asset_type, item))
