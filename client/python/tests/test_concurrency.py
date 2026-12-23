import json
from concurrent.futures import ThreadPoolExecutor
from dataclasses import replace
from datetime import datetime, timedelta, timezone
from queue import Queue
from threading import Event, Lock
from unittest.mock import Mock
from urllib.parse import parse_qs, urlsplit

import pytest
import requests

from opensharing import ClientOptions, OpenSharingClient, OpenSharingError, PageRequest
from opensharing._internal.profile import Profile
from opensharing._internal.expiration import ExpirationTime
from opensharing._internal.transport import Transport


class ObservedLock:
    def __init__(self, on_acquired=lambda: None):
        self._lock = Lock()
        self.attempts = Queue()
        self.on_acquired = on_acquired

    def __enter__(self):
        self.attempts.put(True)
        self._lock.acquire()
        try:
            self.on_acquired()
        except BaseException:
            self._lock.release()
            raise

    def __exit__(self, *args):
        self._lock.release()


def response(data=None, status=200):
    return Mock(
        spec=requests.Response,
        status_code=status,
        content=json.dumps({"items": []} if data is None else data).encode(),
    )


@pytest.fixture
def wired_client():
    session = requests.Session()
    real_close = session.close
    session.close = Mock(wraps=real_close)
    factory = Mock(return_value=session)
    transport = Transport(
        Profile(1, "https://provider.example", "TEST_ONLY_TOKEN"),
        ClientOptions(),
        session_factory=factory,
    )
    client = OpenSharingClient(transport)
    client._lock = ObservedLock()
    try:
        yield client, session, factory
    finally:
        real_close()


@pytest.mark.parametrize("first_fails", [False, True])
def test_concurrent_first_use_serializes_and_releases_lock_on_failure(
    wired_client, first_fails
):
    client, session, factory = wired_client
    entered, release = Event(), Event()

    def send(request, **kwargs):
        token = parse_qs(urlsplit(request.url).query)["pageToken"][0]
        if token == "first":
            entered.set()
            assert release.wait(5)
        return response(
            {"items": None}
            if first_fails and token == "first"
            else {"items": [{"name": token}]}
        )

    session.send = Mock(side_effect=send)
    with ThreadPoolExecutor(max_workers=2) as executor:
        first = executor.submit(client.list_shares, PageRequest(page_token="first"))
        try:
            assert entered.wait(5)
            client._lock.attempts.get(timeout=5)
            second = executor.submit(
                client.list_shares, PageRequest(page_token="second")
            )
            client._lock.attempts.get(timeout=5)
            assert session.send.call_count == 1
            release.set()
            if first_fails:
                with pytest.raises(OpenSharingError) as caught:
                    first.result(timeout=5)
                assert caught.value.code == "INVALID_RESPONSE"
            else:
                assert first.result(timeout=5).items[0].name == "first"
            assert second.result(timeout=5).items[0].name == "second"
        finally:
            release.set()
    factory.assert_called_once_with()
    assert session.send.call_count == 2


def test_retry_backoff_holds_operation_lock(wired_client):
    client, session, factory = wired_client
    waiting, release = Event(), Event()
    failed = response({}, status=503)
    session.send = Mock(side_effect=[failed, response(), response()])

    def sleep(seconds):
        assert seconds == 1
        failed.close.assert_called_once_with()
        waiting.set()
        assert release.wait(5)

    client._transport._sleep = sleep
    with ThreadPoolExecutor(max_workers=2) as executor:
        first = executor.submit(client.list_shares, PageRequest(page_token="first"))
        try:
            assert waiting.wait(5)
            client._lock.attempts.get(timeout=5)
            second = executor.submit(
                client.list_shares, PageRequest(page_token="second")
            )
            client._lock.attempts.get(timeout=5)
            assert session.send.call_count == 1
            release.set()
            assert first.result(timeout=5).items == ()
            assert second.result(timeout=5).items == ()
        finally:
            release.set()
    tokens = [
        parse_qs(urlsplit(call.args[0].url).query)["pageToken"][0]
        for call in session.send.call_args_list
    ]
    assert tokens == ["first", "first", "second"]
    factory.assert_called_once_with()


def test_close_waits_for_operation_and_response_cleanup(wired_client):
    client, session, factory = wired_client
    entered, release = Event(), Event()
    result = response()

    def send(*args, **kwargs):
        entered.set()
        assert release.wait(5)
        return result

    session.send = Mock(side_effect=send)
    with ThreadPoolExecutor(max_workers=2) as executor:
        operation = executor.submit(client.list_shares, PageRequest())
        try:
            assert entered.wait(5)
            client._lock.attempts.get(timeout=5)
            closing = executor.submit(client.close)
            client._lock.attempts.get(timeout=5)
            session.close.assert_not_called()
            release.set()
            assert operation.result(timeout=5).items == ()
            closing.result(timeout=5)
        finally:
            release.set()
    result.close.assert_called_once_with()
    session.close.assert_called_once_with()
    with pytest.raises(OpenSharingError) as caught:
        client.list_shares(PageRequest())
    assert caught.value.code == "CLIENT_CLOSED"
    assert session.send.call_count == 1


def test_close_wins_before_unused_clients_request(wired_client):
    client, session, factory = wired_client
    acquired, release = Event(), Event()

    def pause_first_holder():
        if not acquired.is_set():
            acquired.set()
            assert release.wait(5)

    client._lock.on_acquired = pause_first_holder
    session.send = Mock()
    with ThreadPoolExecutor(max_workers=2) as executor:
        closing = executor.submit(client.close)
        try:
            assert acquired.wait(5)
            client._lock.attempts.get(timeout=5)
            operation = executor.submit(client.list_shares, PageRequest())
            client._lock.attempts.get(timeout=5)
            release.set()
            closing.result(timeout=5)
            with pytest.raises(OpenSharingError) as caught:
                operation.result(timeout=5)
            assert caught.value.code == "CLIENT_CLOSED"
        finally:
            release.set()
    factory.assert_not_called()
    session.send.assert_not_called()
    session.close.assert_not_called()


def test_independent_clients_with_same_profile_can_run_in_parallel(wired_client):
    first, first_session, first_factory = wired_client
    entered, release = Event(), Event()

    def send(*args, **kwargs):
        entered.set()
        assert release.wait(5)
        return response()

    first_session.send = Mock(side_effect=send)
    with requests.Session() as second_session:
        second_session.send = Mock(return_value=response())
        second_factory = Mock(return_value=second_session)
        second = OpenSharingClient(
            Transport(
                first._transport._profile,
                ClientOptions(),
                session_factory=second_factory,
            )
        )
        with ThreadPoolExecutor(max_workers=2) as executor:
            held = executor.submit(first.list_shares, PageRequest())
            try:
                assert entered.wait(5)
                independent = executor.submit(second.list_shares, PageRequest())
                assert independent.result(timeout=5).items == ()
                second_factory.assert_called_once_with()
                first_factory.assert_called_once_with()
            finally:
                release.set()
            assert held.result(timeout=5).items == ()
        second.close()


def test_concurrent_close_calls_release_session_once(wired_client):
    client, session, factory = wired_client
    session.send = Mock(return_value=response())
    client.list_shares(PageRequest())
    client._lock.attempts.get(timeout=5)
    entered, release = Event(), Event()

    def close():
        entered.set()
        assert release.wait(5)

    session.close.side_effect = close
    with ThreadPoolExecutor(max_workers=2) as executor:
        first = executor.submit(client.close)
        try:
            assert entered.wait(5)
            client._lock.attempts.get(timeout=5)
            second = executor.submit(client.close)
            client._lock.attempts.get(timeout=5)
            assert session.close.call_count == 1
            release.set()
            first.result(timeout=5)
            second.result(timeout=5)
        finally:
            release.set()
    session.close.assert_called_once_with()
    factory.assert_called_once_with()


def test_expiration_is_rechecked_after_waiting_for_lock(wired_client):
    client, session, factory = wired_client
    now = [datetime(2026, 12, 31, tzinfo=timezone.utc)]
    expiration = now[0] + timedelta(seconds=1)
    client._transport._profile = replace(
        client._transport._profile,
        expiration_time=ExpirationTime.from_datetime(expiration),
    )
    client._transport._clock = lambda: now[0]
    entered, release = Event(), Event()

    def send(*args, **kwargs):
        entered.set()
        assert release.wait(5)
        return response()

    session.send = Mock(side_effect=send)
    with ThreadPoolExecutor(max_workers=2) as executor:
        first = executor.submit(client.list_shares, PageRequest())
        try:
            assert entered.wait(5)
            client._lock.attempts.get(timeout=5)
            second = executor.submit(client.list_shares, PageRequest())
            client._lock.attempts.get(timeout=5)
            now[0] = expiration
            release.set()
            assert first.result(timeout=5).items == ()
            with pytest.raises(OpenSharingError) as caught:
                second.result(timeout=5)
            assert (caught.value.code, caught.value.field) == (
                "PROFILE_TOKEN_EXPIRED",
                "expirationTime",
            )
        finally:
            release.set()
    assert session.send.call_count == 1
    factory.assert_called_once_with()
