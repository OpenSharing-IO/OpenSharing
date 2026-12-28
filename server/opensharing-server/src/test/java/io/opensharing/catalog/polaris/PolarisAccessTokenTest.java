package io.opensharing.catalog.polaris;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.opensharing.catalog.polaris.FakePolaris.Reply;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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

    PolarisException failed = assertThrows(PolarisException.class, token::get);
    assertSame(failed, assertThrows(PolarisException.class, token::get));
    assertEquals(1, polaris.requests().size());

    clock.advance(PolarisAccessToken.RETRY_DELAY);
    assertThrows(PolarisException.class, token::get);
    assertEquals(2, polaris.requests().size());
  }

  @Test
  void sharesOneFetchAmongCallersWhoNeedAToken() throws Exception {
    // The fetch is answered only once every caller is waiting, one for Polaris and the rest for
    // that fetch, so a caller that fetched on its own would show up as a second request.
    List<Thread> callerThreads = new CopyOnWriteArrayList<>();
    AtomicBoolean allWaiting = new AtomicBoolean();
    polaris.on(
        "POST",
        PolarisClient.TOKEN_PATH,
        request -> {
          allWaiting.set(awaitWaiting(callerThreads, 8));
          return Reply.ok(PolarisResponses.token("token-1", 3600));
        });
    PolarisAccessToken token = token();
    ExecutorService callers =
        Executors.newFixedThreadPool(
            8,
            task -> {
              Thread thread = new Thread(task);
              callerThreads.add(thread);
              return thread;
            });
    try {
      List<Future<String>> results = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        results.add(callers.submit(token::get));
      }
      for (Future<String> result : results) {
        assertEquals("token-1", result.get(20, TimeUnit.SECONDS));
      }
    } finally {
      callers.shutdownNow();
    }
    assertTrue(allWaiting.get(), "not every caller was waiting when the fetch was answered");
    assertEquals(1, polaris.requests().size());
  }

  @Test
  void usesATokenForADayAtMostHoweverLongPolarisSaysItLasts() {
    PolarisAccessToken token = tokenLasting(Long.MAX_VALUE);

    assertEquals("token-1", token.get());
    clock.advance(PolarisAccessToken.MAX_LIFETIME.minus(Duration.ofMinutes(1)));
    assertEquals("token-2", token.get());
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

  /** Whether all {@code count} of {@code threads} start waiting within ten seconds. */
  private static boolean awaitWaiting(List<Thread> threads, int count) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      if (threads.size() == count && threads.stream().allMatch(PolarisAccessTokenTest::isWaiting)) {
        return true;
      }
      try {
        Thread.sleep(10);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
    return false;
  }

  private static boolean isWaiting(Thread thread) {
    Thread.State state = thread.getState();
    return state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING;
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
