import json
from urllib.parse import urlsplit
from uuid import uuid4

import pytest

from opensharing import OpenSharingClient, OpenSharingError, PageRequest, Share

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
            json={
                "changes": [{"recipientName": recipient_name, "add": ["SELECT"]}]
            },
        )
        assert granted.status_code == 200
    path = tmp_path / "recipient.share"
    path.write_text(json.dumps(profile), encoding="utf-8")
    return path, profile, shares


def test_discovers_only_granted_shares(shared_assets):
    path, _profile, shares = shared_assets
    with OpenSharingClient.from_profile(path) as client:
        page = client.list_shares(PageRequest())
        assert [share.name for share in page.items] == [share.name for share in shares]
        assert page.next_page_token is None


def test_preserves_share_metadata(shared_assets):
    path, _profile, shares = shared_assets
    with OpenSharingClient.from_profile(path) as client:
        assert client.list_shares(PageRequest()).items == shares


def test_paginates_without_repeating_shares(shared_assets):
    path, _profile, shares = shared_assets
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
    path, _profile, shares = shared_assets
    with OpenSharingClient.from_profile(path) as client:
        empty = client.list_shares(PageRequest(max_results=0))
        assert empty.items == ()
        assert empty.next_page_token
        resumed = client.list_shares(PageRequest(page_token=empty.next_page_token))
        assert resumed.items == shares
        assert resumed.next_page_token is None


def test_invalid_page_token_retains_http_400(shared_assets):
    path, _profile, _shares = shared_assets
    with OpenSharingClient.from_profile(path) as client:
        with pytest.raises(OpenSharingError) as malformed:
            client.list_shares(PageRequest(page_token="not-a-token"))
        assert_server_error(malformed.value, 400, "INVALID_PARAMETER_VALUE")


def test_invalid_bearer_token_retains_http_401(shared_assets):
    path, profile, _shares = shared_assets
    profile["bearerToken"] = "INVALID_TEST_TOKEN"
    profile["expirationTime"] = "unrecognized"
    path.write_text(json.dumps(profile), encoding="utf-8")
    with OpenSharingClient.from_profile(path) as client:
        with pytest.raises(OpenSharingError) as unauthorized:
            client.list_shares(PageRequest())
        assert_server_error(unauthorized.value, 401, "UNAUTHENTICATED")
        assert "INVALID_TEST_TOKEN" not in str(unauthorized.value)


def test_retains_configured_endpoint_path_prefix(shared_assets):
    path, profile, shares = shared_assets
    assert urlsplit(profile["endpoint"]).path == PROTOCOL
    with OpenSharingClient.from_profile(path) as client:
        assert client.list_shares(PageRequest()).items == shares


@pytest.mark.parametrize("value", ["2000-01-01", "2000-01-01T12:00Z", "unrecognized"])
def test_unrecognized_expiration_leaves_authentication_to_server(shared_assets, value):
    path, profile, shares = shared_assets
    profile["expirationTime"] = value
    path.write_text(json.dumps(profile), encoding="utf-8")
    with OpenSharingClient.from_profile(path) as client:
        assert client.list_shares(PageRequest()).items == shares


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
