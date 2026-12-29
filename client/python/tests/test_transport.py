import json
import socket
from datetime import datetime, timedelta, timezone
from http.client import RemoteDisconnected
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from queue import Queue
from threading import Thread
from unittest.mock import Mock, PropertyMock, call, patch
from urllib.parse import parse_qs, urlsplit

import pytest
import requests
from urllib3.exceptions import ProtocolError

from opensharing import ClientOptions, OpenSharingError
from opensharing._internal.profile import Profile
from opensharing._internal.transport import Transport


def http_response(status, body):
    return Mock(spec=requests.Response, status_code=status, content=body)


@pytest.mark.parametrize("phase", ["retry", "expired_before", "expired_during"])
@pytest.mark.parametrize("method", ["GET", "POST"])
def test_authentication_runs_per_attempt_between_expiration_checks(phase, method):
    expiry = datetime(2030, 1, 1, tzinfo=timezone.utc)
    now = [expiry if phase == "expired_before" else expiry - timedelta(seconds=1)]
    with requests.Session() as session:

        def authorize(request):
            if phase == "expired_during":
                now[0] = expiry
            request.headers["Authorization"] = (
                f"Bearer TEST_ONLY_TOKEN_{auth.call_count}"
            )
            return request

        auth = Mock(spec=requests.auth.AuthBase, side_effect=authorize)
        session.send = Mock(
            side_effect=[http_response(503, b"{}"), http_response(200, b"{}")]
        )
        sleep = Mock()
        transport = Transport(
            Profile(1, "https://provider.example", "TEST_ONLY_TOKEN", expiry),
            ClientOptions(),
            auth=auth,
            session_factory=lambda: session,
            clock=lambda: now[0],
            sleep=sleep,
        )
        auth.assert_not_called()

        def send():
            return (
                transport.post(["credentials"], lambda data: data)
                if method == "POST"
                else transport.get(["shares"], {}, lambda data: data)
            )

        if phase == "retry":
            assert send() == {}
            assert auth.call_count == 2
            assert [
                entry.args[0].headers["Authorization"]
                for entry in session.send.call_args_list
            ] == ["Bearer TEST_ONLY_TOKEN_1", "Bearer TEST_ONLY_TOKEN_2"]
            sleep.assert_called_once_with(1)
        else:
            with pytest.raises(OpenSharingError) as caught:
                send()
            assert caught.value.code == "PROFILE_TOKEN_EXPIRED"
            assert auth.call_count == (0 if phase == "expired_before" else 1)
            session.send.assert_not_called()
            sleep.assert_not_called()


def test_retries_when_reused_connection_closes_without_a_response():
    received = Queue()

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def do_GET(self):
            received.put((self.client_address, self.path))
            if received.qsize() == 2:
                self.close_connection = True
                return
            self.send_response(200)
            self.send_header("Content-Length", "2")
            self.end_headers()
            self.wfile.write(b"{}")

        def log_message(self, *args):
            pass

    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        thread = Thread(
            target=server.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True
        )
        thread.start()
        try:
            with requests.Session() as session:
                session.trust_env = False
                sleep = Mock()
                transport = Transport(
                    Profile(
                        1, f"http://127.0.0.1:{server.server_port}", "TEST_ONLY_TOKEN"
                    ),
                    ClientOptions(connect_timeout_seconds=1, read_timeout_seconds=1),
                    session_factory=lambda: session,
                    sleep=sleep,
                )
                try:
                    for _ in range(2):
                        assert (
                            transport.get(
                                ["shares"], {"pageToken": "a+b /?&="}, lambda data: data
                            )
                            == {}
                        )
                finally:
                    transport.close()
            assert received.qsize() == 3
            requests_received = [received.get_nowait() for _ in range(3)]
            assert len({path for _, path in requests_received}) == 1
            assert requests_received[0][0] == requests_received[1][0]
            assert requests_received[1][0] != requests_received[2][0]
            sleep.assert_called_once_with(1)
        finally:
            server.shutdown()
            thread.join(timeout=5)


@pytest.mark.parametrize(
    "failure",
    [
        ConnectionResetError("TEST_ONLY_TOKEN"),
        BrokenPipeError("TEST_ONLY_TOKEN"),
        RemoteDisconnected("TEST_ONLY_TOKEN"),
    ],
)
@pytest.mark.parametrize("recover", [False, True])
def test_connection_loss_retries_same_request_and_retains_safe_final_error(
    failure, recover
):
    with requests.Session() as session:
        error = requests.ConnectionError(ProtocolError("Connection aborted.", failure))
        session.send = Mock(
            side_effect=[error, http_response(200, b"{}")] if recover else error
        )
        sleep = Mock()
        transport = Transport(
            Profile(1, "https://provider.example", "TEST_ONLY_TOKEN"),
            ClientOptions(),
            session_factory=lambda: session,
            sleep=sleep,
        )
        if recover:
            assert (
                transport.get(["shares"], {"pageToken": "a+b /?&="}, lambda data: data)
                == {}
            )
        else:
            with pytest.raises(OpenSharingError) as caught:
                transport.get(["shares"], {"pageToken": "a+b /?&="}, lambda data: data)
            assert (
                caught.value.code,
                caught.value.http_status,
                caught.value.server_error_code,
            ) == ("NETWORK_ERROR", None, None)
            assert caught.value.__cause__ is None
            assert caught.value.__suppress_context__
            assert "TEST_ONLY_TOKEN" not in str(caught.value)
        assert session.send.call_count == (2 if recover else 4)
        assert sleep.call_args_list == (
            [call(1)] if recover else [call(1), call(2), call(4)]
        )
        assert len({entry.args[0].url for entry in session.send.call_args_list}) == 1


@pytest.mark.parametrize(
    "requests_bundle,curl_bundle,bypass,expected_verify",
    [
        (None, None, False, True),
        ("requests.pem", None, False, "requests.pem"),
        (None, "curl.pem", False, "curl.pem"),
        ("requests.pem", "curl.pem", False, "requests.pem"),
        ("requests.pem", None, True, "requests.pem"),
    ],
)
def test_standard_network_settings_reach_adapter(
    monkeypatch, requests_bundle, curl_bundle, bypass, expected_verify
):
    for name in (
        "http_proxy", "https_proxy", "all_proxy", "no_proxy",
        "HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "NO_PROXY",
        "REQUESTS_CA_BUNDLE", "CURL_CA_BUNDLE",
    ):
        monkeypatch.delenv(name, raising=False)
    monkeypatch.setenv("HTTPS_PROXY", "http://proxy.example:8080")
    if bypass:
        monkeypatch.setenv("NO_PROXY", "provider.example")
    if requests_bundle:
        monkeypatch.setenv("REQUESTS_CA_BUNDLE", requests_bundle)
    if curl_bundle:
        monkeypatch.setenv("CURL_CA_BUNDLE", curl_bundle)
    response = requests.Response()
    response.status_code = 200
    response._content = b"{}"
    with requests.Session() as session:
        transport = Transport(
            Profile(1, "https://provider.example", "TEST_ONLY_TOKEN"),
            ClientOptions(connect_timeout_seconds=7, read_timeout_seconds=9),
            session_factory=lambda: session,
        )
        with patch.object(
            session.get_adapter("https://"), "send", return_value=response
        ) as send:
            assert transport.get(["shares"], {}, lambda data: data) == {}
        send.assert_called_once()
        settings = send.call_args.kwargs
        assert settings["verify"] == expected_verify
        assert settings["proxies"].get("https") == (
            None if bypass else "http://proxy.example:8080"
        )
        assert settings["timeout"] == (7, 9)
        assert settings["stream"] is True


@pytest.mark.parametrize(
    "status,same_origin",
    [(301, False), (302, False), (303, False), (307, False), (308, False), (302, True)],
)
def test_redirects_are_not_followed(status, same_origin):
    received, redirected = Queue(), Queue()

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            if self.path == "/shares":
                received.put(self.headers.get("Authorization"))
                self.send_response(status)
                self.send_header("Location", location)
            else:
                redirected.put(self.headers.get("Authorization"))
                self.send_response(200)
            self.send_header("Content-Length", "0")
            self.end_headers()

        def log_message(self, *args):
            pass

    with (
        ThreadingHTTPServer(("127.0.0.1", 0), Handler) as origin,
        ThreadingHTTPServer(("127.0.0.1", 0), Handler) as destination,
    ):
        target = origin if same_origin else destination
        location = f"http://127.0.0.1:{target.server_port}/destination"
        servers = (origin, destination)
        threads = [
            Thread(target=server.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True)
            for server in servers
        ]
        for thread in threads:
            thread.start()
        try:
            transport = Transport(
                Profile(1, f"http://127.0.0.1:{origin.server_port}", "TEST_ONLY_TOKEN"),
                ClientOptions(),
            )
            try:
                with pytest.raises(OpenSharingError) as caught:
                    transport.get(["shares"], {}, lambda data: data)
                error = caught.value
                assert (error.code, error.http_status, error.server_error_code) == (
                    "SERVER_ERROR", status, None
                )
                assert error.__cause__ is None
                assert "TEST_ONLY_TOKEN" not in str(error)
            finally:
                transport.close()
            assert received.get_nowait() == "Bearer TEST_ONLY_TOKEN"
            assert received.empty()
            assert redirected.empty()
        finally:
            for server in servers:
                server.shutdown()
            for thread in threads:
                thread.join(timeout=5)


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


def test_session_setup_failure_is_safe_and_only_later_construction_retries_setup():
    with requests.Session() as session:
        session.send = Mock(
            return_value=http_response(200, b"{}")
        )
        factory = Mock(side_effect=[OSError("TEST_ONLY_TOKEN"), session])
        sleep = Mock()
        def create():
            return Transport(
                Profile(1, "https://provider.example", "TEST_ONLY_TOKEN"),
                ClientOptions(),
                session_factory=factory,
                sleep=sleep,
            )

        with pytest.raises(OpenSharingError) as caught:
            create()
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
        transport = create()
        assert transport.get(["shares"], {}, lambda value: value) == {}
        assert factory.call_count == 2
        session.send.assert_called_once()
        transport.close()


@pytest.mark.parametrize(
    "error", [TypeError("programming error"), MemoryError("allocation failed")]
)
def test_native_setup_errors_are_not_normalized(error):
    factory, sleep = Mock(side_effect=error), Mock()
    with pytest.raises(type(error)) as caught:
        Transport(
            Profile(1, "https://provider.example", "TEST_ONLY_TOKEN"),
            ClientOptions(),
            session_factory=factory,
            sleep=sleep,
        )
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
        result = http_response(status, b"{}")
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
        failed = http_response(503, b"{}")
        failed.close.side_effect = OSError("TEST_ONLY_TOKEN")
        success = http_response(200, b"{}")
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
    profile = Profile(1, "https://dns_test.invalid/open-sharing", "TEST_ONLY_TOKEN")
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


@pytest.mark.parametrize(
    "failure,attempts",
    [
        (requests.ConnectTimeout("TEST_ONLY_TOKEN"), 4),
        (requests.exceptions.SSLError("TEST_ONLY_TOKEN"), 1),
    ],
)
def test_connection_timeout_retries_and_tls_failure_does_not(failure, attempts):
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
        if isinstance(failure, requests.exceptions.SSLError):
            assert str(caught.value) == "OpenSharing TLS connection failed."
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
        failed = http_response(status, b"")
        type(failed).content = PropertyMock(side_effect=failure)
        success = http_response(200, b'{"items": [{"name": "complete"}]}')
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
        http_response(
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
            assert {
                key: entry.kwargs[key]
                for key in ("stream", "allow_redirects", "timeout")
            } == {
                "stream": True,
                "allow_redirects": False,
                "timeout": (7, 9),
            }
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
        session.send = Mock(side_effect=[http_response(status, body) for _ in range(4)])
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


@pytest.mark.parametrize("phase", ["before_request", "during_setup", "backoff"])
def test_expiration_prevents_next_dispatch(phase):
    expiry = datetime(2030, 1, 1, tzinfo=timezone.utc)
    now = [expiry if phase == "before_request" else expiry - timedelta(seconds=1)]
    with requests.Session() as session:
        session.send = Mock(return_value=http_response(503, b"{}"))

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
                expiry,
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
        factory.assert_called_once_with()
        assert session.send.call_count == (1 if phase == "backoff" else 0)
        assert sleep.call_count == (1 if phase == "backoff" else 0)
        transport.close()


@pytest.mark.parametrize("microseconds_from_expiration", [-1, 0, 1])
def test_expiration_boundary_controls_dispatch(microseconds_from_expiration):
    boundary = datetime(2030, 1, 1, microsecond=123456, tzinfo=timezone.utc)
    now = boundary + timedelta(microseconds=microseconds_from_expiration)
    with requests.Session() as session:
        session.send = Mock(return_value=http_response(200, b"{}"))
        transport = Transport(
            Profile(1, "https://provider.example", "TEST_ONLY_TOKEN", boundary),
            ClientOptions(),
            session_factory=lambda: session,
            clock=lambda: now,
        )
        if microseconds_from_expiration < 0:
            assert transport.get(["shares"], {}, lambda data: data) == {}
            session.send.assert_called_once()
        else:
            with pytest.raises(OpenSharingError) as caught:
                transport.get(["shares"], {}, lambda data: data)
            assert (caught.value.code, caught.value.field) == (
                "PROFILE_TOKEN_EXPIRED", "expirationTime"
            )
            assert str(caught.value) == (
                "The profile's bearer token expired at 2030-01-01T00:00:00.123456+00:00."
            )
            session.send.assert_not_called()
        transport.close()


def test_elapsed_time_does_not_add_retry_deadline():
    now = [datetime(2030, 1, 1, tzinfo=timezone.utc)]
    with requests.Session() as session:

        def send(*args, **kwargs):
            if session.send.call_count == 1:
                now[0] += timedelta(minutes=10)
                raise requests.ConnectionError(ConnectionResetError("reset"))
            return http_response(200, b"{}")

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


@pytest.mark.parametrize("token", [None, "a+b /?&=", "a%2Bb"])
def test_actual_request_preserves_prefix_segments_and_query(
    token, shared_fixtures, tmp_path, monkeypatch
):
    netrc = tmp_path / "netrc"
    netrc.write_text("machine 127.0.0.1 login ignored password ignored\n", encoding="utf-8")
    monkeypatch.setenv("NETRC", str(netrc))
    fixture = json.loads(
        (shared_fixtures / "transport" / "path-segments.json").read_text(encoding="utf-8")
    )
    received = Queue()

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            received.put(
                (
                    self.path,
                    self.headers,
                    self.rfile.read(int(self.headers.get("Content-Length", 0))),
                )
            )
            self.send_response(200)
            self.end_headers()
            self.wfile.write(b"{}")

        def log_message(self, *args):
            pass

    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            profile = Profile(
                1,
                f"http://127.0.0.1:{server.server_port}/open%2f%73haring//v1",
                "TEST_ONLY_TOKEN",
            )
            query = {} if token is None else {"maxResults": 0, "pageToken": token}
            transport = Transport(profile, ClientOptions())
            try:
                assert (
                    transport.get(fixture["segments"], query, lambda data: data) == {}
                )
            finally:
                transport.close()
            target, headers, body = received.get(timeout=5)
            parts = urlsplit(target)
            assert (
                parts.path.replace("%2f", "%2F")
                == "/open%2F%73haring//v1" + fixture["encodedPath"]
            )
            assert parse_qs(parts.query) == (
                {} if token is None else {"maxResults": ["0"], "pageToken": [token]}
            )
            assert parts.fragment == ""
            assert headers["Authorization"] == "Bearer TEST_ONLY_TOKEN"
            assert body == b""
        finally:
            server.shutdown()
            thread.join(timeout=5)
