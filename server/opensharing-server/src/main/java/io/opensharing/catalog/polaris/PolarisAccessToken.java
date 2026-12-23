package io.opensharing.catalog.polaris;

import io.opensharing.exception.CatalogException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.regex.Pattern;

/**
 * The server's own Polaris token, which every call made for a recipient carries. It comes from the
 * server principal's client credentials, and is reused until shortly before it expires.
 *
 * <p>Many requests can need a token at once, and Polaris can be slow to issue one. So one caller
 * fetches it, outside any lock, while the others wait for that fetch rather than each asking
 * Polaris in turn. A token that is still valid keeps being used while a new one is fetched, and
 * when fetching it fails. For a few seconds after a failed fetch, a caller with no valid token
 * fails at once instead of asking Polaris again.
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

  /** How long after a failed fetch callers fail at once rather than ask Polaris again. */
  static final Duration RETRY_DELAY = Duration.ofSeconds(5);

  private final PolarisClient polaris;
  private final String clientId;
  private final String clientSecret;
  private final String scope;
  private final Clock clock;

  // Guarded by this.
  private String token;
  private Instant refreshAt;
  private Instant expiresAt;
  private CompletableFuture<String> fetching;
  private RuntimeException lastFailure;
  private Instant retryAt;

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

  /**
   * A valid token: the current one, or a new one when it is about to expire. Fails when Polaris
   * won't issue one and the current one has expired.
   */
  String get() {
    CompletableFuture<String> pending;
    boolean fetch = false;
    synchronized (this) {
      Instant now = clock.instant();
      boolean recentlyFailed = retryAt != null && now.isBefore(retryAt);
      if (token != null && now.isBefore(expiresAt)) {
        if (now.isBefore(refreshAt) || fetching != null || recentlyFailed) {
          return token;
        }
      } else if (fetching == null && recentlyFailed) {
        throw new CatalogException(
            "Polaris didn't issue the OpenSharing server a token moments ago", lastFailure);
      }
      if (fetching == null) {
        fetching = new CompletableFuture<>();
        fetch = true;
      }
      pending = fetching;
    }
    return fetch ? fetch(pending) : await(pending);
  }

  /** Forgets {@code rejected}, which Polaris refused, unless another token has replaced it. */
  synchronized void invalidate(String rejected) {
    if (rejected.equals(token)) {
      token = null;
    }
  }

  /** Fetches a token for {@code pending}, which other callers wait for, outside the lock. */
  private String fetch(CompletableFuture<String> pending) {
    Instant requested = clock.instant();
    PolarisClient.AccessToken fetched;
    try {
      fetched = polaris.clientCredentials(clientId, clientSecret, scope);
    } catch (RuntimeException failed) {
      String stillValid;
      synchronized (this) {
        fetching = null;
        lastFailure = failed;
        retryAt = clock.instant().plus(RETRY_DELAY);
        stillValid = token != null && clock.instant().isBefore(expiresAt) ? token : null;
      }
      if (stillValid != null) {
        pending.complete(stillValid);
        return stillValid;
      }
      pending.completeExceptionally(failed);
      throw failed;
    }
    Duration lifetime =
        fetched.expiresIn() == null
                || fetched.expiresIn().isZero()
                || fetched.expiresIn().isNegative()
            ? DEFAULT_LIFETIME
            : fetched.expiresIn();
    Duration half = lifetime.dividedBy(2);
    synchronized (this) {
      token = fetched.value();
      // Timed from the request, so the token is taken to expire no later than it does.
      expiresAt = requested.plus(lifetime);
      refreshAt = expiresAt.minus(half.compareTo(REFRESH_MARGIN) < 0 ? half : REFRESH_MARGIN);
      fetching = null;
      lastFailure = null;
      retryAt = null;
    }
    pending.complete(fetched.value());
    return fetched.value();
  }

  private static String await(CompletableFuture<String> pending) {
    try {
      return pending.join();
    } catch (CompletionException failed) {
      throw new CatalogException(
          "Polaris didn't issue the OpenSharing server a token", failed.getCause());
    }
  }
}
