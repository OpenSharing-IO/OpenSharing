# OpenSharing Java client

Java 17, Maven 3.9+. Public types are in `io.opensharing.client`.
Currently provides the value types, options, and errors for issue [#253].
Profile loading and server operations follow in separate changes.

From the repository root:

```sh
mvn -B -ntp -f client/java/pom.xml verify
```

Timeouts are integer seconds: connect defaults to 10, read inactivity to 120.
Both accept values from 1 through 2147483.

Tests cover timeout validation, immutable model snapshots, constructor errors,
SDK error accessors, property iteration order, and profile-token secrecy.
The [client implementation spec](../SPEC.md) defines the shared contract and cases.

[#253]: https://github.com/OpenSharing-IO/OpenSharing/issues/253
