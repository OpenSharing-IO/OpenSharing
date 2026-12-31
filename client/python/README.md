# OpenSharing Python client

Python 3.10+. Import public types from `opensharing`.
Supports profile-based initialization, share lookup, one-page discovery of shares,
schemas, tables, and volumes, temporary volume credentials, and close for issue [#253].
Subclass the public `OpenSharingClient` abstract base class to supply a test double;
`from_profile` creates the internal REST implementation.
This API is unreleased. Independent implementations must implement new abstract
operations as they are added.

```python
from opensharing import OpenSharingClient, PageRequest

with OpenSharingClient.from_profile("recipient.share") as client:
    page = client.list_shares(PageRequest(max_results=100))
    for share in page.items:
        print(share.name)
```

To continue pagination, pass `page.next_page_token` in the next `PageRequest`.
Use `client.get_share("sales")` to fetch a share's metadata directly and
`client.list_schemas("sales", PageRequest(max_results=100))` to list its exposed
schemas. Each `Schema` contains its `name` and containing `share`. List calls
return one page; a continuation token may accompany an empty page.
Missing or inaccessible shares raise `OpenSharingError` with the server's
status and error code.

Discover tables or volumes with `list_assets(AssetType.TABLE, "sales", "raw", page_request)`
or `list_all_assets(AssetType.VOLUME, "sales", page_request)`. Both return one
`Page[Asset]`; list-all spans schemas without collecting subsequent pages.
`get_asset(asset_type, share, schema, name)` returns a `Table` or `Volume` directly.
Table metadata preserves formats, access modes, locations, and identifiers;
Volume includes its storage location. Omitted optional fields remain None.

Obtain temporary volume credentials from a discovered `Volume`:

```python
from opensharing import AssetType, OpenSharingClient, Volume

with OpenSharingClient.from_profile("recipient.share") as client:
    volume = client.get_asset(AssetType.VOLUME, "sales", "raw", "images")
    assert isinstance(volume, Volume)
    credentials = client.volume(volume).generate_temporary_volume_credentials()
    # Pass the location and provider credentials to your storage integration.
```

The volume facade shares the parent's authentication, transport, and lifecycle.
Every credential call requests a fresh set; the integration handles storage reads,
caching, and refresh using `expiration_time` (epoch milliseconds). Credential POSTs
use the same bounded retries as discovery GETs: up to four attempts with 1/2/4-second
waits for HTTP 429/5xx and eligible network failures. A lost response can cause another
credential set to be issued. Credential objects redact their string representations.

Initialization validates the local profile and creates a reusable HTTP session without connecting.
Concurrent requests share a Requests Session and rely on Requests/urllib3 connection
pooling. The SDK keeps session configuration fixed and adds no send lock. Finish
all operations before calling `close()` or leaving the `with` block; do not call
`close()` concurrently.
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
Shares and pages support copying and pickling while preserving immutable properties.
Copied or pickled SDK errors retain their diagnostic fields.
Profile syntax/validation failures use `INVALID_PROFILE`; file-access failures use `FILE_READ`.
HTTP redirects surface as request errors; the profile must contain the final endpoint.
Proxy configuration uses Requests' standard environment settings, including
`HTTPS_PROXY` and `NO_PROXY`. Set `REQUESTS_CA_BUNDLE` (or `CURL_CA_BUNDLE` as a
fallback) to select a trusted certificate bundle.
Provider requests use the profile's bearer token even when `.netrc` contains a matching login.

By default, integration tests start one reference server per run from
`server/opensharing-server/target/opensharing-server-*-exec.jar` in a separate JVM.
Set `OPENSHARING_SERVER_JAR` to select another executable JAR, or
`OPENSHARING_SERVER_URL=http://127.0.0.1:8080` to reuse a running local server;
the URL takes precedence. An external server must use the default local catalog
and provider authentication, `-Dprotocol.base-path=/sdk-tests/open-sharing`, and
a `server.public-url` matching that origin. Tests create uniquely named resources
through the provider API and stop only servers they launch. No cloud credentials
are needed.

[#253]: https://github.com/OpenSharing-IO/OpenSharing/issues/253
