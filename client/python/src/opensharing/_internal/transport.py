import json
import re
import time
from collections.abc import Callable, Mapping, Sequence
from datetime import datetime, timezone
from socket import gaierror
from typing import TypeVar
from urllib.parse import quote

import requests
from urllib3.exceptions import ReadTimeoutError

from ..errors import OpenSharingError
from ..options import ClientOptions
from .profile import Profile

T = TypeVar("T")


class Transport:
    def __init__(
        self,
        profile: Profile,
        options: ClientOptions,
        *,
        session_factory: Callable = requests.Session,
        clock: Callable = lambda: datetime.now(timezone.utc),
        sleep: Callable = time.sleep,
    ) -> None:
        self._profile = profile
        self._options = options
        self._session_factory = session_factory
        self._clock = clock
        self._sleep = sleep
        self._session = None

    def _check_expiration(self) -> None:
        expiration = self._profile.expiration_time
        if expiration is not None and expiration.is_expired_at(self._clock()):
            raise OpenSharingError(
                "PROFILE_TOKEN_EXPIRED",
                "The profile's bearer token has expired.",
                field="expirationTime",
            )

    def get(
        self,
        segments: Sequence[str],
        query: Mapping[str, str | int],
        decode: Callable[[object], T],
    ) -> T:
        url = (
            self._profile.endpoint + "/" + "/".join(quote(s, safe="") for s in segments)
        )
        for attempt in range(4):
            self._check_expiration()
            if self._session is None:
                self._session = self._create_session()
            response = None
            status = None
            retry = False
            failure = None
            try:
                request = requests.Request(
                    "GET",
                    url,
                    params=query,
                    headers={"Authorization": "Bearer " + self._profile.bearer_token},
                )
                prepared = self._session.prepare_request(request)
                # Requests normalizes existing escapes; retain the provider's path prefix.
                prepared.url = url + (
                    "?" + prepared.url.split("?", 1)[1] if "?" in prepared.url else ""
                )
                self._check_expiration()
                response = self._session.send(
                    prepared,
                    stream=True,
                    timeout=(
                        self._options.connect_timeout_seconds,
                        self._options.read_timeout_seconds,
                    ),
                )
                status = response.status_code
                body = response.content
                if status == 200:
                    try:
                        data = json.loads(
                            body.decode("utf-8"), parse_constant=_invalid_constant
                        )
                    except (UnicodeError, ValueError, RecursionError):
                        raise OpenSharingError(
                            "INVALID_RESPONSE",
                            "Invalid OpenSharing response.",
                            http_status=200,
                        ) from None
                    return decode(data)
                failure = self._server_error(status, body)
                retry = status == 429 or 500 <= status <= 599
            except (
                requests.exceptions.InvalidHeader,
                requests.exceptions.InvalidURL,
                requests.exceptions.InvalidSchema,
                requests.exceptions.MissingSchema,
                UnicodeEncodeError,
            ):
                failure = OpenSharingError(
                    "CLIENT_ERROR", "Failed to construct OpenSharing HTTP request."
                )
                raise failure from None
            except (requests.RequestException, OSError) as error:
                failure = error
                if isinstance(error, requests.RequestException) and not isinstance(
                    error,
                    (
                        requests.ConnectionError,
                        requests.Timeout,
                        requests.exceptions.ChunkedEncodingError,
                        requests.exceptions.ContentDecodingError,
                    ),
                ):
                    raise
                if status is not None and status != 200:
                    failure = self._server_error(status, None)
                    retry = status == 429 or 500 <= status <= 599
                else:
                    kind = _network_kind(error) or "network I/O failed"
                    failure = OpenSharingError(
                        "NETWORK_ERROR", f"OpenSharing {kind}.", http_status=status
                    )
                    retry = kind in (
                        "connection timed out",
                        "read timed out",
                        "connection reset",
                        "DNS resolution failed",
                    )
            except BaseException as error:
                # Cleanup must preserve cancellation and the operation's original error.
                failure = error
                raise
            finally:
                if response is not None:
                    try:
                        response.close()
                    except OSError:
                        if failure is None:
                            raise OpenSharingError(
                                "CLIENT_ERROR",
                                "Failed to release OpenSharing response.",
                            ) from None
            if not retry or attempt == 3:
                raise failure from None
            self._sleep(2**attempt)
        raise AssertionError("unreachable")

    def _create_session(self):
        session = None
        try:
            session = self._session_factory()
            session.mount("http://", requests.adapters.HTTPAdapter(max_retries=0))
            session.mount("https://", requests.adapters.HTTPAdapter(max_retries=0))
            return session
        except OSError:
            if session is not None:
                try:
                    session.close()
                except OSError:
                    pass
            raise OpenSharingError(
                "CLIENT_ERROR", "Failed to initialize OpenSharing HTTP client."
            ) from None

    def _server_error(self, status: int, body: bytes | None) -> OpenSharingError:
        code = None
        message = f"OpenSharing request failed with HTTP status {status}."
        if body is not None:
            try:
                data = json.loads(
                    body.decode("utf-8"), parse_constant=_invalid_constant
                )
                if (
                    isinstance(data, dict)
                    and isinstance(data.get("errorCode"), str)
                    and isinstance(data.get("message"), str)
                ):
                    code, message = (
                        self._safe(data["errorCode"]),
                        self._safe(data["message"]),
                    )
            except (UnicodeError, ValueError, RecursionError):
                pass
        return OpenSharingError(
            "SERVER_ERROR", message, http_status=status, server_error_code=code
        )

    def _safe(self, value: str) -> str:
        value = value.replace(self._profile.bearer_token, "[REDACTED]")
        return re.sub(r"https?://[^\s\"<>]+", "[REDACTED_URL]", value)

    def close(self) -> None:
        if self._session is not None:
            try:
                self._session.close()
            except OSError:
                raise OpenSharingError(
                    "CLIENT_ERROR", "Failed to close OpenSharing client."
                ) from None
            self._session = None


def _invalid_constant(value: str) -> None:
    raise ValueError


def _network_kind(error: BaseException) -> str | None:
    if isinstance(error, requests.exceptions.SSLError):
        return "certificate validation failed"
    if isinstance(error, requests.exceptions.ConnectTimeout):
        return "connection timed out"
    pending, seen = [error], set()
    while pending:
        current = pending.pop()
        if id(current) in seen:
            continue
        seen.add(id(current))
        if isinstance(current, gaierror):
            return "DNS resolution failed"
        if isinstance(
            current, (requests.exceptions.ReadTimeout, ReadTimeoutError, TimeoutError)
        ):
            return "read timed out"
        if isinstance(current, ConnectionResetError):
            return "connection reset"
        if isinstance(current, ConnectionRefusedError):
            return "connection refused"
        if isinstance(current, BaseException):
            pending.extend(current.args)
            if current.__cause__ is not None:
                pending.append(current.__cause__)
    return None
