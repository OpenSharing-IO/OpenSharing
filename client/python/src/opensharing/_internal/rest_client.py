from os import PathLike

from ..client import OpenSharingClient
from ..models import Page, PageRequest, Share
from ..options import ClientOptions
from .profile_loader import load_profile
from .shares import decode_shares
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
        query = {}
        if size is not None:
            query["maxResults"] = size
        if token:
            query["pageToken"] = token
        if self._closed:
            raise RuntimeError("OpenSharing client is closed.")
        return self._transport.get(["shares"], query, decode_shares)

    def close(self) -> None:
        self._closed = True
        self._transport.close()
