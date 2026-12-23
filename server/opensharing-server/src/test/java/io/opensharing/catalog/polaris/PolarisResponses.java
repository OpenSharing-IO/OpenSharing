package io.opensharing.catalog.polaris;

/** Bodies of the responses a fake Polaris answers with, as Polaris 1.9 writes them. */
final class PolarisResponses {

  private PolarisResponses() {}

  /** A token endpoint's answer. */
  static String token(String accessToken, long expiresInSeconds) {
    return """
           {"access_token": "%s", "token_type": "bearer",
            "issued_token_type": "urn:ietf:params:oauth:token-type:access_token",
            "expires_in": %d}
           """
        .formatted(accessToken, expiresInSeconds);
  }
}
