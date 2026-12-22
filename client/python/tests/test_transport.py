import socket
import traceback
from unittest.mock import DEFAULT, Mock, PropertyMock, call, patch

import pytest
import requests

from opensharing import ClientOptions, OpenSharingError
from opensharing._internal.profile import Profile
from opensharing._internal.transport import Transport


@pytest.mark.parametrize("token", ["TEST_ONLY_TOKEN\n", "TEST_ONLY_TOKEN\r"])
def test_invalid_auth_header_is_safely_rejected_before_send(token):
    with requests.Session() as session:
        session.send = Mock()
        sleep = Mock()
        transport = Transport(
            Profile(1, "https://provider.example", token),
            ClientOptions(),
            session_factory=lambda: session,
            sleep=sleep,
        )
        with pytest.raises(OpenSharingError) as caught:
            transport.get(["shares"], {}, lambda value: value)
        error = caught.value
        assert error.code == "CLIENT_ERROR"
        assert error.http_status is None
        assert "TEST_ONLY_TOKEN" not in str(error)
        assert error.__suppress_context__
        session.send.assert_not_called()
        sleep.assert_not_called()


def test_header_encoding_error_does_not_leak_header_value():
    with requests.Session() as session:
        header = "Bearer TEST_ONLY_TOKEN\u2603"
        session.send = Mock(
            side_effect=UnicodeEncodeError(
                "latin-1", header, len(header) - 1, len(header), "cannot encode"
            )
        )
        sleep = Mock()
        transport = Transport(
            Profile(1, "https://provider.example", "TEST_ONLY_TOKEN"),
            ClientOptions(),
            session_factory=lambda: session,
            sleep=sleep,
        )
        with pytest.raises(OpenSharingError) as caught:
            transport.get(["shares"], {}, lambda value: value)
        assert caught.value.code == "CLIENT_ERROR"
        assert "TEST_ONLY_TOKEN" not in str(caught.value)
        assert caught.value.__suppress_context__
        assert session.send.call_count == 1
        sleep.assert_not_called()


def test_session_setup_failure_is_safe_and_only_later_call_retries_setup():
    with requests.Session() as session:
        session.send = Mock(
            return_value=Mock(spec=requests.Response, status_code=200, content=b"{}")
        )
        factory = Mock(side_effect=[OSError("TEST_ONLY_TOKEN"), session])
        sleep = Mock()
        transport = Transport(
            Profile(1, "https://provider.example", "TEST_ONLY_TOKEN"),
            ClientOptions(),
            session_factory=factory,
            sleep=sleep,
        )
        with pytest.raises(OpenSharingError) as caught:
            transport.get(["shares"], {}, lambda value: value)
        error = caught.value
        assert (error.code, error.http_status, error.server_error_code) == (
            "CLIENT_ERROR",
            None,
            None,
        )
        assert "TEST_ONLY_TOKEN" not in str(error)
        assert error.__suppress_context__
        assert factory.call_count == 1
        session.send.assert_not_called()
        sleep.assert_not_called()
        assert transport.get(["shares"], {}, lambda value: value) == {}
        assert factory.call_count == 2
        session.send.assert_called_once()
        transport.close()


@pytest.mark.parametrize(
    "error", [TypeError("programming error"), MemoryError("allocation failed")]
)
def test_native_setup_errors_are_not_normalized(error):
    factory, sleep = Mock(side_effect=error), Mock()
    transport = Transport(
        Profile(1, "https://provider.example", "TEST_ONLY_TOKEN"),
        ClientOptions(),
        session_factory=factory,
        sleep=sleep,
    )
    with pytest.raises(type(error)) as caught:
        transport.get(["shares"], {}, lambda value: value)
    assert caught.value is error
    factory.assert_called_once()
    sleep.assert_not_called()


@pytest.mark.parametrize(
    "error",
    [
        requests.ConnectionError("TEST_ONLY_TOKEN"),
        requests.exceptions.ChunkedEncodingError("TEST_ONLY_TOKEN"),
        OSError("TEST_ONLY_TOKEN"),
    ],
)
def test_other_network_io_failure_does_not_retry(error):
    with requests.Session() as session:
        session.send = Mock(side_effect=error)
        sleep = Mock()
        transport = Transport(
            Profile(1, "https://provider.example", "TEST_ONLY_TOKEN"),
            ClientOptions(),
            session_factory=lambda: session,
            sleep=sleep,
        )
        with pytest.raises(OpenSharingError) as caught:
            transport.get(["shares"], {}, lambda value: value)
        assert caught.value.code == "NETWORK_ERROR"
        assert caught.value.http_status is None
        assert caught.value.server_error_code is None
        assert "TEST_ONLY_TOKEN" not in str(caught.value)
        assert session.send.call_count == 1
        sleep.assert_not_called()


@pytest.mark.parametrize(
    "status,attempts,code",
    [
        (200, 1, "NETWORK_ERROR"),
        (403, 1, "SERVER_ERROR"),
        (503, 4, "SERVER_ERROR"),
    ],
)
def test_other_body_io_failure_preserves_status_policy(status, attempts, code):
    with requests.Session() as session:
        responses = []
        for _ in range(attempts):
            result = Mock(spec=requests.Response, status_code=status)
            type(result).content = PropertyMock(
                side_effect=requests.exceptions.ChunkedEncodingError("TEST_ONLY_TOKEN")
            )
            responses.append(result)
        session.send = Mock(side_effect=responses)
        sleep = Mock()
        transport = Transport(
            Profile(1, "https://provider.example", "TEST_ONLY_TOKEN"),
            ClientOptions(),
            session_factory=lambda: session,
            sleep=sleep,
        )
        with pytest.raises(OpenSharingError) as caught:
            transport.get(["shares"], {}, lambda value: value)
        error = caught.value
        assert (error.code, error.http_status, error.server_error_code) == (
            code,
            status,
            None,
        )
        assert "TEST_ONLY_TOKEN" not in str(error)
        assert session.send.call_count == attempts
        assert sleep.call_args_list == [call(1), call(2), call(4)][: attempts - 1]
        for result in responses:
            result.close.assert_called_once_with()


@pytest.mark.parametrize(
    "failure,expected",
    [
        (None, "CLIENT_ERROR"),
        ("invalid", "INVALID_RESPONSE"),
        ("server", "SERVER_ERROR"),
        ("cancel", KeyboardInterrupt),
    ],
)
def test_response_cleanup_failure_preserves_primary_failure(failure, expected):
    with requests.Session() as session:
        status = 403 if failure == "server" else 200
        result = Mock(spec=requests.Response, status_code=status, content=b"{}")
        result.close.side_effect = OSError("TEST_ONLY_TOKEN")
        session.send = Mock(return_value=result)
        sleep = Mock()
        transport = Transport(
            Profile(1, "https://provider.example", "TEST_ONLY_TOKEN"),
            ClientOptions(),
            session_factory=lambda: session,
            sleep=sleep,
        )
        original = (
            KeyboardInterrupt()
            if failure == "cancel"
            else OpenSharingError("INVALID_RESPONSE", "Invalid response.")
        )

        def decode(value):
            if failure in ("invalid", "cancel"):
                raise original
            return value

        with pytest.raises(
            KeyboardInterrupt if failure == "cancel" else OpenSharingError
        ) as caught:
            transport.get(["shares"], {}, decode)
        if failure == "cancel":
            assert caught.value is original
        else:
            assert caught.value.code == expected
            assert "TEST_ONLY_TOKEN" not in str(caught.value)
        assert session.send.call_count == 1
        result.close.assert_called_once_with()
        sleep.assert_not_called()


def test_cleanup_failure_does_not_change_retry_policy():
    with requests.Session() as session:
        failed = Mock(spec=requests.Response, status_code=503, content=b"{}")
        failed.close.side_effect = OSError("TEST_ONLY_TOKEN")
        success = Mock(spec=requests.Response, status_code=200, content=b"{}")
        session.send = Mock(side_effect=[failed, success])
        sleep = Mock()
        transport = Transport(
            Profile(1, "https://provider.example", "TEST_ONLY_TOKEN"),
            ClientOptions(),
            session_factory=lambda: session,
            sleep=sleep,
        )
        assert transport.get(["shares"], {}, lambda value: value) == {}
        assert session.send.call_count == 2
        sleep.assert_called_once_with(1)
        failed.close.assert_called_once_with()
        success.close.assert_called_once_with()


@pytest.mark.parametrize(
    "error",
    [
        TypeError("programming error"),
    ],
)
def test_programming_errors_are_not_network_fallback(error):
    with requests.Session() as session:
        session.send = Mock(side_effect=error)
        transport = Transport(
            Profile(1, "https://provider.example", "TEST_ONLY_TOKEN"),
            ClientOptions(),
            session_factory=lambda: session,
        )
        with pytest.raises(type(error)) as caught:
            transport.get(["shares"], {}, lambda value: value)
        assert caught.value is error
        assert session.send.call_count == 1


def test_failed_close_is_safe_and_cleanup_retries_only_on_explicit_close():
    profile = Profile(1, "https://provider.example/open-sharing", "TEST_ONLY_TOKEN")
    session = requests.Session()
    real_close = session.close
    response = requests.Response()
    response.status_code = 200
    response._content = b"{}"
    response._content_consumed = True
    session.send = Mock(return_value=response)
    session.close = Mock(
        wraps=real_close, side_effect=[OSError("TEST_ONLY_TOKEN"), DEFAULT]
    )
    factory, sleep = Mock(return_value=session), Mock()
    transport = Transport(
        profile, ClientOptions(), session_factory=factory, sleep=sleep
    )
    try:
        assert transport.get(["shares"], {}, lambda value: value) == {}
        with pytest.raises(OpenSharingError) as caught:
            transport.close()
        error = caught.value
        assert error.code == "CLIENT_ERROR"
        assert error.field is None
        assert error.http_status is None
        assert error.server_error_code is None
        assert error.message == str(error)
        assert "TEST_ONLY_TOKEN" not in "".join(
            traceback.format_exception(type(error), error, error.__traceback__)
        )
        assert session.close.call_count == 1
        sleep.assert_not_called()

        transport.close()
        transport.close()
        assert session.close.call_count == 2
        assert session.send.call_count == 1
        factory.assert_called_once_with()
    finally:
        real_close()


def test_unused_transport_close_allocates_nothing():
    factory = Mock(side_effect=AssertionError("HTTP session must remain lazy"))
    transport = Transport(
        Profile(1, "https://provider.example", "TEST_ONLY_TOKEN"),
        ClientOptions(),
        session_factory=factory,
    )
    transport.close()
    transport.close()
    factory.assert_not_called()


def test_refused_connection_does_not_retry():
    with socket.socket() as bound, requests.Session() as session:
        bound.bind(("127.0.0.1", 0))
        profile = Profile(
            1, f"http://127.0.0.1:{bound.getsockname()[1]}", "TEST_ONLY_TOKEN"
        )
        session.send = Mock(wraps=session.send)
        sleep = Mock()
        transport = Transport(
            profile, ClientOptions(), session_factory=lambda: session, sleep=sleep
        )
        try:
            with pytest.raises(OpenSharingError) as caught:
                transport.get(["shares"], {}, lambda value: value)
            error = caught.value
            assert error.code == "NETWORK_ERROR"
            assert "connection refused" in str(error)
            assert error.http_status is None
            assert error.server_error_code is None
            assert error.__suppress_context__
            assert "TEST_ONLY_TOKEN" not in str(error)
            assert session.send.call_count == 1
            sleep.assert_not_called()
        finally:
            transport.close()


def test_keyboard_interrupt_before_headers_is_preserved():
    profile = Profile(1, "https://provider.example/open-sharing", "TEST_ONLY_TOKEN")
    interruption = KeyboardInterrupt()
    with requests.Session() as session:
        session.send = Mock(side_effect=interruption)
        sleep = Mock()
        transport = Transport(
            profile, ClientOptions(), session_factory=lambda: session, sleep=sleep
        )
        try:
            with pytest.raises(KeyboardInterrupt) as caught:
                transport.get(["shares"], {}, lambda value: value)
            assert caught.value is interruption
            assert session.send.call_count == 1
            sleep.assert_not_called()
        finally:
            transport.close()


@pytest.mark.parametrize("status", [200, 503])
def test_keyboard_interrupt_during_body_read_closes_response(status):
    profile = Profile(1, "https://provider.example/open-sharing", "TEST_ONLY_TOKEN")
    interruption = KeyboardInterrupt()
    with requests.Session() as session:
        response = requests.Response()
        response.status_code = status
        response.raw = Mock()
        response.raw.stream.side_effect = interruption
        response.close = Mock(wraps=response.close)
        session.send = Mock(return_value=response)
        sleep = Mock()
        transport = Transport(
            profile, ClientOptions(), session_factory=lambda: session, sleep=sleep
        )
        try:
            with pytest.raises(KeyboardInterrupt) as caught:
                transport.get(["shares"], {}, lambda value: value)
            assert caught.value is interruption
            assert session.send.call_count == 1
            sleep.assert_not_called()
            response.close.assert_called_once()
            response.raw.close.assert_called_once()
        finally:
            transport.close()


def test_keyboard_interrupt_during_backoff_stops_after_response_cleanup():
    profile = Profile(1, "https://provider.example/open-sharing", "TEST_ONLY_TOKEN")
    interruption = KeyboardInterrupt()
    with requests.Session() as session:
        response = requests.Response()
        response.status_code = 503
        response._content = b"{}"
        response._content_consumed = True
        response.close = Mock(wraps=response.close)
        session.send = Mock(return_value=response)

        def interrupt(seconds):
            assert seconds == 1
            response.close.assert_called_once()
            raise interruption

        sleep = Mock(side_effect=interrupt)
        transport = Transport(
            profile, ClientOptions(), session_factory=lambda: session, sleep=sleep
        )
        try:
            with pytest.raises(KeyboardInterrupt) as caught:
                transport.get(["shares"], {}, lambda value: value)
            assert caught.value is interruption
            assert session.send.call_count == 1
            sleep.assert_called_once_with(1)
        finally:
            transport.close()


def test_read_timeout_remains_retryable():
    profile = Profile(1, "https://provider.example/open-sharing", "TEST_ONLY_TOKEN")
    with requests.Session() as session:
        session.send = Mock(
            side_effect=requests.exceptions.ReadTimeout("TEST_ONLY_TOKEN")
        )
        sleep = Mock()
        transport = Transport(
            profile, ClientOptions(), session_factory=lambda: session, sleep=sleep
        )
        try:
            with pytest.raises(OpenSharingError) as caught:
                transport.get(["shares"], {}, lambda value: value)
            assert caught.value.code == "NETWORK_ERROR"
            assert "read timed out" in str(caught.value)
            assert "TEST_ONLY_TOKEN" not in str(caught.value)
            assert session.send.call_count == 4
            assert sleep.call_args_list == [call(1), call(2), call(4)]
        finally:
            transport.close()


def test_dns_failure_exhausts_retries_without_leaking_native_error():
    profile = Profile(1, "http://dns-test.invalid/open-sharing", "TEST_ONLY_TOKEN")
    with requests.Session() as session:
        session.trust_env = False
        sleep = Mock()
        session.send = Mock(wraps=session.send)
        transport = Transport(
            profile, ClientOptions(), session_factory=lambda: session, sleep=sleep
        )
        try:
            with patch(
                "socket.getaddrinfo",
                side_effect=socket.gaierror(socket.EAI_AGAIN, "TEST_ONLY_TOKEN"),
            ) as resolve:
                with pytest.raises(OpenSharingError) as caught:
                    transport.get(
                        ["shares"], {"pageToken": "a+b /?&="}, lambda value: value
                    )
            error = caught.value
            assert error.code == "NETWORK_ERROR"
            assert str(error) == "OpenSharing DNS resolution failed."
            assert error.http_status is None
            assert error.server_error_code is None
            assert error.__suppress_context__
            assert resolve.call_count == session.send.call_count == 4
            assert sleep.call_args_list == [call(1), call(2), call(4)]
            urls = [entry.args[0].url for entry in session.send.call_args_list]
            assert len(set(urls)) == 1
        finally:
            transport.close()


def test_dns_retry_stops_when_request_succeeds():
    profile = Profile(1, "https://dns-test.invalid/open-sharing", "TEST_ONLY_TOKEN")
    with requests.Session() as session:
        response = requests.Response()
        response.status_code = 200
        response._content = b'{"items": []}'
        response._content_consumed = True
        response.close = Mock(wraps=response.close)
        session.send = Mock(
            side_effect=[
                requests.ConnectionError(
                    socket.gaierror(socket.EAI_AGAIN, "TEST_ONLY_TOKEN")
                ),
                response,
            ]
        )
        sleep = Mock()
        transport = Transport(
            profile, ClientOptions(), session_factory=lambda: session, sleep=sleep
        )
        try:
            assert transport.get(["shares"], {}, lambda value: value) == {"items": []}
            assert session.send.call_count == 2
            assert sleep.call_args_list == [call(1)]
            response.close.assert_called_once()
        finally:
            transport.close()
