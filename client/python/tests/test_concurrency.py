import json
from concurrent.futures import ThreadPoolExecutor
from dataclasses import replace
from datetime import datetime, timedelta, timezone
from threading import Event
from unittest.mock import Mock
from urllib.parse import parse_qs, urlsplit

import pytest
import requests

from opensharing import ClientOptions, OpenSharingError, PageRequest
from opensharing._internal.profile import Profile
from opensharing._internal.rest_client import _RestOpenSharingClient
from opensharing._internal.transport import Transport


def response(data=None, status=200):
    return Mock(
        spec=requests.Response,
        status_code=status,
        content=json.dumps({"items": []} if data is None else data).encode(),
    )


@pytest.fixture
def wired_client():
    session = requests.Session()
    session.close = Mock(wraps=session.close)
    factory = Mock(return_value=session)
    client = _RestOpenSharingClient(
        Transport(
            Profile(1, "https://provider.example", "TEST_ONLY_TOKEN"),
            ClientOptions(),
            session_factory=factory,
        )
    )
    try:
        yield client, session, factory
    finally:
        client.close()


@pytest.mark.parametrize("first_fails", [False, True])
def test_concurrent_requests_keep_results_independent(wired_client, first_fails):
    client, session, factory = wired_client
    entered, release = Event(), Event()
    first_response = response({"items": [{"name": None if first_fails else "first"}]})
    second_response = response({"items": [{"name": "second"}]})

    def send(request, **kwargs):
        token = parse_qs(urlsplit(request.url).query)["pageToken"][0]
        if token == "first":
            entered.set()
            assert release.wait(5)
            return first_response
        assert token == "second"
        return second_response

    session.send = Mock(side_effect=send)
    with ThreadPoolExecutor(max_workers=2) as executor:
        first = executor.submit(client.list_shares, PageRequest(page_token="first"))
        try:
            assert entered.wait(5)
            second = executor.submit(client.list_shares, PageRequest(page_token="second"))
            assert second.result(timeout=5).items[0].name == "second"
        finally:
            release.set()
        if first_fails:
            with pytest.raises(OpenSharingError) as caught:
                first.result(timeout=5)
            assert caught.value.code == "INVALID_RESPONSE"
        else:
            assert first.result(timeout=5).items[0].name == "first"

    first_response.close.assert_called_once_with()
    second_response.close.assert_called_once_with()
    client.close()
    client.close()
    session.close.assert_called_once_with()
    factory.assert_called_once_with()
    assert session.send.call_count == 2
    with pytest.raises(RuntimeError, match="closed"):
        client.list_shares(PageRequest())


def test_retry_backoff_does_not_block_another_request(wired_client):
    client, session, factory = wired_client
    entered, release = Event(), Event()
    failed = response(status=503)
    tokens = []

    def send(request, **kwargs):
        token = parse_qs(urlsplit(request.url).query)["pageToken"][0]
        tokens.append(token)
        return failed if len(tokens) == 1 else response({"items": [{"name": token}]})

    def sleep(seconds):
        assert seconds == 1
        failed.close.assert_called_once_with()
        entered.set()
        assert release.wait(5)

    session.send = Mock(side_effect=send)
    client._transport._sleep = sleep
    with ThreadPoolExecutor(max_workers=2) as executor:
        first = executor.submit(client.list_shares, PageRequest(page_token="first"))
        try:
            assert entered.wait(5)
            second = executor.submit(client.list_shares, PageRequest(page_token="second"))
            assert second.result(timeout=5).items[0].name == "second"
        finally:
            release.set()
        assert first.result(timeout=5).items[0].name == "first"
    assert tokens == ["first", "second", "first"]
    factory.assert_called_once_with()


def test_independent_clients_with_same_profile_can_run_in_parallel(wired_client):
    first, first_session, _ = wired_client
    entered, release = Event(), Event()

    def send(*args, **kwargs):
        entered.set()
        assert release.wait(5)
        return response()

    first_session.send = Mock(side_effect=send)
    with requests.Session() as second_session:
        second_session.send = Mock(return_value=response())
        with _RestOpenSharingClient(
            Transport(
                first._transport._profile,
                ClientOptions(),
                session_factory=lambda: second_session,
            )
        ) as second:
            with ThreadPoolExecutor(max_workers=2) as executor:
                held = executor.submit(first.list_shares, PageRequest())
                try:
                    assert entered.wait(5)
                    independent = executor.submit(second.list_shares, PageRequest())
                    assert independent.result(timeout=5).items == ()
                finally:
                    release.set()
                assert held.result(timeout=5).items == ()


def test_expiration_does_not_cancel_an_inflight_request(wired_client):
    client, session, _ = wired_client
    now = [datetime(2026, 12, 31, tzinfo=timezone.utc)]
    expiration = now[0] + timedelta(seconds=1)
    client._transport._profile = replace(
        client._transport._profile,
        expiration_time=expiration,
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
            now[0] = expiration
            second = executor.submit(client.list_shares, PageRequest())
            with pytest.raises(OpenSharingError) as caught:
                second.result(timeout=5)
            assert (caught.value.code, caught.value.field) == (
                "PROFILE_TOKEN_EXPIRED",
                "expirationTime",
            )
        finally:
            release.set()
        assert first.result(timeout=5).items == ()
    session.send.assert_called_once()
