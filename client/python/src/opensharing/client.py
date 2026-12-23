from os import PathLike
from threading import Lock

from ._internal.profile_loader import load_profile
from ._internal.shares import decode_shares
from ._internal.transport import Transport
from .errors import OpenSharingError
from .models import Page, PageRequest, Share
from .options import ClientOptions


class OpenSharingClient:
    """Recipient discovery client. Construct with from_profile()."""

    def __init__(self, _transport: Transport) -> None:
        self._transport = _transport
        self._lock = Lock()
        self._closed = False

    @classmethod
    def from_profile(
        cls, path: str | PathLike[str], *, options: ClientOptions | None = None
    ) -> "OpenSharingClient":
        if options is None:
            options = ClientOptions()
        elif not isinstance(options, ClientOptions):
            raise OpenSharingError(
                "INVALID_ARGUMENT",
                "options must be null or a ClientOptions instance.",
                field="options",
            )
        return cls(Transport(load_profile(path), options))

    def list_shares(self, page_request: PageRequest) -> Page[Share]:
        if not isinstance(page_request, PageRequest):
            raise OpenSharingError(
                "INVALID_ARGUMENT",
                "pageRequest must be a non-null PageRequest instance.",
                field="pageRequest",
            )
        size, token = page_request.max_results, page_request.page_token
        if size is not None and (type(size) is not int or not 0 <= size <= 2147483647):
            raise OpenSharingError(
                "INVALID_ARGUMENT",
                "maxResults must be null or an integer between 0 and 2147483647.",
                field="maxResults",
            )
        if token is not None and not isinstance(token, str):
            raise OpenSharingError(
                "INVALID_ARGUMENT",
                "pageToken must be null or a string.",
                field="pageToken",
            )
        query = {}
        if size is not None:
            query["maxResults"] = size
        if token:
            query["pageToken"] = token
        with self._lock:
            if self._closed:
                raise OpenSharingError("CLIENT_CLOSED", "OpenSharing client is closed.")
            return self._transport.get(["shares"], query, decode_shares)

    def close(self) -> None:
        with self._lock:
            self._closed = True
            self._transport.close()

    def __enter__(self) -> "OpenSharingClient":
        return self

    def __exit__(self, exc_type, exc_value, traceback) -> None:
        if exc_type is None:
            self.close()
        else:
            try:
                self.close()
            except OpenSharingError:
                # Preserve the block's exception; explicit close can retry cleanup.
                pass
