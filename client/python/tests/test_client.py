import json
from unittest.mock import DEFAULT, Mock
from urllib.parse import parse_qs, urlsplit

import pytest
import requests

from opensharing import (
    OpenSharingClient,
    OpenSharingError,
    PageRequest,
    Share,
)
from opensharing._internal.transport import Transport


def response(data, status=200):
    result = requests.Response()
    result.status_code = status
    result._content = json.dumps(data).encode("utf-8")
    result._content_consumed = True
    result.close = Mock(wraps=result.close)
    return result


@pytest.fixture
def configured_client(tmp_path, monkeypatch):
    path = tmp_path / "recipient.share"
    path.write_text(
        json.dumps(
            {
                "shareCredentialsVersion": 1,
                "endpoint": "https://provider.example/open-sharing",
                "bearerToken": "TEST_ONLY_TOKEN",
            }
        )
    )
    session = requests.Session()
    real_close = session.close
    session.send = Mock(return_value=response({"items": []}))
    session.close = Mock(wraps=real_close)
    factory = Mock(return_value=session)
    monkeypatch.setattr(
        "opensharing.client.Transport",
        lambda profile, options: Transport(profile, options, session_factory=factory),
    )
    client = OpenSharingClient.from_profile(path)
    try:
        yield client, session, factory
    finally:
        real_close()


def test_creation_and_unused_close_remain_lazy(configured_client):
    client, session, factory = configured_client
    factory.assert_not_called()
    assert "TEST_ONLY_TOKEN" not in repr(client)
    client.close()
    client.close()
    with pytest.raises(OpenSharingError) as caught:
        client.list_shares(PageRequest())
    assert caught.value.code == "CLIENT_CLOSED"
    factory.assert_not_called()
    session.send.assert_not_called()
    session.close.assert_not_called()


def test_wrong_options_precede_file_io(tmp_path):
    with pytest.raises(OpenSharingError) as caught:
        OpenSharingClient.from_profile(tmp_path / "missing.share", options={})
    assert (caught.value.code, caught.value.field) == ("INVALID_ARGUMENT", "options")


def test_context_preserves_block_error_when_close_also_fails(configured_client):
    client, session, factory = configured_client
    session.close.side_effect = [OSError("TEST_ONLY_TOKEN"), DEFAULT]
    original = ValueError("processing failed")
    with pytest.raises(ValueError) as caught:
        with client:
            client.list_shares(PageRequest())
            raise original
    assert caught.value is original
    assert session.close.call_count == 1
    with pytest.raises(OpenSharingError) as closed:
        client.list_shares(PageRequest())
    assert closed.value.code == "CLIENT_CLOSED"
    client.close()
    client.close()
    assert session.close.call_count == 2
    assert session.send.call_count == 1
    factory.assert_called_once_with()


def test_context_surfaces_close_failure_when_block_succeeds(configured_client):
    client, session, factory = configured_client
    session.close.side_effect = [OSError("TEST_ONLY_TOKEN"), DEFAULT]
    with pytest.raises(OpenSharingError) as caught:
        with client:
            client.list_shares(PageRequest())
    assert caught.value.code == "CLIENT_ERROR"
    assert "TEST_ONLY_TOKEN" not in str(caught.value)
    assert caught.value.http_status is None
    with pytest.raises(OpenSharingError) as closed:
        client.list_shares(PageRequest())
    assert closed.value.code == "CLIENT_CLOSED"
    client.close()
    assert session.close.call_count == 2
    assert session.send.call_count == 1


def test_context_preserves_block_error_when_cleanup_succeeds(configured_client):
    client, session, factory = configured_client
    original = ValueError("processing failed")
    with pytest.raises(ValueError) as caught:
        with client:
            client.list_shares(PageRequest())
            raise original
    assert caught.value is original
    session.close.assert_called_once_with()
    client.close()
    session.close.assert_called_once_with()


@pytest.mark.parametrize(
    "page_request,field",
    [
        (None, "pageRequest"),
        ({}, "pageRequest"),
        (PageRequest(max_results=-1), "maxResults"),
        (PageRequest(max_results=2147483648), "maxResults"),
        (PageRequest(max_results=True), "maxResults"),
        (PageRequest(max_results=1.5), "maxResults"),
        (PageRequest(max_results="100"), "maxResults"),
        (PageRequest(page_token=123), "pageToken"),
        (PageRequest(page_token=False), "pageToken"),
        (PageRequest(max_results=-1, page_token=123), "maxResults"),
    ],
)
def test_invalid_page_arguments_precede_transport(
    configured_client, page_request, field
):
    client, session, factory = configured_client
    with pytest.raises(OpenSharingError) as caught:
        client.list_shares(page_request)
    assert (caught.value.code, caught.value.field) == ("INVALID_ARGUMENT", field)
    factory.assert_not_called()
    session.send.assert_not_called()


@pytest.mark.parametrize(
    "size,token,expected",
    [
        (None, None, {}),
        (None, "", {}),
        (0, "next", {"maxResults": ["0"], "pageToken": ["next"]}),
        (100, "a+b /?&=", {"maxResults": ["100"], "pageToken": ["a+b /?&="]}),
        (2147483647, "a%2Bb", {"maxResults": ["2147483647"], "pageToken": ["a%2Bb"]}),
    ],
)
def test_one_page_request_preserves_pagination(
    configured_client, size, token, expected
):
    client, session, factory = configured_client
    result = client.list_shares(PageRequest(max_results=size, page_token=token))
    assert result.items == ()
    sent = session.send.call_args.args[0]
    assert sent.method == "GET"
    assert urlsplit(sent.url).path == "/open-sharing/shares"
    assert parse_qs(urlsplit(sent.url).query) == expected
    assert sent.headers["Authorization"] == "Bearer TEST_ONLY_TOKEN"
    assert sent.body is None
    session.send.assert_called_once()
    factory.assert_called_once_with()
    session.send.return_value.close.assert_called_once_with()


def test_share_metadata_and_continuation_are_retained(configured_client):
    client, session, factory = configured_client
    session.send.return_value = response(
        {
            "items": [
                {
                    "name": " name Δ ",
                    "id": "opaque",
                    "displayName": "Display",
                    "comment": "Description",
                    "properties": {"team": "research", "other": "value"},
                    "future": None,
                },
                {"name": "minimal"},
                {"name": "empty", "properties": {}},
            ],
            "nextPageToken": "a+b /?&=",
            "future": {"enabled": True},
        }
    )
    page = client.list_shares(PageRequest())
    assert page.items == (
        Share(
            " name Δ ",
            "opaque",
            "Display",
            "Description",
            {"team": "research", "other": "value"},
        ),
        Share("minimal"),
        Share("empty", properties={}),
    )
    assert page.next_page_token == "a+b /?&="
    session.send.assert_called_once()


@pytest.mark.parametrize(
    "data",
    [
        None,
        [],
        123,
        {"items": None},
        {"items": {}},
        {"items": [None]},
        {"items": [{}]},
        {"items": [{"name": None}]},
        {"items": [{"name": 3}]},
        {"nextPageToken": None},
        {"items": [{"name": "n", "id": None}]},
        {"items": [{"name": "n", "displayName": 4}]},
        {"items": [{"name": "n", "comment": False}]},
        {"items": [{"name": "n", "properties": None}]},
        {"items": [{"name": "n", "properties": {"key": 3}}]},
    ],
)
def test_invalid_share_response_is_not_retried(configured_client, data):
    client, session, factory = configured_client
    session.send.return_value = response(data)
    with pytest.raises(OpenSharingError) as caught:
        client.list_shares(PageRequest())
    assert caught.value.code == "INVALID_RESPONSE"
    assert caught.value.http_status == 200
    session.send.assert_called_once()
    session.send.return_value.close.assert_called_once_with()
