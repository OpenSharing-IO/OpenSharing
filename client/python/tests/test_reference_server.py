import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import time

import pytest
import requests

from opensharing import OpenSharingClient, OpenSharingError, PageRequest

pytestmark = pytest.mark.reference_server


@pytest.fixture(scope="module")
def reference_server(tmp_path_factory):
    root = Path(__file__).resolve().parents[3]
    jars = list(
        (root / "server/opensharing-server/target").glob(
            "opensharing-server-*-exec.jar"
        )
    )
    configured = os.environ.get("OPENSHARING_SERVER_JAR")
    if not configured and len(jars) != 1:
        pytest.fail("Build the reference server first, or set OPENSHARING_SERVER_JAR.")
    jar = Path(configured).resolve() if configured else jars[0]
    java = shutil.which("java")
    assert java, "Java 17+ is required for reference-server tests."
    with socket.socket() as port_socket:
        port_socket.bind(("127.0.0.1", 0))
        port = port_socket.getsockname()[1]
    base = f"http://127.0.0.1:{port}"
    directory = tmp_path_factory.mktemp("reference-server")
    log_path = directory / "server.log"
    with log_path.open("wb") as log, requests.Session() as provider:
        provider.trust_env = False
        process = subprocess.Popen(
            [
                java,
                "-Xmx768m",
                f"-Dserver.port={port}",
                f"-Dserver.public-url={base}",
                "-Dhibernate.connection.url=jdbc:h2:mem:sdk;DB_CLOSE_DELAY=-1",
                "-Dhibernate.connection.driver_class=org.h2.Driver",
                "-Dhibernate.connection.username=sa",
                "-Dhibernate.connection.password=",
                "-Dcom.linecorp.armeria.numCommonWorkers=2",
                "-jar",
                str(jar),
            ],
            cwd=directory,
            stdout=log,
            stderr=subprocess.STDOUT,
        )
        try:
            deadline = time.monotonic() + 60
            while True:
                if process.poll() is not None:
                    pytest.fail(f"Reference server exited; inspect {log_path}.")
                try:
                    if provider.get(base + "/", timeout=0.5).status_code == 404:
                        break
                except (requests.ConnectionError, requests.Timeout):
                    pass
                if time.monotonic() >= deadline:
                    pytest.fail(f"Reference server did not start; inspect {log_path}.")
                time.sleep(0.1)
            yield base, provider
        finally:
            process.terminate()
            try:
                process.wait(timeout=15)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)


def test_generated_profile_discovers_only_granted_shares_and_paginates(
    reference_server, tmp_path
):
    base, provider = reference_server
    api = base + "/api/1.0/opensharing/provider"
    headers = {"Authorization": "Bearer alice-token"}
    for name in ("python-a", "python-b", "python-hidden"):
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
    created = provider.post(
        api + "/recipients",
        headers=headers,
        timeout=10,
        json={
            "name": "python-recipient",
            "authenticationType": "TOKEN",
            "tokenExpirationDays": 30,
        },
    )
    assert created.status_code == 201
    activated = provider.get(created.json()["activationUrl"], timeout=10)
    assert activated.status_code == 200
    profile = activated.json()
    for name in ("python-a", "python-b"):
        granted = provider.patch(
            api + f"/shares/{name}/permissions",
            headers=headers,
            timeout=10,
            json={
                "changes": [{"recipientName": "python-recipient", "add": ["SELECT"]}]
            },
        )
        assert granted.status_code == 200
    path = tmp_path / "recipient.share"
    path.write_text(json.dumps(profile), encoding="utf-8")
    with OpenSharingClient.from_profile(path) as client:
        empty = client.list_shares(PageRequest(max_results=0))
        assert empty.items == ()
        assert empty.next_page_token
        first = client.list_shares(
            PageRequest(max_results=1, page_token=empty.next_page_token)
        )
        second = client.list_shares(
            PageRequest(max_results=1, page_token=first.next_page_token)
        )
        assert [first.items[0].name, second.items[0].name] == ["python-a", "python-b"]
        assert second.next_page_token is None
        assert first.items[0].id
        assert first.items[0].display_name == "Display python-a"
        assert first.items[0].comment == "Shared data"
        assert first.items[0].properties == {"team": "research", "region": "EU"}
        with pytest.raises(OpenSharingError) as malformed:
            client.list_shares(PageRequest(page_token="not-a-token"))
        assert (
            malformed.value.code,
            malformed.value.http_status,
            malformed.value.server_error_code,
        ) == ("SERVER_ERROR", 400, "INVALID_PARAMETER_VALUE")
    profile["bearerToken"] = "INVALID_TEST_TOKEN"
    path.write_text(json.dumps(profile), encoding="utf-8")
    with OpenSharingClient.from_profile(path) as client:
        with pytest.raises(OpenSharingError) as unauthorized:
            client.list_shares(PageRequest())
        assert (
            unauthorized.value.code,
            unauthorized.value.http_status,
            unauthorized.value.server_error_code,
        ) == ("SERVER_ERROR", 401, "UNAUTHENTICATED")
