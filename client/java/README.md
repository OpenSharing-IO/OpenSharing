# OpenSharing Java client

Java 17, Maven 3.9+. Public types are in `io.opensharing.client`.
Supports profile-based initialization, one-page share discovery, and close for issue [#253].
Implement the public `OpenSharingClient` interface to supply a test double;
`fromProfile` creates the REST implementation.

```java
try (var client = OpenSharingClient.fromProfile(Path.of("recipient.share"))) {
  var page = client.listShares(PageRequest.builder().maxResults(100).build());
  for (var share : page.items()) {
    System.out.println(share.name());
  }
}
```

Pass `page.nextPageToken()` in the next `PageRequest` to continue pagination.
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

Tests cover timeout validation, immutable model snapshots,
SDK error accessors, property iteration order, and profile-token secrecy.

Tests launch `server/opensharing-server/target/opensharing-server-*-exec.jar` in a
separate JVM and create recipients and grants through the provider API. Set
`OPENSHARING_SERVER_JAR` to use an executable JAR elsewhere. No cloud credentials
are needed.

Integration tests start one server lazily per test run and share it across test
classes. Set `OPENSHARING_SERVER_URL=http://127.0.0.1:8080` to reuse a running
local reference server instead of starting the JAR. It must use the default local
catalog/provider authentication, `-Dprotocol.base-path=/sdk-tests/open-sharing`,
and a `server.public-url` matching that origin. The URL takes precedence over
`OPENSHARING_SERVER_JAR`. Tests create uniquely named data and leave an external
server running; they stop servers they launch.

[#253]: https://github.com/OpenSharing-IO/OpenSharing/issues/253
