package io.opensharing.catalog.polaris;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;

/**
 * The principal a token Polaris issued names, read from its claims without checking its signature.
 * Only a token Polaris has just accepted may be read: Polaris checks the signature of every token
 * whose issuer is {@code polaris}, and rejects one that fails rather than passing it to another
 * authenticator.
 *
 * @param principalId Polaris's id for the principal, which a new principal of the same name
 *     doesn't get
 * @param principalName the principal's name
 * @param scope the principal roles the token carries, such as {@code PRINCIPAL_ROLE:ALL}; null if
 *     it names none
 * @param expiresAt when the token expires; null if it doesn't say
 */
record PolarisTokenClaims(long principalId, String principalName, String scope, Instant expiresAt) {

  private static final String ISSUER = "polaris";
  private static final ObjectMapper JSON = new ObjectMapper();

  /** The principal {@code token} names, or empty unless it's a JWT Polaris issued for one. */
  static Optional<PolarisTokenClaims> of(String token) {
    String[] parts = token.split("\\.", -1);
    if (parts.length != 3) {
      return Optional.empty();
    }
    JsonNode claims;
    try {
      claims = JSON.readTree(Base64.getUrlDecoder().decode(parts[1]));
    } catch (IllegalArgumentException | IOException unreadable) {
      return Optional.empty();
    }
    if (claims == null || !claims.isObject() || !ISSUER.equals(claims.path("iss").asText(null))) {
      return Optional.empty();
    }
    JsonNode principalId = claims.get("principalId");
    String principalName = claims.path("sub").asText(null);
    if (principalId == null
        || !principalId.canConvertToLong()
        || principalId.asLong() <= 0
        || principalName == null
        || principalName.isBlank()) {
      return Optional.empty();
    }
    JsonNode expiresAt = claims.get("exp");
    return Optional.of(
        new PolarisTokenClaims(
            principalId.asLong(),
            principalName,
            claims.path("scope").asText(null),
            expiresAt != null && expiresAt.canConvertToLong()
                ? Instant.ofEpochSecond(expiresAt.asLong())
                : null));
  }
}
