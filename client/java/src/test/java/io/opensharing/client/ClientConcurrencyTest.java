package io.opensharing.client;

import static org.junit.jupiter.api.Assertions.*;

import io.opensharing.client.ClientTestSupport.HttpClient;
import io.opensharing.client.ClientTestSupport.Response;
import io.opensharing.client.internal.ExpirationTime;
import io.opensharing.client.internal.Profile;
import io.opensharing.client.internal.Transport;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import org.apache.http.HttpRequest;
import org.apache.http.client.methods.HttpRequestBase;
import org.apache.http.client.utils.URIBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ClientConcurrencyTest {
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void concurrentFirstUseSerializesAndReleasesLockOnFailure(boolean firstFails) throws Exception {
    CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    try (Fixture fixture = new Fixture()) {
      fixture.http.exchange =
          request -> {
            String token = token(request);
            if (token.equals("first")) {
              entered.countDown();
              await(release);
            }
            return new Response(
                200,
                firstFails && token.equals("first")
                    ? "{\"items\":null}"
                    : "{\"items\":[{\"name\":\"" + token + "\"}]}");
          };
      ExecutorService executor = Executors.newFixedThreadPool(2);
      try {
        var first = executor.submit(() -> fixture.client.listShares(page("first")));
        await(entered);
        fixture.attempted();
        var second = executor.submit(() -> fixture.client.listShares(page("second")));
        fixture.attempted();
        assertEquals(1, fixture.http.sends.get());
        release.countDown();
        if (firstFails) {
          ExecutionException error =
              assertThrows(ExecutionException.class, () -> first.get(5, TimeUnit.SECONDS));
          assertEquals(
              "INVALID_RESPONSE",
              assertInstanceOf(OpenSharingException.class, error.getCause()).getCode());
        } else {
          assertEquals("first", first.get(5, TimeUnit.SECONDS).items().get(0).name());
        }
        assertEquals("second", second.get(5, TimeUnit.SECONDS).items().get(0).name());
        assertEquals(1, fixture.allocations.get());
        assertEquals(2, fixture.http.sends.get());
      } finally {
        release.countDown();
        stop(executor);
      }
    }
  }

  @Test
  void retryWaitHoldsTheOperationLock() throws Exception {
    CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    Response failed = new Response(503, "{}");
    List<String> tokens = new ArrayList<>();
    try (Fixture fixture =
        new Fixture(
            ClientTestSupport.PROFILE,
            Clock.systemUTC(),
            seconds -> {
              assertEquals(1, seconds);
              assertEquals(1, failed.closes.get());
              entered.countDown();
              await(release);
            })) {
      fixture.http.exchange =
          request -> {
            tokens.add(token(request));
            return tokens.size() == 1 ? failed : new Response(200, "{}");
          };
      ExecutorService executor = Executors.newFixedThreadPool(2);
      try {
        var first = executor.submit(() -> fixture.client.listShares(page("first")));
        await(entered);
        fixture.attempted();
        var second = executor.submit(() -> fixture.client.listShares(page("second")));
        fixture.attempted();
        assertEquals(1, fixture.http.sends.get());
        release.countDown();
        first.get(5, TimeUnit.SECONDS);
        second.get(5, TimeUnit.SECONDS);
        assertEquals(List.of("first", "first", "second"), tokens);
      } finally {
        release.countDown();
        stop(executor);
      }
    }
  }

  @Test
  void closeWaitsForOperationAndResponseCleanup() throws Exception {
    CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    Response response = new Response(200, "{}");
    try (Fixture fixture = new Fixture()) {
      fixture.http.exchange =
          request -> {
            entered.countDown();
            await(release);
            return response;
          };
      ExecutorService executor = Executors.newFixedThreadPool(2);
      try {
        var operation = executor.submit(() -> fixture.client.listShares(page(null)));
        await(entered);
        fixture.attempted();
        var closing = executor.submit(fixture.client::close);
        fixture.attempted();
        assertEquals(0, fixture.http.closes.get());
        release.countDown();
        operation.get(5, TimeUnit.SECONDS);
        closing.get(5, TimeUnit.SECONDS);
        assertEquals(1, response.closes.get());
        assertEquals(1, fixture.http.closes.get());
        assertClosed(fixture.client);
      } finally {
        release.countDown();
        stop(executor);
      }
    }
  }

  @Test
  void closeWinsBeforeUnusedClientsRequest() throws Exception {
    CountDownLatch acquired = new CountDownLatch(1), release = new CountDownLatch(1);
    try (Fixture fixture = new Fixture()) {
      fixture.lock.onAcquired =
          () -> {
            if (acquired.getCount() != 0) {
              acquired.countDown();
              await(release);
            }
          };
      ExecutorService executor = Executors.newFixedThreadPool(2);
      try {
        var closing = executor.submit(fixture.client::close);
        await(acquired);
        fixture.attempted();
        var operation = executor.submit(() -> fixture.client.listShares(page(null)));
        fixture.attempted();
        release.countDown();
        closing.get(5, TimeUnit.SECONDS);
        ExecutionException error =
            assertThrows(ExecutionException.class, () -> operation.get(5, TimeUnit.SECONDS));
        assertEquals(
            "CLIENT_CLOSED",
            assertInstanceOf(OpenSharingException.class, error.getCause()).getCode());
        assertEquals(0, fixture.allocations.get());
        assertEquals(0, fixture.http.sends.get());
        assertEquals(0, fixture.http.closes.get());
      } finally {
        release.countDown();
        stop(executor);
      }
    }
  }

  @Test
  void independentClientsWithSameProfileRunInParallel() throws Exception {
    CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    try (Fixture first = new Fixture();
        Fixture second = new Fixture()) {
      first.http.exchange =
          request -> {
            entered.countDown();
            await(release);
            return new Response(200, "{}");
          };
      ExecutorService executor = Executors.newFixedThreadPool(2);
      try {
        var held = executor.submit(() -> first.client.listShares(page(null)));
        await(entered);
        assertEquals(
            List.of(),
            executor
                .submit(() -> second.client.listShares(page(null)))
                .get(5, TimeUnit.SECONDS)
                .items());
        assertEquals(1, first.allocations.get());
        assertEquals(1, second.allocations.get());
        release.countDown();
        held.get(5, TimeUnit.SECONDS);
      } finally {
        release.countDown();
        stop(executor);
      }
    }
  }

  @Test
  void overlappingCloseCallsReleaseOnce() throws Exception {
    CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    try (Fixture fixture = new Fixture()) {
      fixture.client.listShares(page(null));
      fixture.attempted();
      fixture.lock.onAcquired =
          () -> {
            if (entered.getCount() != 0) {
              entered.countDown();
              await(release);
            }
          };
      ExecutorService executor = Executors.newFixedThreadPool(2);
      try {
        var first = executor.submit(fixture.client::close);
        await(entered);
        fixture.attempted();
        var second = executor.submit(fixture.client::close);
        fixture.attempted();
        release.countDown();
        first.get(5, TimeUnit.SECONDS);
        second.get(5, TimeUnit.SECONDS);
        assertEquals(1, fixture.http.closes.get());
        assertEquals(1, fixture.allocations.get());
      } finally {
        release.countDown();
        stop(executor);
      }
    }
  }

  @Test
  void expirationIsRecheckedAfterLockWait() throws Exception {
    AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-31T00:00:00Z"));
    Instant expiration = now.get().plusSeconds(1);
    Clock clock =
        new Clock() {
          public ZoneId getZone() {
            return ZoneOffset.UTC;
          }

          public Clock withZone(ZoneId zone) {
            return this;
          }

          public Instant instant() {
            return now.get();
          }
        };
    Profile original = ClientTestSupport.PROFILE;
    Profile profile =
        new Profile(
            1,
            original.endpoint(),
            original.bearerToken(),
            ExpirationTime.fromInstant(expiration),
            null);
    CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    try (Fixture fixture = new Fixture(profile, clock, seconds -> fail("Unexpected retry"))) {
      fixture.http.exchange =
          request -> {
            entered.countDown();
            await(release);
            return new Response(200, "{}");
          };
      ExecutorService executor = Executors.newFixedThreadPool(2);
      try {
        var first = executor.submit(() -> fixture.client.listShares(page(null)));
        await(entered);
        fixture.attempted();
        var second = executor.submit(() -> fixture.client.listShares(page(null)));
        fixture.attempted();
        now.set(expiration);
        release.countDown();
        first.get(5, TimeUnit.SECONDS);
        ExecutionException error =
            assertThrows(ExecutionException.class, () -> second.get(5, TimeUnit.SECONDS));
        OpenSharingException expired =
            assertInstanceOf(OpenSharingException.class, error.getCause());
        assertEquals("PROFILE_TOKEN_EXPIRED", expired.getCode());
        assertEquals("expirationTime", expired.getField());
        assertEquals(1, fixture.http.sends.get());
      } finally {
        release.countDown();
        stop(executor);
      }
    }
  }

  private static void assertClosed(OpenSharingClient client) {
    assertEquals(
        "CLIENT_CLOSED",
        assertThrows(OpenSharingException.class, () -> client.listShares(page(null))).getCode());
  }

  private static PageRequest page(String token) {
    return PageRequest.builder().pageToken(token).build();
  }

  private static String token(HttpRequest request) {
    return new URIBuilder(((HttpRequestBase) request).getURI())
        .getQueryParams().stream()
            .filter(pair -> pair.getName().equals("pageToken"))
            .findFirst()
            .orElseThrow()
            .getValue();
  }

  private static void await(CountDownLatch latch) {
    try {
      assertTrue(latch.await(5, TimeUnit.SECONDS));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  private static void stop(ExecutorService executor) throws InterruptedException {
    executor.shutdownNow();
    assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
  }

  private static final class ObservedLock extends ReentrantLock {
    private static final long serialVersionUID = 1L;
    final BlockingQueue<Boolean> attempts = new LinkedBlockingQueue<>();
    Runnable onAcquired = () -> {};

    @Override
    public void lock() {
      attempts.add(true);
      super.lock();
      try {
        onAcquired.run();
      } catch (RuntimeException | Error e) {
        super.unlock();
        throw e;
      }
    }
  }

  private static final class Fixture implements AutoCloseable {
    final HttpClient http = new HttpClient();
    final AtomicInteger allocations = new AtomicInteger();
    final ObservedLock lock = new ObservedLock();
    final OpenSharingClient client;

    Fixture() {
      this(ClientTestSupport.PROFILE, Clock.systemUTC(), seconds -> fail("Unexpected retry"));
    }

    Fixture(Profile profile, Clock clock, Transport.Sleeper sleeper) {
      Transport transport =
          new Transport(
              profile,
              ClientOptions.builder().build(),
              () -> {
                allocations.incrementAndGet();
                return http;
              },
              clock,
              sleeper);
      client = new OpenSharingClient(transport, lock);
    }

    void attempted() throws InterruptedException {
      assertNotNull(lock.attempts.poll(5, TimeUnit.SECONDS));
    }

    public void close() {
      client.close();
    }
  }
}
