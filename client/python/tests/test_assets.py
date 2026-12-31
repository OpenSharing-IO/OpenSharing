import json
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

import pytest
import requests

from opensharing import AssetType, OpenSharingError, Page, PageRequest, Table, Volume

FIXTURES = Path(__file__).resolve().parents[2] / "test-fixtures/http"
TABLES = [
    Table(
        "orders",
        "Sales",
        " raw ",
        "s3://bucket/root/",
        "share-id",
        "table-id",
        ("s3://bucket/extra/",),
        ("url", "dir", "future-mode"),
        ("delta", "iceberg", "future-format"),
    ),
    Table("legacy", "sales", "raw"),
    Table("empty", "sales", "raw", auxiliary_locations=(), format=()),
]
VOLUMES = [
    Volume("images", "Sales", " raw ", "s3://bucket/images/", "share-id", "volume-id"),
    Volume("minimal", "sales", "raw", "file:///tmp/volume"),
]


def respond(session, body):
    response = requests.Response()
    response.status_code = 200
    response._content = json.dumps(body).encode()
    response._content_consumed = True
    session.send.return_value = response


def invoke(client, asset_type, operation):
    page = PageRequest(max_results=100, page_token="a+b /?&=")
    if operation == "get":
        return client.get_asset(asset_type, "S;é", "R%2F", "a+b")
    if operation == "all":
        return client.list_all_assets(asset_type, "S;é", page)
    return client.list_assets(asset_type, "S;é", "R%2F", page)


@pytest.mark.parametrize(
    "asset_type,expected", [(AssetType.TABLE, TABLES), (AssetType.VOLUME, VOLUMES)]
)
@pytest.mark.parametrize("operation", ["list", "all", "get"])
def test_routes_and_decodes_typed_assets(
    configured_client, asset_type, expected, operation
):
    client, session, _ = configured_client
    collection = "tables" if asset_type is AssetType.TABLE else "volumes"
    body = json.loads((FIXTURES / f"{collection}.json").read_text())
    respond(session, body["items"][0] if operation == "get" else body)
    assert invoke(client, asset_type, operation) == (
        expected[0] if operation == "get" else Page(expected, "a+b /?&=")
    )
    sent = session.send.call_args.args[0]
    suffix = (
        "all-" + collection
        if operation == "all"
        else "schemas/R%252F/" + collection + ("/a%2Bb" if operation == "get" else "")
    )
    assert urlsplit(sent.url).path == "/open-sharing/shares/S%3B%C3%A9/" + suffix
    assert parse_qs(urlsplit(sent.url).query) == (
        {} if operation == "get" else {"maxResults": ["100"], "pageToken": ["a+b /?&="]}
    )
    assert sent.method == "GET" and sent.body is None
    assert sent.headers["Authorization"] == "Bearer TEST_ONLY_TOKEN"
    session.send.assert_called_once()


@pytest.mark.parametrize(
    "asset_type,body",
    [
        (AssetType[kind], body)
        for kind, bodies in json.loads(
            (FIXTURES / "invalid-asset-responses.json").read_text()
        ).items()
        for body in bodies
    ],
)
@pytest.mark.parametrize("operation", ["get", "list"])
def test_malformed_assets_are_not_retried(
    configured_client, asset_type, body, operation
):
    client, session, _ = configured_client
    respond(session, body if operation == "get" else {"items": [body]})
    with pytest.raises(OpenSharingError) as caught:
        invoke(client, asset_type, operation)
    assert caught.value.code == "INVALID_RESPONSE" and caught.value.http_status == 200
    assert caught.value.__cause__ is None
    session.send.assert_called_once()


@pytest.mark.parametrize("asset_type", list(AssetType))
@pytest.mark.parametrize(
    "body,token",
    [
        ({}, None),
        ({"items": None}, None),
        ({"items": []}, None),
        ({"items": [], "nextPageToken": "a+b /?&="}, "a+b /?&="),
    ],
)
def test_asset_pages_reuse_empty_page_and_token_rules(
    configured_client, asset_type, body, token
):
    client, session, _ = configured_client
    respond(session, body)
    assert client.list_assets(asset_type, "s", "r", PageRequest(max_results=0)) == Page(
        [], token
    )
    assert client.list_all_assets(asset_type, "s", PageRequest(max_results=0)) == Page(
        [], token
    )
    assert session.send.call_count == 2


@pytest.mark.parametrize("operation", ["list", "all", "get"])
@pytest.mark.parametrize("asset_type", [None, "TABLE", 123])
def test_rejects_non_enum_types_before_names(configured_client, operation, asset_type):
    client, session, _ = configured_client
    with pytest.raises(TypeError, match="asset_type"):
        if operation == "get":
            client.get_asset(asset_type, None, None, None)
        elif operation == "all":
            client.list_all_assets(asset_type, None, None)
        else:
            client.list_assets(asset_type, None, None, None)
    session.send.assert_not_called()


def test_validates_names_pagination_and_closed_state_in_order(configured_client):
    client, session, _ = configured_client
    for bad, error in [
        (None, TypeError),
        ("", ValueError),
        (".", ValueError),
        ("..", ValueError),
    ]:
        for args, field in [
            ((bad, "r", "a"), "share"),
            (("s", bad, "a"), "schema"),
            (("s", "r", bad), "name"),
        ]:
            with pytest.raises(error, match=field):
                client.get_asset(AssetType.TABLE, *args)
    with pytest.raises(TypeError, match="page_request"):
        client.list_assets(AssetType.TABLE, "s", "r", None)
    with pytest.raises(ValueError, match="max_results"):
        client.list_all_assets(AssetType.TABLE, "s", PageRequest(max_results=-1))
    client.close()
    with pytest.raises(ValueError, match="schema"):
        client.list_assets(AssetType.TABLE, "s", ".", None)
    for op in ["get", "list", "all"]:
        with pytest.raises(RuntimeError, match="closed"):
            invoke(client, AssetType.TABLE, op)
    session.send.assert_not_called()


def test_asset_constructors_share_location_and_identifier_order():
    args = ("a", "s", "r", "s3://bucket/root/", "share-id", "asset-id")
    table, volume = Table(*args), Volume(*args)
    assert (table.location, table.share_id, table.id) == (
        volume.storage_location,
        volume.share_id,
        volume.id,
    )


def test_table_snapshots_optional_arrays_without_inventing_defaults():
    values = ["future"]
    table = Table(
        "t", "s", "r", auxiliary_locations=values, access_modes=values, format=values
    )
    values.clear()
    assert (
        table.auxiliary_locations == table.access_modes == table.format == ("future",)
    )
