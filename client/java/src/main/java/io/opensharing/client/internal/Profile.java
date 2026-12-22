package io.opensharing.client.internal;

import java.time.Instant;

public record Profile(
    int shareCredentialsVersion,
    String endpoint,
    String bearerToken,
    Instant expirationTime,
    String icebergEndpoint) {
  @Override
  public String toString() {
    return "Profile[endpoint=" + endpoint + "]";
  }
}
