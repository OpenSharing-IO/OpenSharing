from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from queue import Queue
from threading import Thread
from urllib.parse import parse_qs, urlsplit

import pytest

from opensharing import ClientOptions
from opensharing._internal.profile import Profile
from opensharing._internal.transport import Transport


@pytest.mark.parametrize("token", [None, "a+b /?&=", "a%2Bb"])
def test_actual_request_preserves_prefix_segments_and_query(token):
    received = Queue()

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            received.put(
                (
                    self.path,
                    self.headers,
                    self.rfile.read(int(self.headers.get("Content-Length", 0))),
                )
            )
            self.send_response(200)
            self.end_headers()
            self.wfile.write(b"{}")

        def log_message(self, *args):
            pass

    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            profile = Profile(
                1,
                f"http://127.0.0.1:{server.server_port}/open%2f%73haring//v1",
                "TEST_ONLY_TOKEN",
            )
            query = {} if token is None else {"maxResults": 0, "pageToken": token}
            transport = Transport(profile, ClientOptions())
            try:
                assert (
                    transport.get(["shares", "a/b %"], query, lambda data: data) == {}
                )
            finally:
                transport.close()
            target, headers, body = received.get(timeout=5)
            parts = urlsplit(target)
            assert (
                parts.path.replace("%2f", "%2F")
                == "/open%2F%73haring//v1/shares/a%2Fb%20%25"
            )
            assert parse_qs(parts.query) == (
                {} if token is None else {"maxResults": ["0"], "pageToken": [token]}
            )
            assert parts.fragment == ""
            assert headers["Authorization"] == "Bearer TEST_ONLY_TOKEN"
            assert body == b""
        finally:
            server.shutdown()
            thread.join(timeout=5)
