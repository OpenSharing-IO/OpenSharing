import errno
import json
import os
import traceback
from datetime import datetime, timezone
from decimal import Decimal, localcontext

import pytest

from opensharing import OpenSharingError
from opensharing._internal.expiration import ExpirationTime
from opensharing._internal.profile_loader import load_profile


@pytest.fixture
def profile_file(tmp_path):
    path = tmp_path / "recipient.share"

    def write(**changes):
        profile = dict(
            shareCredentialsVersion=1,
            endpoint="https://provider.example/open-sharing",
            bearerToken="TEST_ONLY_TOKEN",
        )
        profile.update(changes)
        path.write_text(json.dumps(profile), encoding="utf-8")
        return path

    return write


def test_basic_normalization_and_optional_fields(profile_file):
    profile = load_profile(
        profile_file(
            endpoint="https://provider.example/Open//Sharing%2F///",
            icebergEndpoint="https://provider.example/Open//Sharing%2F/iceberg///",
            expirationTime="2026-12-31T14:00:00.123456+02:00",
            futureField={"anything": True},
        )
    )
    assert profile.endpoint == "https://provider.example/Open//Sharing%2F"
    assert profile.iceberg_endpoint == profile.endpoint + "/iceberg"
    assert profile.expiration_time == ExpirationTime.from_datetime(
        datetime(2026, 12, 31, 12, 0, 0, 123456, timezone.utc)
    )
    assert profile.bearer_token == "TEST_ONLY_TOKEN"
    assert "TEST_ONLY_TOKEN" not in repr(profile)


@pytest.mark.parametrize(
    "value",
    [
        "http://localhost:8080/open-sharing",
        "https://provider.example/",
        "https://provider.example/open-sharing///",
    ],
)
def test_valid_endpoints(profile_file, value):
    assert load_profile(profile_file(endpoint=value)).endpoint == value.rstrip("/")


@pytest.mark.parametrize(
    "value",
    [
        "relative/path",
        "https:///missing",
        "ftp://example.com",
        "https://example.com?",
        "https://example.com#",
        "https://user:TEST_ONLY_TOKEN@example.com",
        "https://example.com?q=TEST_ONLY_TOKEN",
        "https://example.com:99999",
        "https://example.com/%zz",
    ],
)
@pytest.mark.parametrize("field", ["endpoint", "icebergEndpoint"])
def test_invalid_urls_are_safe(profile_file, value, field):
    assert_error(
        profile_file(**{field: value}),
        "INVALID_PROFILE",
        field,
        f"Invalid URL for profile field: {field}.",
    )


@pytest.mark.parametrize(
    "value, expected",
    [
        ("2026-12-31T12:00:00Z", datetime(2026, 12, 31, 12, tzinfo=timezone.utc)),
        (
            "2026-12-31T12:00:00.1Z",
            datetime(2026, 12, 31, 12, microsecond=100000, tzinfo=timezone.utc),
        ),
        (
            "2026-12-31T12:00:00.123456Z",
            datetime(2026, 12, 31, 12, microsecond=123456, tzinfo=timezone.utc),
        ),
        ("2000-01-01T00:00:00Z", datetime(2000, 1, 1, tzinfo=timezone.utc)),
    ],
)
def test_expiration_is_parsed_without_checking_current_time(
    profile_file, value, expected
):
    assert load_profile(profile_file(expirationTime=value)).expiration_time == (
        ExpirationTime.from_datetime(expected)
    )


@pytest.mark.parametrize("precision", [7, 9, 12, 512])
def test_unlimited_fraction_and_offset_equivalence(profile_file, precision):
    digits = ("123456789" * ((precision + 8) // 9))[:precision]
    second = ExpirationTime.from_datetime(
        datetime(2026, 12, 31, 12, tzinfo=timezone.utc)
    ).epoch_second
    expected = ExpirationTime(second, Decimal("0." + digits))
    with localcontext() as context:
        context.prec = 2
        for value in [
            f"2026-12-31T12:00:00.{digits}Z",
            f"2026-12-31T14:00:00.{digits}+02:00",
        ]:
            assert (
                load_profile(profile_file(expirationTime=value)).expiration_time
                == expected
            )


@pytest.mark.parametrize(
    "value, second",
    [
        ("0001-01-01T00:00:00+23:59", -62135683140),
        ("9999-12-31T23:59:59-23:59", 253402387139),
    ],
)
def test_normalizes_offsets_without_calendar_overflow(profile_file, value, second):
    assert load_profile(
        profile_file(expirationTime=value)
    ).expiration_time == ExpirationTime(second)


@pytest.mark.parametrize(
    "value",
    [
        "invalid",
        "2026-12-31T12:00:00",
        "2026-02-30T12:00:00Z",
        "2026-12-31T12:00:00+0200",
        "2026-12-31T12:00Z",
        "2026-12-31",
        "2026-12-31T12:00:00.Z",
        "2026-12-31t12:00:00z",
        "2026-12-31T24:00:00Z",
        "2026-12-31T12:00:00+24:00",
        "2026-12-31T12:00:00+01:60",
    ],
)
def test_invalid_expiration(profile_file, value):
    assert_error(
        profile_file(expirationTime=value),
        "INVALID_PROFILE",
        "expirationTime",
        "Invalid expirationTime timestamp.",
    )


@pytest.mark.parametrize(
    "field", ["shareCredentialsVersion", "endpoint", "bearerToken"]
)
def test_required_fields(profile_file, field):
    path = profile_file()
    data = json.loads(path.read_text())
    del data[field]
    path.write_text(json.dumps(data))
    assert_error(
        path, "INVALID_PROFILE", field, f"Missing required profile field: {field}."
    )
    assert_error(
        profile_file(**{field: None}),
        "INVALID_PROFILE",
        field,
        f"Required profile field must not be null: {field}.",
    )


@pytest.mark.parametrize(
    "field,values",
    [
        ("shareCredentialsVersion", ["1", True, 1.0]),
        ("endpoint", [123, False, []]),
        ("bearerToken", [123, False, {}]),
        ("expirationTime", [123, False, []]),
        ("icebergEndpoint", [123, False, {}]),
    ],
)
def test_wrong_types(profile_file, field, values):
    for value in values:
        assert_error(
            profile_file(**{field: value}),
            "INVALID_PROFILE",
            field,
            f"Invalid type for profile field: {field}.",
        )


@pytest.mark.parametrize("version", [0, -1, 2, 99, 99999999999999999999999])
def test_unsupported_version(profile_file, version):
    message = f"Unsupported profile version: {version}. Supported versions: [1]."
    if version > 1:
        message += " Upgrade the client."
    assert_error(
        profile_file(shareCredentialsVersion=version),
        "UNSUPPORTED_PROFILE_VERSION",
        "shareCredentialsVersion",
        message,
    )


def test_null_optional_fields_and_exact_token(profile_file):
    profile = load_profile(
        profile_file(
            expirationTime=None, icebergEndpoint=None, bearerToken=" TEST_ONLY_TOKEN "
        )
    )
    assert profile.expiration_time is None
    assert profile.iceberg_endpoint is None
    assert profile.bearer_token == " TEST_ONLY_TOKEN "


@pytest.mark.parametrize("field", ["endpoint", "bearerToken"])
def test_empty_required_strings(profile_file, field):
    assert_error(
        profile_file(**{field: ""}),
        "INVALID_PROFILE",
        field,
        f"Profile field must not be empty: {field}.",
    )


@pytest.mark.parametrize(
    "value",
    [
        "https://PROVIDER.example/open-sharing/iceberg",
        "https://provider.example:443/open-sharing/iceberg",
        "https://provider.example/open%2fsharing/iceberg",
        "https://other.example/catalog///",
    ],
)
def test_retains_independent_iceberg_endpoint(profile_file, value):
    profile = load_profile(profile_file(icebergEndpoint=value))
    assert profile.endpoint == "https://provider.example/open-sharing"
    assert profile.iceberg_endpoint == value.rstrip("/")


def test_validation_order(profile_file):
    assert_error(
        profile_file(shareCredentialsVersion=2, endpoint="invalid"),
        "UNSUPPORTED_PROFILE_VERSION",
        "shareCredentialsVersion",
        "Unsupported profile version: 2. Supported versions: [1]. Upgrade the client.",
    )


@pytest.mark.parametrize(
    "raw,code,message",
    [
        (b"\xff", "INVALID_JSON", "Profile file is not valid UTF-8 JSON."),
        (
            b'{"bearerToken":"TEST_ONLY_TOKEN",',
            "INVALID_JSON",
            "Profile file is not valid UTF-8 JSON.",
        ),
        (
            b'{"x":1,"x":1}',
            "INVALID_JSON",
            "Profile file contains duplicate JSON keys.",
        ),
        (
            b'{"future":{"name":1,"na\\u006de":2}}',
            "INVALID_JSON",
            "Profile file contains duplicate JSON keys.",
        ),
        (b"{} {}", "INVALID_JSON", "Profile file is not valid UTF-8 JSON."),
        (b'{"x":NaN}', "INVALID_JSON", "Profile file is not valid UTF-8 JSON."),
        (b"[]", "INVALID_PROFILE", "Profile must be a JSON object."),
        (b"null", "INVALID_PROFILE", "Profile must be a JSON object."),
    ],
)
def test_json_boundary_releases_file(tmp_path, raw, code, message):
    path = tmp_path / "profile.share"
    path.write_bytes(raw)
    assert_error(path, code, None, message)
    path.unlink()


def test_missing_file_retains_cause(tmp_path):
    path = tmp_path / "missing.share"
    error = assert_error(path, "FILE_READ", None, f"Cannot read profile file: {path}.")
    assert isinstance(error.__cause__, FileNotFoundError)
    assert error.__cause__.errno == errno.ENOENT
    assert error.__cause__.filename == str(path)


@pytest.mark.skipif(os.name != "posix", reason="Requires POSIX permissions")
def test_permission_denied_retains_cause(profile_file):
    path = profile_file()
    permissions = path.stat().st_mode
    try:
        path.chmod(0)
        if os.access(path, os.R_OK):
            pytest.skip("Requires enforced file permissions")
        error = assert_error(
            path, "FILE_READ", None, f"Cannot read profile file: {path}."
        )
        assert isinstance(error.__cause__, PermissionError)
        assert error.__cause__.errno == errno.EACCES
        assert error.__cause__.filename == str(path)
    finally:
        path.chmod(permissions)


def assert_error(path, code, field, message):
    with pytest.raises(OpenSharingError) as caught:
        load_profile(path)
    error = caught.value
    assert (error.code, error.field, str(error)) == (code, field, message)
    assert error.http_status is None
    assert error.server_error_code is None
    if code == "FILE_READ":
        assert isinstance(error.__cause__, OSError)
    else:
        assert error.__cause__ is None
    assert "TEST_ONLY_TOKEN" not in "".join(
        traceback.format_exception(type(error), error, error.__traceback__)
    )
    return error
