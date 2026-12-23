package io.opensharing.catalog.polaris;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.opensharing.catalog.polaris.FakePolaris.Reply;
import io.opensharing.exception.CatalogException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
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
  void ignoresANullRejection() {
    PolarisAccessToken token = tokenLasting(3600);
    String first = token.get();

    token.invalidate(null);

    assertEquals(first, token.get());
    assertEquals(1, polaris.requests().size());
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

    // Once the retry delay has passed, the next caller asks Polaris again.
    clock.advance(PolarisAccessToken.RETRY_DELAY);
    assertEquals("token-1", token.get());
    assertEquals(3, polaris.requests().size());

    clock.advance(Duration.ofSeconds(600 - 545 + 1).minus(PolarisAccessToken.RETRY_DELAY));
    assertThrows(PolarisException.class, token::get);
  }

  @Test
  void fetchesAtOnceWhenATokenIsRejectedAfterAFailedRefresh() {
    AtomicBoolean failing = new AtomicBoolean();
    polaris.on(
        "POST",
        PolarisClient.TOKEN_PATH,
        request ->
            failing.get()
                ? Reply.error(503, "ServiceUnavailableException")
                : Reply.ok(PolarisResponses.token("token-" + issued.incrementAndGet(), 600)));
    PolarisAccessToken token = token();
    assertEquals("token-1", token.get());
    failing.set(true);
    clock.advance(Duration.ofSeconds(545));
    assertEquals("token-1", token.get());
    failing.set(false);

    token.invalidate("token-1");

    assertEquals("token-2", token.get());
    assertEquals(3, polaris.requests().size());
  }

  @Test
  void failsAtOnceForAFewSecondsAfterAFailedFetch() {
    polaris.on("POST", PolarisClient.TOKEN_PATH, Reply.error(503, "ServiceUnavailableException"));
    PolarisAccessToken token = token();

    PolarisException failed = assertThrows(PolarisException.class, token::get);
    assertSame(failed, assertThrows(PolarisException.class, token::get));
    assertEquals(1, polaris.requests().size());
    assertFalse(failed.getMessage().contains("client-secret"), failed.getMessage());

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
    ExecutorService callers = callers(callerThreads);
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
  void releasesEveryCallerWaitingForAFetchThatFails() throws Exception {
    List<Thread> callerThreads = new CopyOnWriteArrayList<>();
    AtomicBoolean allWaiting = new AtomicBoolean();
    polaris.on(
        "POST",
        PolarisClient.TOKEN_PATH,
        request -> {
          allWaiting.set(awaitWaiting(callerThreads, 8));
          return Reply.error(503, "ServiceUnavailableException");
        });
    PolarisAccessToken token = token();
    ExecutorService callers = callers(callerThreads);
    List<Throwable> failures = new ArrayList<>();
    try {
      List<Future<String>> results = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        results.add(callers.submit(token::get));
      }
      for (Future<String> result : results) {
        failures.add(
            assertThrows(ExecutionException.class, () -> result.get(20, TimeUnit.SECONDS))
                .getCause());
      }
    } finally {
      callers.shutdownNow();
    }
    assertTrue(allWaiting.get(), "not every caller was waiting when the fetch was answered");
    assertInstanceOf(PolarisException.class, failures.get(0));
    for (Throwable failure : failures) {
      assertSame(failures.get(0), failure);
    }
    assertEquals(1, polaris.requests().size());
  }

  @Test
  void fetchesAgainForCallersWaitingOnAFetchItsCallersInterruptCutShort() throws Exception {
    CountDownLatch firstArrived = new CountDownLatch(1);
    CountDownLatch releaseFirst = new CountDownLatch(1);
    polaris.on(
        "POST",
        PolarisClient.TOKEN_PATH,
        request -> {
          int n = issued.incrementAndGet();
          if (n == 1) {
            firstArrived.countDown();
            try {
              releaseFirst.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
          return Reply.ok(PolarisResponses.token("token-" + n, 3600));
        });
    PolarisAccessToken token = token();
    List<Thread> waiterThread = new CopyOnWriteArrayList<>();
    ExecutorService fetcher = Executors.newSingleThreadExecutor();
    ExecutorService waiter = callers(waiterThread);
    try {
      Future<String> cancelled = fetcher.submit(token::get);
      assertTrue(firstArrived.await(20, TimeUnit.SECONDS));
      Future<String> waiting = waiter.submit(token::get);
      assertTrue(awaitWaiting(waiterThread, 1), "the second caller never waited for the fetch");

      fetcher.shutdownNow();

      assertInstanceOf(
          CatalogException.class,
          assertThrows(ExecutionException.class, () -> cancelled.get(20, TimeUnit.SECONDS))
              .getCause());
      assertEquals("token-2", waiting.get(20, TimeUnit.SECONDS));
      assertEquals("token-2", token.get());
    } finally {
      releaseFirst.countDown();
      fetcher.shutdownNow();
      waiter.shutdownNow();
    }
    assertEquals(2, polaris.requests().size());
  }

  @Test
  void letsACallerWaitingForAFetchStopWhenItsRequestIsCancelled() throws Exception {
    CountDownLatch arrived = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    polaris.on(
        "POST",
        PolarisClient.TOKEN_PATH,
        request -> {
          arrived.countDown();
          try {
            release.await(20, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return Reply.ok(PolarisResponses.token("token-" + issued.incrementAndGet(), 3600));
        });
    PolarisAccessToken token = token();
    List<Thread> waiterThread = new CopyOnWriteArrayList<>();
    ExecutorService fetcher = Executors.newSingleThreadExecutor();
    ExecutorService waiter = callers(waiterThread);
    try {
      Future<String> fetching = fetcher.submit(token::get);
      assertTrue(arrived.await(20, TimeUnit.SECONDS));
      Future<String> waiting = waiter.submit(token::get);
      assertTrue(awaitWaiting(waiterThread, 1), "the second caller never waited for the fetch");

      waiter.shutdownNow();

      CatalogException stopped =
          assertInstanceOf(
              CatalogException.class,
              assertThrows(ExecutionException.class, () -> waiting.get(20, TimeUnit.SECONDS))
                  .getCause());
      assertEquals(
          "interrupted while waiting for the server's Polaris token", stopped.getMessage());
      release.countDown();
      assertEquals("token-1", fetching.get(20, TimeUnit.SECONDS));
    } finally {
      release.countDown();
      fetcher.shutdownNow();
      waiter.shutdownNow();
    }
    assertEquals(1, polaris.requests().size());
  }

  @Test
  void usesATokenForADayAtMostHoweverLongPolarisSaysItLasts() {
    PolarisAccessToken token = tokenLasting(Long.MAX_VALUE);

    assertEquals("token-1", token.get());
    clock.advance(PolarisAccessToken.MAX_LIFETIME.minus(Duration.ofSeconds(61)));
    assertEquals("token-1", token.get());
    clock.advance(Duration.ofSeconds(1));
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
            "principal_role:opensharing_reader",
            " PRINCIPAL_ROLE:opensharing_reader",
            "PRINCIPAL_ROLE:opensharing_reader ",
            "PRINCIPAL_ROLE:a PRINCIPAL_ROLE:b",
            "PRINCIPAL_ROLE:a\tPRINCIPAL_ROLE:b",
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
                    "s3cr3t-value",
                    "PRINCIPAL_ROLE:ALL",
                    clock));
    assertFalse(all.getMessage().contains("s3cr3t-value"), all.getMessage());
  }

  private PolarisAccessToken tokenLasting(long seconds) {
    polaris.on(
        "POST",
        PolarisClient.TOKEN_PATH,
        request -> Reply.ok(PolarisResponses.token("token-" + issued.incrementAndGet(), seconds)));
    return token();
  }

  /** Eight threads, each added to {@code threads} as it starts. */
  private static ExecutorService callers(List<Thread> threads) {
    return Executors.newFixedThreadPool(
        8,
        task -> {
          Thread thread = new Thread(task);
          threads.add(thread);
          return thread;
        });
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
