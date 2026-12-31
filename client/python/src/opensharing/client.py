from abc import ABC, abstractmethod
from os import PathLike
from types import TracebackType

from .errors import OpenSharingError
from .models import Asset, AssetType, Page, PageRequest, Schema, Share, Volume
from .volume import VolumeClient
from .options import ClientOptions


class OpenSharingClient(ABC):
    """Recipient discovery contract. Construct the REST client with from_profile()."""

    @classmethod
    def from_profile(
        cls, path: str | PathLike[str], *, options: ClientOptions | None = None
    ) -> "OpenSharingClient":
        from ._internal.rest_client import _RestOpenSharingClient

        return _RestOpenSharingClient.from_profile(path, options=options)

    @abstractmethod
    def list_shares(self, page_request: PageRequest) -> Page[Share]:
        """Return one page of shares visible to the recipient."""

    @abstractmethod
    def get_share(self, share: str) -> Share:
        """Return share metadata; missing or inaccessible shares raise OpenSharingError.

        The error preserves the server's HTTP status and error code.
        """

    @abstractmethod
    def list_schemas(self, share: str, page_request: PageRequest) -> Page[Schema]:
        """Return one page of exposed schemas in the share.

        Follow next_page_token even when items is empty.
        """

    @abstractmethod
    def list_assets(
        self, asset_type: AssetType, share: str, schema: str, page_request: PageRequest
    ) -> Page[Asset]:
        """Return one schema's page, with Table/Volume items matching asset_type.

        Follow next_page_token even when items is empty.
        """

    @abstractmethod
    def list_all_assets(
        self, asset_type: AssetType, share: str, page_request: PageRequest
    ) -> Page[Asset]:
        """Return one page across schemas, with Table/Volume items matching asset_type.

        Follow next_page_token even when items is empty.
        """

    @abstractmethod
    def get_asset(
        self, asset_type: AssetType, share: str, schema: str, name: str
    ) -> Asset:
        """Return a Table or Volume, as selected by asset_type.

        Missing or inaccessible assets raise OpenSharingError with server status and code.
        """

    @abstractmethod
    def volume(self, volume: Volume) -> VolumeClient:
        """Return a facade sharing this client's transport and lifecycle, without HTTP.

        Reject None, empty, "." and ".." share/schema/name values; closed clients raise RuntimeError.
        """

    @abstractmethod
    def close(self) -> None:
        """Call after all operations finish; do not overlap calls to close."""

    def __enter__(self) -> "OpenSharingClient":
        return self

    def __exit__(
        self,
        exc_type: type[BaseException] | None,
        exc_value: BaseException | None,
        traceback: TracebackType | None,
    ) -> None:
        if exc_type is None:
            self.close()
        else:
            try:
                self.close()
            except OpenSharingError:
                # Preserve the block's exception; explicit close can retry cleanup.
                pass
