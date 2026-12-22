# OpenSharing Java client

Java 17, Maven 3.9+. Public types are in `io.opensharing.client`.
Supports profile-based initialization, one-page share discovery, and close for issue [#253].

```java
try (var client = OpenSharingClient.fromProfile(Path.of("recipient.share"))) {
  var page = client.listShares(PageRequest.builder().maxResults(100).build());
  for (var share : page.items()) {
    System.out.println(share.name());
  }
}
```

Pass `page.nextPageToken()` in the next `PageRequest` to continue pagination.
Initialization validates the local profile; the first server operation creates the retained HTTP client.

From the repository root:

```sh
mvn -B -ntp -f server/pom.xml -pl opensharing-server -am -DskipTests install
mvn -B -ntp -f client/java/pom.xml verify
bash client/java/check-package.sh
```

Timeouts are integer seconds: connect defaults to 10, read inactivity to 120.
Both accept values from 1 through 2147483.

Tests cover timeout validation, immutable model snapshots, constructor errors,
SDK error accessors, property iteration order, and profile-token secrecy.
The [client implementation spec](../SPEC.md) defines the shared contract and cases.

Tests use the local reference server without cloud credentials. Server test dependencies stay out
of the SDK runtime package. `examples/ListShares.java` shows the standalone discovery call.

[#253]: https://github.com/OpenSharing-IO/OpenSharing/issues/253
