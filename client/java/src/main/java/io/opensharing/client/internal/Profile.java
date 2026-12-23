package io.opensharing.client.internal;

public record Profile(
    int shareCredentialsVersion,
    String endpoint,
    String bearerToken,
    ExpirationTime expirationTime,
    String icebergEndpoint) {
  @Override
  public String toString() {
    return "Profile[endpoint=" + endpoint + "]";
  }
}
