package io.opensharing.client;

import static org.junit.jupiter.api.Assertions.*;

import io.opensharing.client.ClientTestSupport.HttpClient;
import io.opensharing.client.ClientTestSupport.Response;
import io.opensharing.client.internal.Profile;
import io.opensharing.client.internal.Transport;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.http.HttpRequest;
import org.apache.http.client.methods.HttpRequestBase;
import org.apache.http.client.utils.URIBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ClientConcurrencyTest {
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void concurrentRequestsKeepResultsIndependent(boolean firstFails) throws Exception {
    CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    Response firstResponse =
        new Response(
            200,
            firstFails ? "{\"items\":[{\"name\":null}]}" : "{\"items\":[{\"name\":\"first\"}]}");
    Response secondResponse = new Response(200, "{\"items\":[{\"name\":\"second\"}]}");
    try (Fixture fixture = new Fixture()) {
      fixture.http.exchange =
          request -> {
            if (token(request).equals("first")) {
              entered.countDown();
              await(release);
              return firstResponse;
            }
            assertEquals("second", token(request));
            return secondResponse;
          };
      ExecutorService executor = Executors.newFixedThreadPool(2);
      try {
        var first = executor.submit(() -> fixture.client.listShares(page("first")));
        await(entered);
        var second = executor.submit(() -> fixture.client.listShares(page("second")));
        assertEquals("second", second.get(5, TimeUnit.SECONDS).items().get(0).name());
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
      } finally {
        release.countDown();
        stop(executor);
      }
      assertEquals(1, firstResponse.closes.get());
      assertEquals(1, secondResponse.closes.get());
      fixture.client.close();
      fixture.client.close();
      assertEquals(1, fixture.http.closes.get());
      assertEquals(1, fixture.allocations.get());
      assertEquals(2, fixture.http.sends.get());
      assertThrows(IllegalStateException.class, () -> fixture.client.listShares(page(null)));
    }
  }

  @Test
  void retryBackoffDoesNotBlockAnotherRequest() throws Exception {
    CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    Response failed = new Response(503, "{}");
    var tokens = new ConcurrentLinkedQueue<String>();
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
            return tokens.size() == 1
                ? failed
                : new Response(200, "{\"items\":[{\"name\":\"" + token(request) + "\"}]}");
          };
      ExecutorService executor = Executors.newFixedThreadPool(2);
      try {
        var first = executor.submit(() -> fixture.client.listShares(page("first")));
        await(entered);
        var second = executor.submit(() -> fixture.client.listShares(page("second")));
        assertEquals("second", second.get(5, TimeUnit.SECONDS).items().get(0).name());
        release.countDown();
        assertEquals("first", first.get(5, TimeUnit.SECONDS).items().get(0).name());
        assertEquals(List.of("first", "second", "first"), new ArrayList<>(tokens));
      } finally {
        release.countDown();
        stop(executor);
      }
    }
  }

  @Test
  void independentClientsWithSameProfileCanRunInParallel() throws Exception {
    CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    try (Fixture first = new Fixture(); Fixture second = new Fixture()) {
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
        var independent = executor.submit(() -> second.client.listShares(page(null)));
        assertEquals(List.of(), independent.get(5, TimeUnit.SECONDS).items());
        release.countDown();
        assertEquals(List.of(), held.get(5, TimeUnit.SECONDS).items());
      } finally {
        release.countDown();
        stop(executor);
      }
    }
  }

  @Test
  void expirationDoesNotCancelAnInflightRequest() throws Exception {
    var now = new AtomicReference<>(Instant.parse("2030-01-01T00:00:00Z"));
    Instant expiration = now.get().plusSeconds(1);
    Clock clock =
        new Clock() {
          @Override
          public ZoneId getZone() {
            return ZoneOffset.UTC;
          }

          @Override
          public Clock withZone(ZoneId zone) {
            return this;
          }

          @Override
          public Instant instant() {
            return now.get();
          }
        };
    Profile profile =
        new Profile(
            1,
            ClientTestSupport.PROFILE.endpoint(),
            "TEST_ONLY_TOKEN",
            expiration,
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
        now.set(expiration);
        var second = executor.submit(() -> fixture.client.listShares(page(null)));
        ExecutionException error =
            assertThrows(ExecutionException.class, () -> second.get(5, TimeUnit.SECONDS));
        OpenSharingException expired = assertInstanceOf(OpenSharingException.class, error.getCause());
        assertEquals("PROFILE_TOKEN_EXPIRED", expired.getCode());
        assertEquals("expirationTime", expired.getField());
        release.countDown();
        assertEquals(List.of(), first.get(5, TimeUnit.SECONDS).items());
        assertEquals(1, fixture.http.sends.get());
      } finally {
        release.countDown();
        stop(executor);
      }
    }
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

  private static final class Fixture implements AutoCloseable {
    final HttpClient http = new HttpClient();
    final AtomicInteger allocations = new AtomicInteger();
    final OpenSharingClient client;

    Fixture() {
      this(ClientTestSupport.PROFILE, Clock.systemUTC(), seconds -> fail("Unexpected retry"));
    }

    Fixture(Profile profile, Clock clock, Transport.Sleeper sleeper) {
      client =
          new RestOpenSharingClient(
              new Transport(
                  profile,
                  ClientOptions.builder().build(),
                  () -> {
                    allocations.incrementAndGet();
                    return http;
                  },
                  clock,
                  sleeper));
    }

    public void close() {
      client.close();
    }
  }
}
