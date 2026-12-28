import pytest

from opensharing import ClientOptions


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


@pytest.mark.parametrize(
    "value,error",
    [
        (0, ValueError),
        (-1, ValueError),
        (2147484, ValueError),
        (1.5, TypeError),
        (True, TypeError),
        ("5", TypeError),
        (None, TypeError),
    ],
)
@pytest.mark.parametrize("argument", ["connect_timeout_seconds", "read_timeout_seconds"])
def test_invalid_timeout_uses_native_error(argument, value, error):
    with pytest.raises(error, match=argument):
        ClientOptions(**{argument: value})


def test_connect_timeout_is_validated_first():
    with pytest.raises(ValueError, match="connect_timeout_seconds"):
        ClientOptions(connect_timeout_seconds=0, read_timeout_seconds=0)
