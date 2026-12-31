package io.opensharing.client.internal;

@FunctionalInterface
interface Authentication {
  String authorization();

  static Authentication bearer(String token) {
    return () -> "Bearer " + token;
  }
}
