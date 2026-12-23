import json
import re
from datetime import datetime, timezone
from decimal import Decimal
from os import PathLike
from pathlib import Path
from urllib.parse import urlsplit

from ..errors import OpenSharingError
from .expiration import ExpirationTime
from .profile import Profile

_TIMESTAMP = re.compile(
    r"([0-9]{4}-[0-9]{2}-[0-9]{2}T(?:[01][0-9]|2[0-3]):[0-9]{2}:[0-9]{2})"
    r"(?:\.([0-9]+))?(Z|[+-][0-9]{2}:[0-9]{2})"
)


def _object(pairs: list[tuple[str, object]]) -> dict:
    result = {}
    for key, value in pairs:
        if key in result:
            raise OpenSharingError(
                "INVALID_JSON", "Profile file contains duplicate JSON keys."
            )
        result[key] = value
    return result


def _invalid_constant(value: str) -> None:
    raise ValueError


def _error(field: str, message: str) -> OpenSharingError:
    return OpenSharingError("INVALID_PROFILE", message, field=field)


def _field(data: dict, name: str, kind: type, required: bool = False):
    if name not in data:
        if required:
            raise _error(name, f"Missing required profile field: {name}.")
        return None
    value = data[name]
    if value is None:
        if required:
            raise _error(name, f"Required profile field must not be null: {name}.")
        return None
    if type(value) is not kind:
        raise _error(name, f"Invalid type for profile field: {name}.")
    if required and kind is str and not value:
        raise _error(name, f"Profile field must not be empty: {name}.")
    return value


def _url(value: str, field: str) -> str:
    try:
        parsed = urlsplit(value)
        port = parsed.port
        valid = (
            parsed.scheme.lower() in ("http", "https")
            and parsed.hostname
            and parsed.username is None
            and parsed.password is None
            and "?" not in value
            and "#" not in value
            and not re.search(r"[\s\x00-\x1f\x7f\\]", value)
            and not re.search(r"%(?![0-9a-fA-F]{2})", value)
            and (port is None or 0 <= port <= 65535)
        )
    except ValueError:
        valid = False
    if not valid:
        raise _error(field, f"Invalid URL for profile field: {field}.")
    return value.rstrip("/")


def _expiration(value: str) -> ExpirationTime:
    try:
        match = _TIMESTAMP.fullmatch(value)
        if match is None:
            raise ValueError
        local, fraction, suffix = match.groups()
        offset = 0
        if suffix != "Z":
            hours, minutes = int(suffix[1:3]), int(suffix[4:])
            if hours > 23 or minutes > 59:
                raise ValueError
            offset = (hours * 60 + minutes) * 60
            if suffix[0] == "-":
                offset = -offset
        whole = ExpirationTime.from_datetime(
            datetime.fromisoformat(local).replace(tzinfo=timezone.utc)
        )
        return ExpirationTime(
            whole.epoch_second - offset, Decimal("0." + (fraction or "0"))
        )
    except ValueError:
        raise _error("expirationTime", "Invalid expirationTime timestamp.") from None


def load_profile(path: str | PathLike[str]) -> Profile:
    try:
        raw = Path(path).read_bytes()
    except OSError as error:
        raise OpenSharingError(
            "FILE_READ", f"Cannot read profile file: {path}."
        ) from error
    try:
        data = json.loads(
            raw.decode("utf-8"),
            object_pairs_hook=_object,
            parse_constant=_invalid_constant,
        )
    except (UnicodeError, ValueError, RecursionError):
        raise OpenSharingError(
            "INVALID_JSON", "Profile file is not valid UTF-8 JSON."
        ) from None
    if not isinstance(data, dict):
        raise OpenSharingError("INVALID_PROFILE", "Profile must be a JSON object.")
    version = _field(data, "shareCredentialsVersion", int, required=True)
    if version != 1:
        message = f"Unsupported profile version: {version}. Supported versions: [1]."
        if version > 1:
            message += " Upgrade the client."
        raise OpenSharingError(
            "UNSUPPORTED_PROFILE_VERSION", message, field="shareCredentialsVersion"
        )
    endpoint = _url(_field(data, "endpoint", str, required=True), "endpoint")
    token = _field(data, "bearerToken", str, required=True)
    expiration = _field(data, "expirationTime", str)
    expiration = _expiration(expiration) if expiration is not None else None
    iceberg = _field(data, "icebergEndpoint", str)
    if iceberg is not None:
        iceberg = _url(iceberg, "icebergEndpoint")
    return Profile(version, endpoint, token, expiration, iceberg)
