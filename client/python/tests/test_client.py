import json
import traceback
from pathlib import Path
from unittest.mock import DEFAULT, Mock
from urllib.parse import parse_qs, urlsplit

import pytest
import requests

from opensharing import (
    OpenSharingClient,
    OpenSharingError,
    Page,
    PageRequest,
    Schema,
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
def configured_client(shared_fixtures, monkeypatch):
    path = shared_fixtures / "profiles/basic.json"
    session = requests.Session()
    real_close = session.close
    session.send = Mock(return_value=response({"items": []}))
    session.close = Mock(wraps=real_close)
    factory = Mock(return_value=session)
    monkeypatch.setattr(
        "opensharing._internal.rest_client.Transport",
        lambda profile, options: Transport(profile, options, session_factory=factory),
    )
    client = OpenSharingClient.from_profile(path)
    try:
        yield client, session, factory
    finally:
        real_close()


def test_creation_allocates_http_without_sending_and_unused_close_releases_it(
    configured_client,
):
    client, session, factory = configured_client
    assert isinstance(client, OpenSharingClient)
    factory.assert_called_once_with()
    session.send.assert_not_called()
    session.close.assert_not_called()
    assert "TEST_ONLY_TOKEN" not in repr(client)
    client.close()
    client.close()
    with pytest.raises(RuntimeError, match="closed"):
        client.list_shares(PageRequest())
    factory.assert_called_once_with()
    session.send.assert_not_called()
    session.close.assert_called_once_with()


def test_wrong_options_precede_file_io(tmp_path):
    with pytest.raises(TypeError, match="options"):
        OpenSharingClient.from_profile(tmp_path / "missing.share", options={})


def test_failed_close_keeps_client_closed_and_explicit_close_retries_cleanup(
    configured_client,
):
    client, session, factory = configured_client
    session.close.side_effect = [OSError("TEST_ONLY_TOKEN"), DEFAULT]
    client.list_shares(PageRequest())
    with pytest.raises(OpenSharingError) as caught:
        client.close()
    assert_safe_client_error(caught.value)
    assert session.close.call_count == 1
    with pytest.raises(RuntimeError, match="closed"):
        client.list_shares(PageRequest())
    client.close()
    client.close()
    assert session.close.call_count == 2
    assert session.send.call_count == 1
    factory.assert_called_once_with()


@pytest.mark.parametrize(
    "block_fails,close_fails", [(False, True), (True, False), (True, True)]
)
def test_context_keeps_primary_failure(configured_client, block_fails, close_fails):
    client, session, factory = configured_client
    if close_fails:
        session.close.side_effect = [OSError("TEST_ONLY_TOKEN"), DEFAULT]
    original = ValueError("processing failed")
    expected = ValueError if block_fails else OpenSharingError
    with pytest.raises(expected) as caught, client:
        client.list_shares(PageRequest())
        if block_fails:
            raise original
    if block_fails:
        assert caught.value is original
    else:
        assert_safe_client_error(caught.value)
    assert session.close.call_count == 1
    with pytest.raises(RuntimeError, match="closed"):
        client.list_shares(PageRequest())
    client.close()
    client.close()
    assert session.close.call_count == (2 if close_fails else 1)
    assert session.send.call_count == 1
    factory.assert_called_once_with()


@pytest.mark.parametrize(
    "page_request,error,argument",
    [
        (None, TypeError, "page_request"),
        ({}, TypeError, "page_request"),
        (PageRequest(max_results=-1), ValueError, "max_results"),
        (PageRequest(max_results=2147483648), ValueError, "max_results"),
        (PageRequest(max_results=True), TypeError, "max_results"),
        (PageRequest(max_results=1.5), TypeError, "max_results"),
        (PageRequest(max_results="100"), TypeError, "max_results"),
        (PageRequest(page_token=123), TypeError, "page_token"),
        (PageRequest(page_token=False), TypeError, "page_token"),
        (PageRequest(max_results=-1, page_token=123), ValueError, "max_results"),
    ],
)
@pytest.mark.parametrize("schemas", [False, True])
def test_invalid_page_arguments_precede_transport(
    configured_client, page_request, error, argument, schemas
):
    client, session, factory = configured_client
    with pytest.raises(error, match=argument):
        if schemas:
            client.list_schemas("sales", page_request)
        else:
            client.list_shares(page_request)
    factory.assert_called_once_with()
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
@pytest.mark.parametrize("schemas", [False, True])
def test_one_page_request_preserves_pagination(
    configured_client, size, token, expected, schemas
):
    client, session, factory = configured_client
    page_request = PageRequest(max_results=size, page_token=token)
    result = (
        client.list_schemas("Sales", page_request)
        if schemas
        else client.list_shares(page_request)
    )
    assert result.items == ()
    sent = session.send.call_args.args[0]
    assert sent.method == "GET"
    assert urlsplit(sent.url).path == "/open-sharing/shares" + (
        "/Sales/schemas" if schemas else ""
    )
    assert parse_qs(urlsplit(sent.url).query) == expected
    assert sent.headers["Authorization"] == "Bearer TEST_ONLY_TOKEN"
    assert sent.body is None
    session.send.assert_called_once()
    factory.assert_called_once_with()
    session.send.return_value.close.assert_called_once_with()


@pytest.mark.parametrize(
    "fixture,expected",
    [
        (
            "shares.json",
            Page(
                [
                    Share(
                        " vaccine_share ",
                        "opaque-id",
                        "Vaccines Δ",
                        "Shared clinical data",
                        {"team": "research", "region": "EU"},
                    ),
                    Share("public"),
                    Share("empty_properties", properties={}),
                ],
                "a+b /?&=",
            ),
        ),
        ("empty-page.json", Page([], "next")),
        ("optional-nulls.json", Page([Share("public")])),
    ],
)
def test_shared_response_fixtures(
    configured_client, shared_fixtures, fixture, expected
):
    client, session, factory = configured_client
    result = response(None)
    result._content = (shared_fixtures / "http" / fixture).read_bytes()
    session.send.return_value = result
    page = client.list_shares(PageRequest())
    assert page == expected
    if fixture == "shares.json":
        assert list(page.items[0].properties) == ["team", "region"]
    session.send.assert_called_once()
    factory.assert_called_once_with()
    result.close.assert_called_once_with()


@pytest.mark.parametrize(
    "fixture,status,code,server_code,message",
    [
        ("forbidden.json", 403, "SERVER_ERROR", "PERMISSION_DENIED", "Access denied"),
        (
            "unfamiliar-error.json",
            403,
            "SERVER_ERROR",
            "NEW_PROVIDER_ERROR",
            "Request rejected",
        ),
    ],
)
def test_shared_error_fixtures(
    configured_client, shared_fixtures, fixture, status, code, server_code, message
):
    client, session, factory = configured_client
    result = response(None, status)
    result._content = (shared_fixtures / "http" / fixture).read_bytes()
    session.send.return_value = result
    with pytest.raises(OpenSharingError) as caught:
        client.list_shares(PageRequest())
    error = caught.value
    assert (error.code, error.field, error.http_status, error.server_error_code) == (
        code,
        None,
        status,
        server_code,
    )
    if message is not None:
        assert error.message == message
    assert error.message == str(error)
    assert error.message.strip()
    assert "TEST_ONLY_TOKEN" not in str(error)
    assert error.__cause__ is None
    session.send.assert_called_once()
    factory.assert_called_once_with()
    result.close.assert_called_once_with()


@pytest.mark.parametrize(
    "data,token",
    [
        ({}, None),
        ({"items": None}, None),
        ({"items": None, "nextPageToken": "next"}, "next"),
        ({"items": [], "nextPageToken": None}, None),
        ({"items": [], "nextPageToken": ""}, None),
    ],
)
def test_empty_pages_normalize_missing_and_null_values(configured_client, data, token):
    client, session, _ = configured_client
    session.send.return_value = response(data)
    assert client.list_shares(PageRequest()) == Page([], token)
    assert client.list_schemas("sales", PageRequest()) == Page([], token)
    assert session.send.call_count == 2
    assert session.send.return_value.close.call_count == 2


@pytest.mark.parametrize(
    "operation,fixture,expected",
    [
        (
            "getShare",
            "get-share.json",
            Share(
                "sales",
                "opaque-id",
                "Sales Δ",
                "Shared data",
                {"team": "research", "region": "EU"},
            ),
        ),
        (
            "listSchemas",
            "schemas.json",
            Page([Schema(" raw Δ ", " Sales "), Schema("public", "sales")], "a+b /?&="),
        ),
    ],
)
def test_navigation_preserves_complete_values(
    configured_client, shared_fixtures, operation, fixture, expected
):
    client, session, _ = configured_client
    result = response(json.loads((shared_fixtures / "http" / fixture).read_text()))
    session.send.return_value = result
    assert navigation(client, operation) == expected
    session.send.assert_called_once()
    result.close.assert_called_once_with()


def test_get_share_reuses_optional_null_handling(configured_client, shared_fixtures):
    client, session, _ = configured_client
    item = json.loads((shared_fixtures / "http/optional-nulls.json").read_text())[
        "items"
    ][0]
    session.send.return_value = response({"share": item})
    assert client.get_share("public") == Share("public")


@pytest.mark.parametrize("operation", ["getShare", "listSchemas"])
def test_navigation_encodes_raw_names_and_uses_one_request(
    configured_client, shared_fixtures, operation
):
    client, session, _ = configured_client
    fixture = json.loads((shared_fixtures / "transport/path-segments.json").read_text())
    session.send.return_value = response(
        {"share": {"name": "returned"}}
        if operation == "getShare"
        else {"items": [{"name": "raw", "share": "returned"}]}
    )
    expected = (
        Share("returned")
        if operation == "getShare"
        else Page([Schema("raw", "returned")])
    )
    for name, encoded in zip(
        fixture["segments"], fixture["encodedPath"].lstrip("/").split("/")
    ):
        session.send.reset_mock()
        assert navigation(client, operation, name) == expected
        sent = session.send.call_args.args[0]
        assert sent.method == "GET"
        assert urlsplit(sent.url).path == "/open-sharing/shares/" + encoded + (
            "/schemas" if operation == "listSchemas" else ""
        )
        assert not urlsplit(sent.url).query
        assert sent.body is None
        assert sent.headers["Authorization"] == "Bearer TEST_ONLY_TOKEN"
        session.send.assert_called_once()


@pytest.mark.parametrize("operation", ["getShare", "listSchemas"])
@pytest.mark.parametrize(
    "name,error",
    [
        (None, TypeError),
        (123, TypeError),
        (False, TypeError),
        ("", ValueError),
        (".", ValueError),
        ("..", ValueError),
    ],
)
def test_navigation_rejects_invalid_names_before_dispatch(
    configured_client, operation, name, error
):
    client, session, _ = configured_client
    with pytest.raises(error, match="share"):
        navigation(client, operation, name)
    session.send.assert_not_called()


@pytest.mark.parametrize("operation", ["getShare", "listSchemas"])
def test_navigation_validates_arguments_before_closed_check(
    configured_client, operation
):
    client, session, _ = configured_client
    client.close()
    with pytest.raises(ValueError, match="share"):
        navigation(client, operation, ".")
    with pytest.raises(RuntimeError, match="closed"):
        navigation(client, operation)
    session.send.assert_not_called()


def test_schema_listing_validates_share_before_page_request(configured_client):
    client, session, _ = configured_client
    with pytest.raises(ValueError, match="share"):
        client.list_schemas(".", None)
    session.send.assert_not_called()


@pytest.mark.parametrize(
    "operation,data",
    [
        (operation, body)
        for operation, bodies in json.loads(
            (
                Path(__file__).resolve().parents[2]
                / "test-fixtures/http/invalid-navigation-responses.json"
            ).read_text()
        ).items()
        for body in bodies
    ],
)
def test_malformed_navigation_responses_are_not_retried(
    configured_client, operation, data
):
    client, session, _ = configured_client
    session.send.return_value = response(data)
    with pytest.raises(OpenSharingError) as caught:
        navigation(client, operation)
    assert caught.value.code == "INVALID_RESPONSE"
    assert caught.value.http_status == 200
    assert caught.value.__cause__ is None
    assert "TEST_ONLY_TOKEN" not in str(caught.value)
    session.send.assert_called_once()
    session.send.return_value.close.assert_called_once_with()


def navigation(client, operation, share="Sales"):
    if operation == "getShare":
        return client.get_share(share)
    return client.list_schemas(share, PageRequest())


@pytest.mark.parametrize(
    "data",
    json.loads(
        (
            Path(__file__).resolve().parents[2]
            / "test-fixtures/http/invalid-share-responses.json"
        ).read_text()
    ),
)
def test_invalid_share_response_is_not_retried(configured_client, data):
    client, session, factory = configured_client
    session.send.return_value = response(data)
    with pytest.raises(OpenSharingError) as caught:
        client.list_shares(PageRequest())
    assert caught.value.code == "INVALID_RESPONSE"
    assert caught.value.http_status == 200
    assert caught.value.__cause__ is None
    assert "TEST_ONLY_TOKEN" not in str(caught.value)
    session.send.assert_called_once()
    session.send.return_value.close.assert_called_once_with()


def assert_safe_client_error(error):
    assert (error.code, error.field, error.http_status, error.server_error_code) == (
        "CLIENT_ERROR",
        None,
        None,
        None,
    )
    assert error.message == str(error)
    assert error.__cause__ is None
    assert "TEST_ONLY_TOKEN" not in "".join(
        traceback.format_exception(type(error), error, error.__traceback__)
    )
