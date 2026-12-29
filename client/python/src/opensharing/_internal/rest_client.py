from os import PathLike

from ..client import OpenSharingClient
from ..models import Asset, AssetType, Page, PageRequest, Schema, Share, Volume
from ..credentials import TemporaryCredentials
from ..volume import VolumeClient
from .credentials import decode_credentials
from .volume import _RestVolumeClient
from ..options import ClientOptions
from .profile_loader import load_profile
from .discovery import (
    decode_asset,
    decode_assets,
    decode_share,
    decode_shares,
    decode_schemas,
)
from .transport import Transport


class _RestOpenSharingClient(OpenSharingClient):
    def __init__(self, _transport: Transport) -> None:
        self._transport = _transport
        self._closed = False

    @classmethod
    def from_profile(
        cls, path: str | PathLike[str], *, options: ClientOptions | None = None
    ) -> "OpenSharingClient":
        if options is None:
            options = ClientOptions()
        elif not isinstance(options, ClientOptions):
            raise TypeError("options must be a ClientOptions instance or None.")
        return cls(Transport(load_profile(path), options))

    def list_shares(self, page_request: PageRequest) -> Page[Share]:
        query = _page_query(page_request)
        self._require_open()
        return self._transport.get(["shares"], query, decode_shares)

    def get_share(self, share: str) -> Share:
        _validate_name(share, "share")
        self._require_open()
        return self._transport.get(["shares", share], {}, decode_share)

    def list_schemas(self, share: str, page_request: PageRequest) -> Page[Schema]:
        _validate_name(share, "share")
        query = _page_query(page_request)
        self._require_open()
        return self._transport.get(["shares", share, "schemas"], query, decode_schemas)

    def list_assets(
        self, asset_type: AssetType, share: str, schema: str, page_request: PageRequest
    ) -> Page[Asset]:
        collection = _asset_collection(asset_type)
        _validate_name(share, "share")
        _validate_name(schema, "schema")
        query = _page_query(page_request)
        self._require_open()
        return self._transport.get(
            ["shares", share, "schemas", schema, collection],
            query,
            lambda data: decode_assets(asset_type, data),
        )

    def list_all_assets(
        self, asset_type: AssetType, share: str, page_request: PageRequest
    ) -> Page[Asset]:
        collection = _asset_collection(asset_type)
        _validate_name(share, "share")
        query = _page_query(page_request)
        self._require_open()
        return self._transport.get(
            ["shares", share, "all-" + collection],
            query,
            lambda data: decode_assets(asset_type, data),
        )

    def get_asset(
        self, asset_type: AssetType, share: str, schema: str, name: str
    ) -> Asset:
        collection = _asset_collection(asset_type)
        _validate_name(share, "share")
        _validate_name(schema, "schema")
        _validate_name(name, "name")
        self._require_open()
        return self._transport.get(
            ["shares", share, "schemas", schema, collection, name],
            {},
            lambda data: decode_asset(asset_type, data),
        )

    def volume(self, volume: Volume) -> VolumeClient:
        if not isinstance(volume, Volume):
            raise TypeError("volume must be a Volume instance.")
        _validate_name(volume.share, "share")
        _validate_name(volume.schema, "schema")
        _validate_name(volume.name, "name")
        self._require_open()
        path = (
            "shares",
            volume.share,
            "schemas",
            volume.schema,
            "volumes",
            volume.name,
            "temporary-volume-credentials",
        )
        return _RestVolumeClient(lambda: self._volume_credentials(path))

    def _volume_credentials(self, path: tuple[str, ...]) -> TemporaryCredentials:
        self._require_open()
        return self._transport.post(path, decode_credentials)

    def _require_open(self) -> None:
        if self._closed:
            raise RuntimeError("OpenSharing client is closed.")

    def close(self) -> None:
        self._closed = True
        self._transport.close()


def _asset_collection(asset_type: AssetType) -> str:
    if not isinstance(asset_type, AssetType):
        raise TypeError("asset_type must be an AssetType member.")
    return {AssetType.TABLE: "tables", AssetType.VOLUME: "volumes"}[asset_type]


def _validate_name(value: str, argument: str) -> None:
    if not isinstance(value, str):
        raise TypeError(f"{argument} must be a string.")
    if value in ("", ".", ".."):
        raise ValueError(f"{argument} must not be empty, '.' or '..'.")


def _page_query(page_request: PageRequest) -> dict[str, str | int]:
    if not isinstance(page_request, PageRequest):
        raise TypeError("page_request must be a PageRequest instance.")
    size, token = page_request.max_results, page_request.page_token
    if size is not None:
        if type(size) is not int:
            raise TypeError("max_results must be an integer or None.")
        if not 0 <= size <= 2147483647:
            raise ValueError("max_results must be between 0 and 2147483647.")
    if token is not None and not isinstance(token, str):
        raise TypeError("page_token must be a string or None.")
    query: dict[str, str | int] = {}
    if size is not None:
        query["maxResults"] = size
    if token:
        query["pageToken"] = token
    return query
