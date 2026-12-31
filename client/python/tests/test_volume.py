import json
from dataclasses import replace
from pathlib import Path
from unittest.mock import Mock, call
from urllib.parse import urlsplit

import pytest
import requests

from opensharing import (
    AwsTempCredentials,
    AzureUserDelegationSas,
    GcpOauthToken,
    OpenSharingError,
    R2Credentials,
    Table,
    TemporaryCredentials,
    Volume,
)

FIXTURES = Path(__file__).resolve().parents[2] / "test-fixtures/http"
VOLUME = Volume("a+b", "S;é", "R%2F", "old-location")
CREDENTIALS = json.loads((FIXTURES / "credentials.json").read_text())
EXPECTED = {
    "AWS": TemporaryCredentials(
        "s3://bucket/root/",
        1900000000123,
        aws_temp_credentials=AwsTempCredentials(
            "TEST_SECRET_ACCESS", "TEST_SECRET_KEY", "TEST_SECRET_SESSION"
        ),
    ),
    "AWS_REGION": TemporaryCredentials(
        "s3://bucket/root/",
        1900000000123,
        aws_temp_credentials=AwsTempCredentials(
            "TEST_SECRET_ACCESS",
            "TEST_SECRET_KEY",
            "TEST_SECRET_SESSION",
            s3_region="us-west-2",
        ),
    ),
    "S3_COMPAT": TemporaryCredentials(
        "s3://bucket/root/",
        2**63 - 1,
        aws_temp_credentials=AwsTempCredentials(
            "TEST_SECRET_ACCESS",
            "TEST_SECRET_KEY",
            "TEST_SECRET_SESSION",
            "https://storage.example",
            "region-1",
            False,
        ),
    ),
    "AZURE": TemporaryCredentials(
        "abfss://container@account.dfs.core.windows.net/root/",
        0,
        azure_user_delegation_sas=AzureUserDelegationSas("TEST_SECRET_SAS&sig=opaque"),
    ),
    "GCP": TemporaryCredentials(
        "gs://bucket/root/",
        -(2**63),
        gcp_oauth_token=GcpOauthToken("TEST_SECRET_OAUTH"),
    ),
    "R2": TemporaryCredentials(
        "r2://bucket@account.r2.cloudflarestorage.com/root/",
        1900000000123,
        r2_credentials=R2Credentials(
            "TEST_SECRET_R2_ACCESS", "TEST_SECRET_R2_KEY", "TEST_SECRET_R2_SESSION"
        ),
    ),
}


def response(status, body):
    value = requests.Response()
    value.status_code = status
    value._content = json.dumps(body).encode()
    value._content_consumed = True
    value.close = Mock(wraps=value.close)
    return value


@pytest.mark.parametrize("name", list(EXPECTED))
def test_returns_complete_credentials_and_redacts_representations(
    configured_client, name
):
    client, session, _ = configured_client
    received = response(200, CREDENTIALS[name])
    session.send.return_value = received
    actual = client.volume(VOLUME).generate_temporary_volume_credentials()
    assert actual == EXPECTED[name]
    for value in (
        actual,
        actual.aws_temp_credentials,
        actual.azure_user_delegation_sas,
        actual.gcp_oauth_token,
        actual.r2_credentials,
    ):
        if value is not None:
            assert "TEST_SECRET" not in repr(value)
            assert actual.location not in repr(value)
            assert "storage.example" not in repr(value)
    session.send.assert_called_once()
    received.close.assert_called_once()


@pytest.mark.parametrize(
    "body", json.loads((FIXTURES / "invalid-credential-responses.json").read_text())
)
def test_malformed_credentials_are_safe_and_not_retried(
    configured_client, body, monkeypatch
):
    client, session, _ = configured_client
    sleep = Mock()
    monkeypatch.setattr(client._transport, "_sleep", sleep)
    received = response(200, body)
    session.send.return_value = received
    with pytest.raises(OpenSharingError) as caught:
        client.volume(VOLUME).generate_temporary_volume_credentials()
    assert (caught.value.code, caught.value.http_status) == ("INVALID_RESPONSE", 200)
    assert caught.value.__cause__ is None
    assert "TEST_SECRET" not in str(caught.value)
    session.send.assert_called_once()
    received.close.assert_called_once()
    sleep.assert_not_called()


def test_facade_borrows_parent_and_makes_fresh_bodyless_posts(configured_client):
    client, session, factory = configured_client
    volume = client.volume(VOLUME)
    session.send.assert_not_called()
    factory.assert_called_once()
    bodies = [
        CREDENTIALS["AWS"],
        dict(CREDENTIALS["AWS"], location="new-location", expirationTime=1900000000999),
    ]
    responses = [response(200, body) for body in bodies]
    session.send.side_effect = responses
    assert volume.generate_temporary_volume_credentials() == EXPECTED["AWS"]
    assert volume.generate_temporary_volume_credentials() == replace(
        EXPECTED["AWS"], location="new-location", expiration_time=1900000000999
    )
    assert session.send.call_count == 2
    for entry in session.send.call_args_list:
        sent = entry.args[0]
        assert (
            urlsplit(sent.url).path
            == "/open-sharing/shares/S%3B%C3%A9/schemas/R%252F/volumes/a%2Bb/temporary-volume-credentials"
        )
        assert urlsplit(sent.url).query == ""
        assert sent.method == "POST" and sent.body is None
        assert sent.headers["Authorization"] == "Bearer TEST_ONLY_TOKEN"
    for received in responses:
        received.close.assert_called_once()
    session.close.assert_not_called()
    client.close()
    with pytest.raises(RuntimeError, match="closed"):
        volume.generate_temporary_volume_credentials()
    assert session.send.call_count == 2
    session.close.assert_called_once()


def test_validates_volume_then_identifiers_before_closed_state_without_dispatch(
    configured_client,
):
    client, session, _ = configured_client
    client.close()
    for invalid in [None, "volume", Table("a", "s", "r")]:
        with pytest.raises(TypeError, match="volume"):
            client.volume(invalid)
    for bad, error in [
        (None, TypeError),
        ("", ValueError),
        (".", ValueError),
        ("..", ValueError),
    ]:
        for field in ["share", "schema", "name"]:
            with pytest.raises(error, match=field):
                client.volume(replace(VOLUME, **{field: bad}))
    with pytest.raises(RuntimeError, match="closed"):
        client.volume(VOLUME)
    session.send.assert_not_called()


@pytest.mark.parametrize(
    "failure,retry",
    [
        (429, True),
        (503, True),
        ("reset", True),
        (401, False),
        (403, False),
        (404, False),
        ("refused", False),
        ("tls", False),
    ],
)
@pytest.mark.parametrize("recover", [True, False])
def test_credential_posts_reuse_bounded_retries_and_exclusions(
    configured_client, monkeypatch, failure, retry, recover
):
    client, session, _ = configured_client
    sleep = Mock()
    monkeypatch.setattr(client._transport, "_sleep", sleep)
    responses = []

    def send(request, **kwargs):
        assert request.method == "POST"
        if recover and session.send.call_count == 2:
            value = response(200, CREDENTIALS["AWS"])
        elif failure == "reset":
            raise requests.ConnectionError(ConnectionResetError("reset"))
        elif failure == "refused":
            raise requests.ConnectionError(ConnectionRefusedError("refused"))
        elif failure == "tls":
            raise requests.exceptions.SSLError("TEST_SECRET_NATIVE_ERROR")
        else:
            value = response(
                failure, {"errorCode": "TEST_ERROR", "message": "Access denied"}
            )
        responses.append(value)
        return value

    session.send.side_effect = send
    volume = client.volume(VOLUME)
    if recover and retry:
        assert volume.generate_temporary_volume_credentials() == EXPECTED["AWS"]
    else:
        with pytest.raises(OpenSharingError) as caught:
            volume.generate_temporary_volume_credentials()
        network = failure in ("reset", "refused", "tls")
        assert caught.value.code == ("NETWORK_ERROR" if network else "SERVER_ERROR")
        assert caught.value.http_status == (None if network else failure)
        assert caught.value.server_error_code == (None if network else "TEST_ERROR")
        assert caught.value.__cause__ is None
        assert "TEST_SECRET" not in str(caught.value)
    assert session.send.call_count == ((2 if recover else 4) if retry else 1)
    expected_waits = (
        ([call(1)] if recover else [call(1), call(2), call(4)]) if retry else []
    )
    assert sleep.call_args_list == expected_waits
    for received in responses:
        received.close.assert_called_once()
