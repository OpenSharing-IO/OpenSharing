from dataclasses import FrozenInstanceError

import pytest

from opensharing import ClientOptions, OpenSharingError


@pytest.mark.parametrize(
    ("kwargs", "expected"),
    [
        ({}, (10, 120)),
        ({"connect_timeout_seconds": 5}, (5, 120)),
        ({"read_timeout_seconds": 30}, (10, 30)),
        ({"connect_timeout_seconds": 1, "read_timeout_seconds": 2147483}, (1, 2147483)),
        ({"connect_timeout_seconds": 2147483, "read_timeout_seconds": 1}, (2147483, 1)),
    ],
)
def test_timeout_defaults_and_bounds(kwargs, expected):
    options = ClientOptions(**kwargs)
    assert (options.connect_timeout_seconds, options.read_timeout_seconds) == expected


@pytest.mark.parametrize("value", [0, -1, 2147484, 1.5, True, "5", None])
@pytest.mark.parametrize(
    ("argument", "field"),
    [
        ("connect_timeout_seconds", "connectTimeoutSeconds"),
        ("read_timeout_seconds", "readTimeoutSeconds"),
    ],
)
def test_invalid_timeout_has_canonical_error(argument, field, value):
    with pytest.raises(OpenSharingError) as caught:
        ClientOptions(**{argument: value})

    error = caught.value
    assert error.code == "INVALID_ARGUMENT"
    assert error.field == field
    assert error.message == f"{field} must be an integer between 1 and 2147483."
    assert str(error) == error.message
    assert error.http_status is None
    assert error.server_error_code is None


def test_connect_timeout_is_validated_first():
    with pytest.raises(OpenSharingError) as caught:
        ClientOptions(connect_timeout_seconds=0, read_timeout_seconds=0)
    assert caught.value.field == "connectTimeoutSeconds"


def test_options_are_immutable_and_independent():
    first = ClientOptions(connect_timeout_seconds=5)
    second = ClientOptions(read_timeout_seconds=30)
    with pytest.raises(FrozenInstanceError):
        first.connect_timeout_seconds = 15
    assert (first.connect_timeout_seconds, first.read_timeout_seconds) == (5, 120)
    assert (second.connect_timeout_seconds, second.read_timeout_seconds) == (10, 30)
