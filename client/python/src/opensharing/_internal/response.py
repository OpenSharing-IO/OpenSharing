from ..errors import OpenSharingError


def invalid_response() -> OpenSharingError:
    return OpenSharingError(
        "INVALID_RESPONSE", "Invalid OpenSharing response.", http_status=200
    )


def optional_string(data: dict, field: str) -> str | None:
    value = data.get(field)
    if value is not None and not isinstance(value, str):
        raise invalid_response()
    return value


def required_string(data: dict, field: str) -> str:
    value = optional_string(data, field)
    if value is None:
        raise invalid_response()
    return value
