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

Tests cover the value-type portions of O01–O03, O08, M02–M04, EA01–EA02,
and profile representation in C14. Public client and HTTP cases follow with those APIs.

[#253]: https://github.com/OpenSharing-IO/OpenSharing/issues/253
