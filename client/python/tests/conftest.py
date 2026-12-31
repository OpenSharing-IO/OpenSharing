import os
from pathlib import Path
import shutil
import socket
import subprocess
import time

import pytest
import requests
from unittest.mock import Mock

from opensharing import OpenSharingClient
from opensharing._internal.transport import Transport


@pytest.fixture
def shared_fixtures():
    return Path(__file__).resolve().parents[2] / "test-fixtures"


@pytest.fixture
def configured_client(shared_fixtures, monkeypatch):
    session = requests.Session()
    real_close = session.close
    response = requests.Response()
    response.status_code = 200
    response._content = b'{"items":[]}'
    response._content_consumed = True
    response.close = Mock(wraps=response.close)
    session.send = Mock(return_value=response)
    session.close = Mock(wraps=real_close)
    factory = Mock(return_value=session)
    monkeypatch.setattr(
        "opensharing._internal.rest_client.Transport",
        lambda profile, options: Transport(profile, options, session_factory=factory),
    )
    client = OpenSharingClient.from_profile(shared_fixtures / "profiles/basic.json")
    try:
        yield client, session, factory
    finally:
        real_close()


@pytest.fixture(scope="session")
def reference_server(tmp_path_factory):
    with requests.Session() as provider:
        provider.trust_env = False
        external = os.environ.get("OPENSHARING_SERVER_URL", "").strip()
        if external:
            base = external.rstrip("/")
            wait_for_reference_server(base, provider)
            yield base, provider
            return
        root = Path(__file__).resolve().parents[3]
        jars = list(
            (root / "server/opensharing-server/target").glob(
                "opensharing-server-*-exec.jar"
            )
        )
        configured = os.environ.get("OPENSHARING_SERVER_JAR")
        if not configured and len(jars) != 1:
            pytest.fail(
                "Build the reference server first, or set OPENSHARING_SERVER_JAR."
            )
        jar = Path(configured).resolve() if configured else jars[0]
        java = shutil.which("java")
        assert java, "Java 17+ is required for reference-server tests."
        with socket.socket() as port_socket:
            port_socket.bind(("127.0.0.1", 0))
            port = port_socket.getsockname()[1]
        base = f"http://127.0.0.1:{port}"
        directory = tmp_path_factory.mktemp("reference-server")
        log_path = directory / "server.log"
        with log_path.open("wb") as log:
            process = subprocess.Popen(
                [
                    java,
                    "-Xmx768m",
                    f"-Dserver.port={port}",
                    f"-Dserver.public-url={base}",
                    "-Dprotocol.base-path=/sdk-tests/open-sharing",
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
                wait_for_reference_server(base, provider, process, log_path)
                yield base, provider
            finally:
                process.terminate()
                try:
                    process.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=5)


def wait_for_reference_server(base, provider, process=None, log_path=None):
    diagnostic = log_path if log_path is not None else base
    deadline = time.monotonic() + 60
    while True:
        if process is not None and process.poll() is not None:
            pytest.fail(f"Reference server exited; inspect {diagnostic}.")
        try:
            if provider.get(base + "/", timeout=0.5).status_code == 404:
                return
        except (requests.ConnectionError, requests.Timeout):
            pass
        if time.monotonic() >= deadline:
            pytest.fail(f"Reference server did not become ready; inspect {diagnostic}.")
        time.sleep(0.1)
