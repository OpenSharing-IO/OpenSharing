package io.opensharing.catalog.polaris;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.opensharing.catalog.polaris.FakePolaris.Reply;
import io.opensharing.exception.CatalogException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
  void keepsUsingAValidTokenWhenFetchingTheNextOneFails() {
    PolarisAccessToken token = tokenLasting(600);
    assertEquals("token-1", token.get());
    polaris.on("POST", PolarisClient.TOKEN_PATH, Reply.error(503, "ServiceUnavailableException"));

    clock.advance(Duration.ofSeconds(545));
    assertEquals("token-1", token.get());
    assertEquals("token-1", token.get());
    assertEquals(2, polaris.requests().size());

    clock.advance(Duration.ofSeconds(56));
    assertThrows(PolarisException.class, token::get);
  }

  @Test
  void failsAtOnceForAFewSecondsAfterAFailedFetch() {
    polaris.on("POST", PolarisClient.TOKEN_PATH, Reply.error(503, "ServiceUnavailableException"));
    PolarisAccessToken token = token();

    assertThrows(PolarisException.class, token::get);
    CatalogException recent = assertThrows(CatalogException.class, token::get);
    assertEquals(PolarisException.class, recent.getCause().getClass());
    assertEquals(1, polaris.requests().size());

    clock.advance(PolarisAccessToken.RETRY_DELAY);
    assertThrows(PolarisException.class, token::get);
    assertEquals(2, polaris.requests().size());
  }

  @Test
  void sharesOneFetchAmongCallersWhoNeedAToken() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    polaris.on(
        "POST",
        PolarisClient.TOKEN_PATH,
        request -> {
          issued.incrementAndGet();
          try {
            release.await(10, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return Reply.ok(PolarisResponses.token("token-1", 3600));
        });
    PolarisAccessToken token = token();
    ExecutorService callers = Executors.newFixedThreadPool(8);
    try {
      List<Future<String>> results = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        results.add(callers.submit(token::get));
      }
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      while (issued.get() == 0 && System.nanoTime() < deadline) {
        Thread.sleep(10);
      }
      release.countDown();
      for (Future<String> result : results) {
        assertEquals("token-1", result.get(10, TimeUnit.SECONDS));
      }
    } finally {
      callers.shutdownNow();
    }
    assertEquals(1, polaris.requests().size());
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
}
