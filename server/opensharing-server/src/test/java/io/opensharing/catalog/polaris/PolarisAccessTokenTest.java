package io.opensharing.catalog.polaris;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.opensharing.catalog.polaris.FakePolaris.Reply;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PolarisAccessTokenTest {

  private static FakePolaris polaris;
  private final AtomicInteger issued = new AtomicInteger();
  private final MovableClock clock = new MovableClock();

  @BeforeAll
  static void startPolaris() {
    polaris = new FakePolaris();
  }

  @AfterAll
  static void stopPolaris() {
    polaris.close();
  }

  @BeforeEach
  void resetPolaris() {
    polaris.reset();
  }

  @Test
  void reusesATokenUntilAMinuteBeforeItExpires() {
    PolarisAccessToken token = tokenLasting(600);

    assertEquals("token-1", token.get());
    clock.advance(Duration.ofSeconds(539));
    assertEquals("token-1", token.get());
    clock.advance(Duration.ofSeconds(1));
    assertEquals("token-2", token.get());
    assertEquals(2, polaris.requests().size());
  }

  @Test
  void replacesAShortLivedTokenHalfwayThroughItsLife() {
    PolarisAccessToken token = tokenLasting(60);

    assertEquals("token-1", token.get());
    clock.advance(Duration.ofSeconds(30));
    assertEquals("token-2", token.get());
  }

  @Test
  void takesATokenWithoutAnExpiryToLastFiveMinutes() {
    polaris.on(
        "POST",
        PolarisClient.TOKEN_PATH,
        request -> Reply.ok("{\"access_token\": \"token-" + issued.incrementAndGet() + "\"}"));
    PolarisAccessToken token = token();

    assertEquals("token-1", token.get());
    clock.advance(Duration.ofSeconds(239));
    assertEquals("token-1", token.get());
    clock.advance(Duration.ofSeconds(1));
    assertEquals("token-2", token.get());
  }

  @Test
  void fetchesAnotherTokenOnceTheCurrentOneIsRejected() {
    PolarisAccessToken token = tokenLasting(3600);

    String rejected = token.get();
    token.invalidate(rejected);

    assertEquals("token-2", token.get());
  }

  @Test
  void keepsTheCurrentTokenWhenAReplacedOneIsRejected() {
    PolarisAccessToken token = tokenLasting(3600);
    String first = token.get();
    token.invalidate(first);
    String second = token.get();

    token.invalidate(first);

    assertEquals(second, token.get());
    assertEquals(2, polaris.requests().size());
  }

  @Test
  void requestsTheConfiguredScope() {
    tokenLasting(3600).get();

    assertEquals(
        "PRINCIPAL_ROLE:opensharing_reader", polaris.requests().get(0).form().get("scope"));
  }

  @Test
  void acceptsOnlyAScopeOfOnePrincipalRole() {
    assertTrue(PolarisAccessToken.isOneRole("PRINCIPAL_ROLE:opensharing_reader"));
    for (String scope :
        Arrays.asList(
            "PRINCIPAL_ROLE:ALL",
            "PRINCIPAL_ROLE:a PRINCIPAL_ROLE:b",
            "opensharing_reader",
            "PRINCIPAL_ROLE:",
            "",
            null)) {
      assertFalse(PolarisAccessToken.isOneRole(scope), scope);
    }
    IllegalArgumentException all =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                new PolarisAccessToken(
                    new PolarisClient(polaris.uri(), null),
                    "id",
                    "secret",
                    "PRINCIPAL_ROLE:ALL",
                    clock));
    assertFalse(all.getMessage().contains("secret"), all.getMessage());
  }

  private PolarisAccessToken tokenLasting(long seconds) {
    polaris.on(
        "POST",
        PolarisClient.TOKEN_PATH,
        request -> Reply.ok(PolarisResponses.token("token-" + issued.incrementAndGet(), seconds)));
    return token();
  }

  private PolarisAccessToken token() {
    return new PolarisAccessToken(
        new PolarisClient(polaris.uri(), null),
        "client-id",
        "client-secret",
        "PRINCIPAL_ROLE:opensharing_reader",
        clock);
  }

  /** A clock a test moves forward. */
  private static final class MovableClock extends Clock {

    private Instant now = Instant.parse("2026-12-01T00:00:00Z");

    void advance(Duration duration) {
      now = now.plus(duration);
    }

    @Override
    public Instant instant() {
      return now;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      throw new UnsupportedOperationException();
    }
  }
}
