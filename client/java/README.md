# OpenSharing Java client

Java 17, Maven 3.9+. Public types are in `io.opensharing.client`.
Supports profile-based initialization, share lookup, one-page discovery of shares,
schemas, tables, and volumes, temporary volume credentials, and close for issue [#253].
Implement the public `OpenSharingClient` interface to supply a test double;
`fromProfile` creates the REST implementation.
This API is unreleased. Independent implementations must implement new abstract
operations as they are added.

```java
try (var client = OpenSharingClient.fromProfile(Path.of("recipient.share"))) {
  var page = client.listShares(PageRequest.builder().maxResults(100).build());
  for (var share : page.items()) {
    System.out.println(share.name());
  }
}
```

Pass `page.nextPageToken()` in the next `PageRequest` to continue pagination.
Use `client.getShare("sales")` to fetch a share's metadata directly and
`client.listSchemas("sales", PageRequest.builder().maxResults(100).build())`
to list its exposed schemas. Each `Schema` contains its `name` and containing
`share`. List calls return one page; a continuation token may accompany an empty page.
Missing or inaccessible shares raise `OpenSharingException` with the server's
status and error code.

Discover tables or volumes with `listAssets(AssetType.TABLE, "sales", "raw", pageRequest)`
or `listAllAssets(AssetType.VOLUME, "sales", pageRequest)`. Both return one
`Page<Asset>`; list-all spans schemas without collecting subsequent pages.
`getAsset(type, share, schema, name)` returns a `Table` or `Volume` directly.
Table metadata preserves formats, access modes, locations, and identifiers;
Volume includes its storage location. Omitted optional fields remain null.

Obtain temporary volume credentials from a discovered `Volume`:

```java
try (var client = OpenSharingClient.fromProfile(Path.of("recipient.share"))) {
  var volume = (Volume) client.getAsset(AssetType.VOLUME, "sales", "raw", "images");
  var credentials = client.volume(volume).generateTemporaryVolumeCredentials();
  // Pass the location and provider credentials to your storage integration.
}
```

The volume facade shares the parent's authentication, transport, and lifecycle.
Every credential call requests a fresh set; the integration handles storage reads,
caching, and refresh using `expirationTime()` (epoch milliseconds). Credential POSTs
use the same bounded retries as discovery GETs: up to four attempts with 1/2/4-second
waits for HTTP 429/5xx and eligible network failures. A lost response can cause another
credential set to be issued. Credential objects redact their string representations.

Initialization validates the local profile and creates a reusable HTTP client without connecting.
Requests may run concurrently. Finish all operations before calling `close()` or
leaving try-with-resources; do not call `close()` concurrently.
Calls after close raise `IllegalStateException`.

From the repository root:

```sh
mvn -B -ntp -f server/pom.xml -pl opensharing-server -am -DskipTests package
mvn -B -ntp -f client/java/pom.xml verify
bash client/java/check-package.sh
```

Timeouts are integer seconds: connect defaults to 10, read inactivity to 120.
Both accept values from 1 through 2147483.
Invalid caller arguments raise `IllegalArgumentException` or `NullPointerException`;
profile and request failures use `OpenSharingException`.
Profile syntax/validation failures use `INVALID_PROFILE`; file-access failures use `FILE_READ`.
HTTP redirects surface as request errors; the profile must contain the final endpoint.
Proxy and TLS configuration use standard JVM system properties.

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
