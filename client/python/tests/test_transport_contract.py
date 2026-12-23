import json
from datetime import datetime, timedelta, timezone
from decimal import Decimal
from unittest.mock import Mock, PropertyMock, call

import pytest
import requests

from opensharing import ClientOptions, OpenSharingError
from opensharing._internal.expiration import ExpirationTime
from opensharing._internal.profile import Profile
from opensharing._internal.transport import Transport


def response(status, body):
    return Mock(spec=requests.Response, status_code=status, content=body)


@pytest.mark.parametrize(
    "failure,attempts",
    [
        (requests.ConnectTimeout("TEST_ONLY_TOKEN"), 4),
        (requests.exceptions.SSLError("TEST_ONLY_TOKEN"), 1),
    ],
)
def test_connection_timeout_retries_and_certificate_failure_does_not(failure, attempts):
    with requests.Session() as session:
        session.send = Mock(side_effect=failure)
        sleep = Mock()
        transport = Transport(
            Profile(1, "https://provider.example", "TEST_ONLY_TOKEN"),
            ClientOptions(),
            session_factory=lambda: session,
            sleep=sleep,
        )
        with pytest.raises(OpenSharingError) as caught:
            transport.get(["shares"], {}, lambda data: data)
        assert caught.value.code == "NETWORK_ERROR"
        assert caught.value.http_status is None
        assert "TEST_ONLY_TOKEN" not in str(caught.value)
        assert session.send.call_count == attempts
        assert sleep.call_args_list == [call(1), call(2), call(4)][: attempts - 1]


@pytest.mark.parametrize("status", [200, 403, 429, 503])
@pytest.mark.parametrize(
    "failure",
    [
        requests.ReadTimeout("TEST_ONLY_TOKEN"),
        requests.ConnectionError(ConnectionResetError("TEST_ONLY_TOKEN")),
    ],
)
def test_incomplete_response_retains_status_and_retries_whole_page(status, failure):
    with requests.Session() as session:
        failed = response(status, b"")
        type(failed).content = PropertyMock(side_effect=failure)
        success = response(200, b'{"items": [{"name": "complete"}]}')
        session.send = Mock(side_effect=[failed, success])
        sleep = Mock()
        transport = Transport(
            Profile(1, "https://provider.example", "TEST_ONLY_TOKEN"),
            ClientOptions(),
            session_factory=lambda: session,
            sleep=sleep,
        )
        decode = Mock(side_effect=lambda data: data)
        if status == 403:
            with pytest.raises(OpenSharingError) as caught:
                transport.get(["shares"], {}, decode)
            assert (
                caught.value.code,
                caught.value.http_status,
                caught.value.server_error_code,
            ) == ("SERVER_ERROR", 403, None)
            decode.assert_not_called()
            sleep.assert_not_called()
            assert session.send.call_count == 1
        else:
            assert transport.get(["shares"], {}, decode) == {
                "items": [{"name": "complete"}]
            }
            decode.assert_called_once_with({"items": [{"name": "complete"}]})
            sleep.assert_called_once_with(1)
            assert session.send.call_count == 2
        failed.close.assert_called_once_with()


@pytest.mark.parametrize("status", [400, 401, 403, 404, 429, 500, 501, 503, 599])
def test_status_controls_retries_and_retains_final_error(status):
    attempts = 4 if status == 429 or 500 <= status <= 599 else 1
    results = [
        response(
            status,
            json.dumps(
                {
                    "errorCode": "NEW_PROVIDER_ERROR",
                    "message": f"failure {i}",
                    "future": None,
                }
            ).encode(),
        )
        for i in range(attempts)
    ]
    with requests.Session() as session:
        session.send = Mock(side_effect=results)
        sleep = Mock()
        transport = Transport(
            Profile(1, "https://provider.example", "TEST_ONLY_TOKEN"),
            ClientOptions(connect_timeout_seconds=7, read_timeout_seconds=9),
            session_factory=lambda: session,
            sleep=sleep,
        )
        with pytest.raises(OpenSharingError) as caught:
            transport.get(["shares"], {"pageToken": "a+b /?&="}, lambda data: data)
        error = caught.value
        assert (
            error.code,
            error.http_status,
            error.server_error_code,
            error.message,
        ) == ("SERVER_ERROR", status, "NEW_PROVIDER_ERROR", f"failure {attempts - 1}")
        assert session.send.call_count == attempts
        assert sleep.call_args_list == [call(1), call(2), call(4)][: attempts - 1]
        assert len({entry.args[0].url for entry in session.send.call_args_list}) == 1
        for entry in session.send.call_args_list:
            assert entry.kwargs == {"stream": True, "timeout": (7, 9)}
        for adapter in session.adapters.values():
            assert adapter.max_retries.total == 0
        for result in results:
            result.close.assert_called_once_with()


@pytest.mark.parametrize(
    "body",
    [
        b"<html>bad</html>",
        b"[]",
        b"null",
        b"{}",
        b'{"errorCode":null,"message":"bad"}',
        b'{"errorCode":123,"message":"bad"}',
        b'{"errorCode":"BAD"}',
        b'{"errorCode":"BAD","message":false}',
    ],
)
@pytest.mark.parametrize("status", [403, 503])
def test_unreadable_error_body_keeps_status_policy(body, status):
    with requests.Session() as session:
        session.send = Mock(side_effect=[response(status, body) for _ in range(4)])
        sleep = Mock()
        transport = Transport(
            Profile(1, "https://provider.example", "TEST_ONLY_TOKEN"),
            ClientOptions(),
            session_factory=lambda: session,
            sleep=sleep,
        )
        with pytest.raises(OpenSharingError) as caught:
            transport.get(["shares"], {}, lambda data: data)
        assert (
            caught.value.code,
            caught.value.http_status,
            caught.value.server_error_code,
            str(caught.value),
        ) == (
            "SERVER_ERROR",
            status,
            None,
            f"OpenSharing request failed with HTTP status {status}.",
        )
        assert session.send.call_count == (4 if status == 503 else 1)


@pytest.mark.parametrize("phase", ["before_setup", "during_setup", "backoff"])
def test_expiration_prevents_next_dispatch(phase):
    expiry = datetime(2030, 1, 1, tzinfo=timezone.utc)
    now = [expiry if phase == "before_setup" else expiry - timedelta(seconds=1)]
    with requests.Session() as session:
        session.send = Mock(return_value=response(503, b"{}"))

        def create():
            if phase == "during_setup":
                now[0] = expiry
            return session

        factory = Mock(side_effect=create)
        sleep = Mock(side_effect=lambda seconds: now.__setitem__(0, expiry))
        transport = Transport(
            Profile(
                1,
                "https://provider.example",
                "TEST_ONLY_TOKEN",
                ExpirationTime.from_datetime(expiry),
            ),
            ClientOptions(),
            session_factory=factory,
            clock=lambda: now[0],
            sleep=sleep,
        )
        with pytest.raises(OpenSharingError) as caught:
            transport.get(["shares"], {}, lambda data: data)
        assert (caught.value.code, caught.value.field) == (
            "PROFILE_TOKEN_EXPIRED",
            "expirationTime",
        )
        assert factory.call_count == (0 if phase == "before_setup" else 1)
        assert session.send.call_count == (1 if phase == "backoff" else 0)
        assert sleep.call_count == (1 if phase == "backoff" else 0)
        transport.close()


def test_exact_fraction_controls_dispatch():
    boundary = datetime(2030, 1, 1, microsecond=123456, tzinfo=timezone.utc)
    now = [boundary]
    expiration = ExpirationTime(
        ExpirationTime.from_datetime(boundary).epoch_second,
        Decimal("0.123456000000000001"),
    )
    with requests.Session() as session:
        session.send = Mock(return_value=response(200, b"{}"))
        transport = Transport(
            Profile(1, "https://provider.example", "TEST_ONLY_TOKEN", expiration),
            ClientOptions(),
            session_factory=lambda: session,
            clock=lambda: now[0],
        )
        assert transport.get(["shares"], {}, lambda data: data) == {}
        session.send.assert_called_once()
        now[0] += timedelta(microseconds=1)
        with pytest.raises(OpenSharingError) as caught:
            transport.get(["shares"], {}, lambda data: data)
        assert caught.value.code == "PROFILE_TOKEN_EXPIRED"
        session.send.assert_called_once()
        transport.close()


def test_elapsed_time_does_not_add_retry_deadline():
    now = [datetime(2030, 1, 1, tzinfo=timezone.utc)]
    with requests.Session() as session:

        def send(*args, **kwargs):
            if session.send.call_count == 1:
                now[0] += timedelta(minutes=10)
                raise requests.ConnectionError(ConnectionResetError("reset"))
            return response(200, b"{}")

        session.send = Mock(side_effect=send)
        sleep = Mock()
        transport = Transport(
            Profile(1, "https://provider.example", "TEST_ONLY_TOKEN"),
            ClientOptions(),
            session_factory=lambda: session,
            clock=lambda: now[0],
            sleep=sleep,
        )
        assert transport.get(["shares"], {}, lambda data: data) == {}
        assert session.send.call_count == 2
        sleep.assert_called_once_with(1)
