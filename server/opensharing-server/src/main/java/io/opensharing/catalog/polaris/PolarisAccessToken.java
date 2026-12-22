package io.opensharing.catalog.polaris;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.regex.Pattern;

/**
 * The server's own Polaris token, which every call made for a recipient carries. It comes from the
 * server principal's client credentials, and is reused until shortly before it expires.
 *
 * <p>Its scope names one principal role, so the token carries that role alone, whatever else the
 * principal is granted. Polaris vends credentials that can write to a token whose roles may write,
 * and the credentials this token gets reach recipients.
 */
final class PolarisAccessToken {

  private static final Pattern ONE_ROLE = Pattern.compile("PRINCIPAL_ROLE:\\S+");
  private static final String ALL_ROLES = "PRINCIPAL_ROLE:ALL";

  /** How long a token lasts when Polaris doesn't say. */
  private static final Duration DEFAULT_LIFETIME = Duration.ofMinutes(5);

  /** The most time before its expiry a token is replaced, so no call carries one that expired. */
  private static final Duration REFRESH_MARGIN = Duration.ofMinutes(1);

  private final PolarisClient polaris;
  private final String clientId;
  private final String clientSecret;
  private final String scope;
  private final Clock clock;
  private String token;
  private Instant refreshAt;

  PolarisAccessToken(
      PolarisClient polaris, String clientId, String clientSecret, String scope, Clock clock) {
    if (!isOneRole(scope)) {
      throw new IllegalArgumentException(
          "the server's Polaris scope must name one principal role, such as"
              + " PRINCIPAL_ROLE:opensharing_reader, other than "
              + ALL_ROLES
              + "; got '"
              + scope
              + "'");
    }
    this.polaris = polaris;
    this.clientId = clientId;
    this.clientSecret = clientSecret;
    this.scope = scope;
    this.clock = clock;
  }

  /** Whether {@code scope} names one principal role, other than all of them. */
  static boolean isOneRole(String scope) {
    return scope != null && ONE_ROLE.matcher(scope).matches() && !scope.equals(ALL_ROLES);
  }

  /** The current token, fetched first when there is none or it is about to expire. */
  synchronized String get() {
    Instant now = clock.instant();
    if (token == null || !now.isBefore(refreshAt)) {
      PolarisClient.AccessToken fetched = polaris.clientCredentials(clientId, clientSecret, scope);
      Duration lifetime =
          fetched.expiresIn() == null
                  || fetched.expiresIn().isZero()
                  || fetched.expiresIn().isNegative()
              ? DEFAULT_LIFETIME
              : fetched.expiresIn();
      Duration half = lifetime.dividedBy(2);
      token = fetched.value();
      refreshAt =
          now.plus(lifetime).minus(half.compareTo(REFRESH_MARGIN) < 0 ? half : REFRESH_MARGIN);
    }
    return token;
  }

  /** Forgets {@code rejected}, which Polaris refused, unless another token has replaced it. */
  synchronized void invalidate(String rejected) {
    if (rejected.equals(token)) {
      token = null;
    }
  }
}
