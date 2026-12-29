import json
import time
from dataclasses import replace
from urllib.parse import urlsplit
from uuid import uuid4

import pytest

from opensharing import (
    AssetType,
    OpenSharingClient,
    OpenSharingError,
    PageRequest,
    Schema,
    Share,
    Table,
    Volume,
)

PROTOCOL = "/sdk-tests/open-sharing"


@pytest.fixture
def shared_assets(reference_server, tmp_path):
    base, provider = reference_server
    api = base + "/api/1.0/opensharing/provider"
    headers = {"Authorization": "Bearer alice-token"}
    prefix = "python-" + uuid4().hex
    shares = []
    for suffix in ("a", "b", "hidden"):
        name = prefix + "-" + suffix
        created = provider.post(
            api + "/shares",
            headers=headers,
            timeout=10,
            json={
                "name": name,
                "displayName": "Display " + name,
                "comment": "Shared data",
                "properties": {"team": "research", "region": "EU"},
            },
        )
        assert created.status_code == 201
        shares.append(
            Share(
                name,
                created.json()["id"],
                "Display " + name,
                "Shared data",
                {"team": "research", "region": "EU"},
            )
        )
    hidden = shares[2].name
    shares = tuple(shares[:2])
    recipient_name = prefix + "-recipient"
    created = provider.post(
        api + "/recipients",
        headers=headers,
        timeout=10,
        json={
            "name": recipient_name,
            "authenticationType": "TOKEN",
            "tokenExpirationDays": 30,
        },
    )
    assert created.status_code == 201
    activated = provider.get(created.json()["activationUrl"], timeout=10)
    assert activated.status_code == 200
    profile = activated.json()
    for share in shares:
        granted = provider.patch(
            api + f"/shares/{share.name}/permissions",
            headers=headers,
            timeout=10,
            json={"changes": [{"recipientName": recipient_name, "add": ["SELECT"]}]},
        )
        assert granted.status_code == 200
    path = tmp_path / "recipient.share"
    path.write_text(json.dumps(profile), encoding="utf-8")
    return path, profile, shares, hidden


def test_discovers_only_granted_shares(shared_assets):
    path, _profile, shares, _hidden = shared_assets
    with OpenSharingClient.from_profile(path) as client:
        page = client.list_shares(PageRequest())
        assert [share.name for share in page.items] == [share.name for share in shares]
        assert page.next_page_token is None


def test_preserves_share_metadata(shared_assets):
    path, _profile, shares, _hidden = shared_assets
    with OpenSharingClient.from_profile(path) as client:
        assert client.list_shares(PageRequest()).items == shares


def test_paginates_without_repeating_shares(shared_assets):
    path, _profile, shares, _hidden = shared_assets
    with OpenSharingClient.from_profile(path) as client:
        first = client.list_shares(PageRequest(max_results=1))
        assert first.items == (shares[0],)
        assert first.next_page_token
        second = client.list_shares(
            PageRequest(max_results=1, page_token=first.next_page_token)
        )
        assert second.items == (shares[1],)
        assert second.next_page_token is None


def test_zero_page_size_retains_continuation(shared_assets):
    path, _profile, shares, _hidden = shared_assets
    with OpenSharingClient.from_profile(path) as client:
        empty = client.list_shares(PageRequest(max_results=0))
        assert empty.items == ()
        assert empty.next_page_token
        resumed = client.list_shares(PageRequest(page_token=empty.next_page_token))
        assert resumed.items == shares
        assert resumed.next_page_token is None


def test_invalid_page_token_retains_http_400(shared_assets):
    path, _profile, _shares, _hidden = shared_assets
    with OpenSharingClient.from_profile(path) as client:
        with pytest.raises(OpenSharingError) as malformed:
            client.list_shares(PageRequest(page_token="not-a-token"))
        assert_server_error(malformed.value, 400, "INVALID_PARAMETER_VALUE")


def test_invalid_bearer_token_retains_http_401(shared_assets):
    path, profile, _shares, _hidden = shared_assets
    profile["bearerToken"] = "INVALID_TEST_TOKEN"
    profile["expirationTime"] = "unrecognized"
    path.write_text(json.dumps(profile), encoding="utf-8")
    with OpenSharingClient.from_profile(path) as client:
        with pytest.raises(OpenSharingError) as unauthorized:
            client.list_shares(PageRequest())
        assert_server_error(unauthorized.value, 401, "UNAUTHENTICATED")
        assert "INVALID_TEST_TOKEN" not in str(unauthorized.value)


def test_retains_configured_endpoint_path_prefix(shared_assets):
    path, profile, shares, _hidden = shared_assets
    assert urlsplit(profile["endpoint"]).path == PROTOCOL
    with OpenSharingClient.from_profile(path) as client:
        assert client.list_shares(PageRequest()).items == shares


@pytest.mark.parametrize("value", ["2000-01-01", "2000-01-01T12:00Z", "unrecognized"])
def test_unrecognized_expiration_leaves_authentication_to_server(shared_assets, value):
    path, profile, shares, _hidden = shared_assets
    profile["expirationTime"] = value
    path.write_text(json.dumps(profile), encoding="utf-8")
    with OpenSharingClient.from_profile(path) as client:
        assert client.list_shares(PageRequest()).items == shares


def test_gets_complete_share_metadata_with_case_insensitive_lookup(shared_assets):
    path, _profile, shares, _hidden = shared_assets
    with OpenSharingClient.from_profile(path) as client:
        assert client.get_share(shares[0].name.upper()) == shares[0]


@pytest.mark.parametrize("missing", [False, True])
def test_get_share_preserves_missing_and_ungranted_errors(shared_assets, missing):
    path, _profile, _shares, hidden = shared_assets
    name = hidden + ("-missing" if missing else "")
    with OpenSharingClient.from_profile(path) as client:
        with pytest.raises(OpenSharingError) as caught:
            client.get_share(name)
        assert_server_error(caught.value, 404, "RESOURCE_DOES_NOT_EXIST")
        assert caught.value.message == f"share '{name}' does not exist"


@pytest.fixture
def schema_assets(shared_assets, reference_server):
    _path, _profile, shares, _hidden = shared_assets
    base, provider = reference_server
    updated = provider.patch(
        base + f"/api/1.0/opensharing/provider/shares/{shares[0].name}",
        headers={"Authorization": "Bearer alice-token"},
        timeout=10,
        json={
            "updates": [
                {
                    "action": "ADD",
                    "dataObject": {"name": source, "type": "TABLE", "sharedAs": alias},
                }
                for source, alias in [
                    ("main.sales.table1", "alpha.one"),
                    ("main.sales.orders", "alpha.two"),
                    ("main.hr.salaries", "beta.one"),
                ]
            ]
        },
    )
    assert updated.status_code == 200
    return shared_assets, (
        Schema("alpha", shares[0].name),
        Schema("beta", shares[0].name),
    )


def test_lists_distinct_exposed_schema_aliases(schema_assets):
    (path, _profile, shares, _hidden), expected = schema_assets
    with OpenSharingClient.from_profile(path) as client:
        page = client.list_schemas(shares[0].name.upper(), PageRequest())
        assert page.items == expected
        assert page.next_page_token is None


def test_paginates_schemas(schema_assets):
    (path, _profile, shares, _hidden), expected = schema_assets
    with OpenSharingClient.from_profile(path) as client:
        first = client.list_schemas(shares[0].name, PageRequest(max_results=1))
        assert first.items == expected[:1]
        assert first.next_page_token
        second = client.list_schemas(
            shares[0].name, PageRequest(max_results=1, page_token=first.next_page_token)
        )
        assert second.items == expected[1:]
        assert second.next_page_token is None


def test_zero_schema_page_size_retains_continuation(schema_assets):
    (path, _profile, shares, _hidden), expected = schema_assets
    with OpenSharingClient.from_profile(path) as client:
        empty = client.list_schemas(shares[0].name, PageRequest(max_results=0))
        assert empty.items == ()
        assert empty.next_page_token
        resumed = client.list_schemas(
            shares[0].name, PageRequest(page_token=empty.next_page_token)
        )
        assert resumed.items == expected
        assert resumed.next_page_token is None


def test_lists_no_schemas_in_an_empty_granted_share(shared_assets):
    path, _profile, shares, _hidden = shared_assets
    with OpenSharingClient.from_profile(path) as client:
        page = client.list_schemas(shares[1].name, PageRequest())
        assert page.items == ()
        assert page.next_page_token is None


@pytest.mark.parametrize("missing", [False, True])
def test_list_schemas_preserves_missing_and_ungranted_errors(shared_assets, missing):
    path, _profile, _shares, hidden = shared_assets
    name = hidden + ("-missing" if missing else "")
    with OpenSharingClient.from_profile(path) as client:
        with pytest.raises(OpenSharingError) as caught:
            client.list_schemas(name, PageRequest())
        assert_server_error(caught.value, 404, "RESOURCE_DOES_NOT_EXIST")
        assert caught.value.message == f"share '{name}' does not exist"


def test_list_schemas_preserves_invalid_token_error(shared_assets):
    path, _profile, shares, _hidden = shared_assets
    with OpenSharingClient.from_profile(path) as client:
        with pytest.raises(OpenSharingError) as caught:
            client.list_schemas(shares[0].name, PageRequest(page_token="not-a-token"))
        assert_server_error(caught.value, 400, "INVALID_PARAMETER_VALUE")


def test_navigation_preserves_invalid_bearer_error(shared_assets):
    path, profile, shares, _hidden = shared_assets
    profile["bearerToken"] = "INVALID_TEST_TOKEN"
    path.write_text(json.dumps(profile), encoding="utf-8")
    with OpenSharingClient.from_profile(path) as client:
        with pytest.raises(OpenSharingError) as share_error:
            client.get_share(shares[0].name)
        assert_server_error(share_error.value, 401, "UNAUTHENTICATED")
        with pytest.raises(OpenSharingError) as schema_error:
            client.list_schemas(shares[0].name, PageRequest())
        assert_server_error(schema_error.value, 401, "UNAUTHENTICATED")


@pytest.fixture
def discovery_assets(shared_assets, reference_server, shared_fixtures):
    path, _profile, shares, _hidden = shared_assets
    base, provider = reference_server
    entries = json.loads((shared_fixtures / "integration/assets.json").read_text())
    result = provider.patch(
        base + f"/api/1.0/opensharing/provider/shares/{shares[0].name}",
        headers={"Authorization": "Bearer alice-token"},
        timeout=10,
        json={
            "updates": [
                {
                    "action": "ADD",
                    "dataObject": {
                        "name": e["source"],
                        "type": e["type"],
                        "sharedAs": e["schema"] + "." + e["name"],
                    },
                }
                for e in reversed(entries)
            ]
        },
    )
    assert result.status_code == 200
    expected = {kind: [] for kind in AssetType}
    for e in entries:
        kind = AssetType[e["type"]]
        common = dict(
            name=e["name"],
            share=shares[0].name,
            schema=e["schema"],
            share_id=shares[0].id,
            id=e["source"],
        )
        value = (
            Table(
                **common,
                location=e["location"],
                access_modes=tuple(e["accessModes"]),
                format=tuple(e["format"]),
            )
            if kind is AssetType.TABLE
            else Volume(**common, storage_location=e["storageLocation"])
        )
        expected[kind].append(value)
    return path, shares, expected


@pytest.mark.parametrize("asset_type", list(AssetType))
def test_lists_assets_within_requested_schema_and_type(discovery_assets, asset_type):
    path, shares, expected = discovery_assets
    with OpenSharingClient.from_profile(path) as client:
        page = client.list_assets(
            asset_type, shares[0].name.upper(), "RAW", PageRequest()
        )
        assert page.items == tuple(a for a in expected[asset_type] if a.schema == "raw")
        assert page.next_page_token is None


@pytest.mark.parametrize("asset_type", list(AssetType))
def test_lists_one_page_across_schemas_and_resumes(discovery_assets, asset_type):
    path, shares, expected = discovery_assets
    with OpenSharingClient.from_profile(path) as client:
        first = client.list_all_assets(
            asset_type, shares[0].name, PageRequest(max_results=2)
        )
        assert first.items == tuple(expected[asset_type][:2])
        assert first.next_page_token
        second = client.list_all_assets(
            asset_type, shares[0].name, PageRequest(page_token=first.next_page_token)
        )
        assert second.items == tuple(expected[asset_type][2:])
        assert second.next_page_token is None


@pytest.mark.parametrize("asset_type", list(AssetType))
def test_zero_asset_page_size_retains_scoped_and_share_continuation(
    discovery_assets, asset_type
):
    path, shares, expected = discovery_assets
    with OpenSharingClient.from_profile(path) as client:
        for all_schemas in [False, True]:

            def fetch(page):
                return (
                    client.list_all_assets(asset_type, shares[0].name, page)
                    if all_schemas
                    else client.list_assets(asset_type, shares[0].name, "raw", page)
                )

            first = fetch(PageRequest(max_results=0))
            assert first.items == () and first.next_page_token
            resumed = fetch(PageRequest(page_token=first.next_page_token))
            assert resumed.items == tuple(
                expected[asset_type]
                if all_schemas
                else [a for a in expected[asset_type] if a.schema == "raw"]
            )
            assert resumed.next_page_token is None


@pytest.mark.parametrize("asset_type", list(AssetType))
def test_gets_requested_asset_type_under_same_alias(discovery_assets, asset_type):
    path, shares, expected = discovery_assets
    listed = next(a for a in expected[asset_type] if a.name == "orders")
    if isinstance(listed, Table):
        listed = replace(listed, location=None, access_modes=None)
    with OpenSharingClient.from_profile(path) as client:
        assert (
            client.get_asset(asset_type, shares[0].name.upper(), "RAW", "ORDERS")
            == listed
        )


def test_gets_iceberg_metadata_without_inventing_listing_fields(discovery_assets):
    path, shares, _expected = discovery_assets
    with OpenSharingClient.from_profile(path) as client:
        assert client.get_asset(
            AssetType.TABLE, shares[0].name, "raw", "trips"
        ) == Table(
            "trips",
            shares[0].name,
            "raw",
            None,
            shares[0].id,
            "main.lake.trips",
            format=("iceberg",),
        )


def test_schema_with_only_tables_has_empty_volume_page(discovery_assets):
    path, shares, _expected = discovery_assets
    with OpenSharingClient.from_profile(path) as client:
        page = client.list_assets(
            AssetType.VOLUME, shares[0].name, "tableonly", PageRequest()
        )
        assert page.items == () and page.next_page_token is None


@pytest.mark.parametrize("asset_type", list(AssetType))
@pytest.mark.parametrize("operation", ["list", "all", "get"])
def test_asset_errors_preserve_server_status_and_message(
    shared_assets, asset_type, operation
):
    path, _profile, shares, hidden = shared_assets
    share = shares[0].name
    with OpenSharingClient.from_profile(path) as client:
        with pytest.raises(OpenSharingError) as caught:
            if operation == "list":
                client.list_assets(asset_type, share, "missing", PageRequest())
            elif operation == "all":
                client.list_all_assets(asset_type, hidden, PageRequest())
            else:
                client.get_asset(asset_type, share, "raw", "missing")
        assert_server_error(caught.value, 404, "RESOURCE_DOES_NOT_EXIST")
        expected = (
            f"share '{hidden}' does not exist"
            if operation == "all"
            else (
                f"schema 'missing' does not exist in share '{share}'"
                if operation == "list"
                else f"{'table' if asset_type is AssetType.TABLE else 'volume'} 'raw.missing' does not exist in share '{share}'"
            )
        )
        assert caught.value.message == expected


@pytest.mark.parametrize("asset_type", list(AssetType))
def test_invalid_asset_page_token_preserves_http_400(shared_assets, asset_type):
    path, _profile, shares, _hidden = shared_assets
    with OpenSharingClient.from_profile(path) as client:
        with pytest.raises(OpenSharingError) as caught:
            client.list_all_assets(
                asset_type, shares[0].name, PageRequest(page_token="not-a-token")
            )
        assert_server_error(caught.value, 400, "INVALID_PARAMETER_VALUE")


@pytest.mark.parametrize("name", ["landing", "orders"])
def test_discovers_volume_and_obtains_scoped_credentials(discovery_assets, name):
    path, shares, _expected = discovery_assets
    with OpenSharingClient.from_profile(path) as client:
        listed = next(
            asset
            for asset in client.list_assets(
                AssetType.VOLUME, shares[0].name, "raw", PageRequest()
            ).items
            if asset.name == name
        )
        volume = client.volume(listed)
        credentials = volume.generate_temporary_volume_credentials()
        assert credentials.location == listed.storage_location
        aws = credentials.aws_temp_credentials
        assert aws is not None
        assert aws.access_key_id and aws.secret_access_key and aws.session_token
        assert (
            aws.s3_endpoint is None
            and aws.s3_region is None
            and aws.s3_path_style_access is None
        )
        assert credentials.azure_user_delegation_sas is None
        assert (
            credentials.gcp_oauth_token is None and credentials.r2_credentials is None
        )
        assert credentials.expiration_time > time.time_ns() // 1_000_000
        assert (
            volume.generate_temporary_volume_credentials().aws_temp_credentials != aws
        )


@pytest.mark.parametrize("scenario", ["missing", "ungranted", "wrong_type"])
def test_volume_credentials_preserve_not_found_errors(
    discovery_assets, shared_assets, scenario
):
    path, shares, _expected = discovery_assets
    _path, _profile, _shares, hidden = shared_assets
    share = hidden if scenario == "ungranted" else shares[0].name
    name = "trips" if scenario == "wrong_type" else "missing"
    with OpenSharingClient.from_profile(path) as client:
        volume = client.volume(Volume(name, share, "raw", "s3://unused/"))
        with pytest.raises(OpenSharingError) as caught:
            volume.generate_temporary_volume_credentials()
        assert_server_error(caught.value, 404, "RESOURCE_DOES_NOT_EXIST")
        assert caught.value.message == (
            f"share '{share}' does not exist"
            if scenario == "ungranted"
            else f"volume 'raw.{name}' does not exist in share '{share}'"
        )


def test_volume_credentials_preserve_invalid_bearer_error(
    discovery_assets, shared_assets
):
    path, shares, _expected = discovery_assets
    _path, profile, _shares, _hidden = shared_assets
    profile["bearerToken"] = "INVALID_TEST_TOKEN"
    path.write_text(json.dumps(profile), encoding="utf-8")
    with OpenSharingClient.from_profile(path) as client:
        volume = client.volume(Volume("landing", shares[0].name, "raw", "unused"))
        with pytest.raises(OpenSharingError) as caught:
            volume.generate_temporary_volume_credentials()
        assert_server_error(caught.value, 401, "UNAUTHENTICATED")
        assert "INVALID_TEST_TOKEN" not in str(caught.value)


def assert_server_error(error, status, server_code):
    assert (error.code, error.field, error.http_status, error.server_error_code) == (
        "SERVER_ERROR",
        None,
        status,
        server_code,
    )
    assert error.message == str(error)
    assert error.message.strip()
    assert error.__cause__ is None
