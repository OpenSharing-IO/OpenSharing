# OpenSharing Python client

Python 3.10+. Import public types from `opensharing`.
Supports profile-based initialization, one-page share discovery, and close for issue [#253].
Subclass the public `OpenSharingClient` abstract base class to supply a test double;
`from_profile` creates the internal REST implementation.

```python
from opensharing import OpenSharingClient, PageRequest

with OpenSharingClient.from_profile("recipient.share") as client:
    page = client.list_shares(PageRequest(max_results=100))
    for share in page.items:
        print(share.name)
```

To continue pagination, pass `page.next_page_token` in the next `PageRequest`.
Initialization validates the local profile and creates a reusable HTTP session without connecting.
Requests may run concurrently. Finish all operations before calling `close()` or
leaving the `with` block; do not call `close()` concurrently.
Calls after close raise `RuntimeError`.

From this directory, with Java 17+ and Maven available:

```sh
python -m pip install -e '.[test]'
mvn -B -ntp -f ../../server/pom.xml -pl opensharing-server -am -DskipTests package
python -m pytest
python -m pip wheel --no-deps --wheel-dir dist .
```

Timeouts are integer seconds: connect defaults to 10, read inactivity to 120.
Both accept values from 1 through 2147483.
Invalid caller arguments raise `TypeError` or `ValueError`;
profile and request failures use `OpenSharingError`.
Profile syntax/validation failures use `INVALID_PROFILE`; file-access failures use `FILE_READ`.
HTTP redirects surface as request errors; the profile must contain the final endpoint.
Proxy configuration uses Requests' standard environment settings, including
`HTTPS_PROXY` and `NO_PROXY`. Set `REQUESTS_CA_BUNDLE` (or `CURL_CA_BUNDLE` as a
fallback) to select a trusted certificate bundle.
Provider requests use the profile's bearer token even when `.netrc` contains a matching login.

Tests cover timeout validation, immutable model snapshots,
SDK error accessors, property iteration order, share hashing, and profile-token secrecy.

Set `OPENSHARING_SERVER_JAR` when the JAR is in another checkout. Tests start an isolated local
server, activate a recipient profile, and verify granted shares, pagination, metadata, and errors.
CI runs the complete suite against the installed wheel on Python 3.10 and 3.14.
Both versions consume the same server JAR artifact used by the Java job.

Integration tests start one server lazily per test run and share it across test
modules. Set `OPENSHARING_SERVER_URL=http://127.0.0.1:8080` to reuse a running
local reference server instead of starting the JAR. It must use the default local
catalog/provider authentication, `-Dprotocol.base-path=/sdk-tests/open-sharing`,
and a `server.public-url` matching that origin. The URL takes precedence over
`OPENSHARING_SERVER_JAR`. Tests create uniquely named data and leave an external
server running; they stop servers they launch.

[#253]: https://github.com/OpenSharing-IO/OpenSharing/issues/253
