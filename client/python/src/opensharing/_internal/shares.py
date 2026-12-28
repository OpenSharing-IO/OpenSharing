from ..errors import OpenSharingError
from ..models import Page, Share


def _invalid() -> OpenSharingError:
    return OpenSharingError(
        "INVALID_RESPONSE", "Invalid OpenSharing share-list response.", http_status=200
    )


def _string(data: dict, field: str, *, required: bool = False) -> str | None:
    value = data.get(field)
    if value is None and not required:
        return None
    if not isinstance(value, str):
        raise _invalid()
    return value


def decode_shares(data: object) -> Page[Share]:
    if not isinstance(data, dict):
        raise _invalid()
    items = data.get("items")
    if items is None:
        items = []
    if not isinstance(items, list):
        raise _invalid()
    token = _string(data, "nextPageToken")
    shares = []
    for item in items:
        if not isinstance(item, dict):
            raise _invalid()
        properties = item.get("properties")
        if properties is not None and (
            not isinstance(properties, dict)
            or not all(isinstance(value, str) for value in properties.values())
        ):
            raise _invalid()
        shares.append(
            Share(
                name=_string(item, "name", required=True),
                id=_string(item, "id"),
                display_name=_string(item, "displayName"),
                comment=_string(item, "comment"),
                properties=properties,
            )
        )
    return Page(shares, token or None)
