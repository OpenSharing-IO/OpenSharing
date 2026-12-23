package io.opensharing.client.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.sun.net.httpserver.HttpServer;
import io.opensharing.client.ClientOptions;
import io.opensharing.client.OpenSharingException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.apache.http.HttpHost;
import org.apache.http.HttpRequest;
import org.apache.http.HttpResponseInterceptor;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.conn.ClientConnectionManager;
import org.apache.http.entity.HttpEntityWrapper;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager;
import org.apache.http.params.HttpParams;
import org.apache.http.protocol.HttpContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TransportTest {
  @Test
  void tryWithResourcesPreservesBlockErrorAndSuppressesSafeCloseError() throws Exception {
    AtomicInteger requests = new AtomicInteger();
    HttpServer server = respondingServer(200, requests);
    CloseableHttpClient http = HttpClients.custom().disableAutomaticRetries().build();
    AtomicInteger closes = new AtomicInteger();
    Profile profile =
        new Profile(
            1, "http://127.0.0.1:" + server.getAddress().getPort(), "TEST_ONLY_TOKEN", null, null);
    Transport transport =
        new Transport(
            profile,
            ClientOptions.builder().build(),
            () -> failingCloseClient(http, closes),
            Clock.systemUTC(),
            seconds -> fail("Closing must not back off"));
    IllegalStateException original = new IllegalStateException("processing failed");
    try {
      IllegalStateException caught =
          assertThrows(
              IllegalStateException.class,
              () -> {
                try (transport) {
                  transport.get(List.of("shares"), Map.of(), value -> value);
                  throw original;
                }
              });
      org.junit.jupiter.api.Assertions.assertSame(original, caught);
      assertEquals(1, caught.getSuppressed().length);
      OpenSharingException cleanup =
          org.junit.jupiter.api.Assertions.assertInstanceOf(
              OpenSharingException.class, caught.getSuppressed()[0]);
      assertEquals("CLIENT_ERROR", cleanup.getCode());
      assertNull(cleanup.getCause());
      assertFalse(cleanup.toString().contains("TEST_ONLY_TOKEN"));
      assertEquals(1, closes.get());
      transport.close();
      transport.close();
      assertEquals(2, closes.get());
      assertEquals(1, requests.get());
    } finally {
      http.close();
      server.stop(0);
    }
  }

  @Test
  void failedCloseIsSafeAndCleanupRetriesOnlyOnExplicitClose() throws Exception {
    AtomicInteger requests = new AtomicInteger();
    HttpServer server = respondingServer(200, requests);
    CloseableHttpClient http = HttpClients.custom().disableAutomaticRetries().build();
    AtomicInteger closes = new AtomicInteger();
    AtomicInteger allocations = new AtomicInteger();
    Profile profile =
        new Profile(
            1, "http://127.0.0.1:" + server.getAddress().getPort(), "TEST_ONLY_TOKEN", null, null);
    try (Transport transport =
        new Transport(
            profile,
            ClientOptions.builder().build(),
            () -> {
              allocations.incrementAndGet();
              return failingCloseClient(http, closes);
            },
            Clock.systemUTC(),
            seconds -> fail("Close failure must not back off"))) {
      transport.get(List.of("shares"), Map.of(), value -> value);
      OpenSharingException error = assertThrows(OpenSharingException.class, transport::close);
      assertEquals("CLIENT_ERROR", error.getCode());
      assertNull(error.getField());
      assertNull(error.getHttpStatus());
      assertNull(error.getServerErrorCode());
      assertNull(error.getCause());
      assertFalse(error.toString().contains("TEST_ONLY_TOKEN"));
      assertEquals(1, closes.get());

      transport.close();
      transport.close();
      assertEquals(2, closes.get());
      assertEquals(1, allocations.get());
      assertEquals(1, requests.get());
    } finally {
      http.close();
      server.stop(0);
    }
  }

  @Test
  void unusedTransportCloseAllocatesNothing() {
    Profile profile = new Profile(1, "https://provider.example", "TEST_ONLY_TOKEN", null, null);
    Transport transport =
        new Transport(
            profile,
            ClientOptions.builder().build(),
            () -> {
              throw new AssertionError("HTTP client must remain lazy");
            },
            Clock.systemUTC(),
            seconds -> fail("Closing must not back off"));
    transport.close();
    transport.close();
  }

  @SuppressWarnings("deprecation")
  private static CloseableHttpClient failingCloseClient(
      CloseableHttpClient delegate, AtomicInteger closes) {
    return new CloseableHttpClient() {
      @Override
      protected CloseableHttpResponse doExecute(
          HttpHost host, HttpRequest request, HttpContext context) throws IOException {
        return delegate.execute(host, request, context);
      }

      @Override
      public void close() throws IOException {
        if (closes.incrementAndGet() == 1) throw new IOException("TEST_ONLY_TOKEN");
        delegate.close();
      }

      @Override
      public HttpParams getParams() {
        return delegate.getParams();
      }

      @Override
      public ClientConnectionManager getConnectionManager() {
        return delegate.getConnectionManager();
      }
    };
  }

  @Test
  void interruptionBeforeHeadersRestoresFlagWithoutRetry() throws Exception {
    Profile profile = new Profile(1, "http://provider.invalid", "TEST_ONLY_TOKEN", null, null);
    AtomicInteger attempts = new AtomicInteger();
    try (Transport transport =
        new Transport(
            profile,
            ClientOptions.builder().build(),
            () ->
                HttpClients.custom()
                    .disableAutomaticRetries()
                    .setDnsResolver(
                        host -> {
                          attempts.incrementAndGet();
                          UnknownHostException failure =
                              new UnknownHostException("TEST_ONLY_TOKEN");
                          failure.initCause(new InterruptedException("TEST_ONLY_TOKEN"));
                          throw failure;
                        })
                    .build(),
            Clock.systemUTC(),
            seconds -> fail("Cancellation must not retry"))) {
      CancellationException error =
          assertThrows(
              CancellationException.class,
              () -> transport.get(List.of("shares"), Map.of(), value -> value));
      assertTrue(Thread.currentThread().isInterrupted());
      assertNull(error.getCause());
      assertFalse(error.toString().contains("TEST_ONLY_TOKEN"));
      assertEquals(1, attempts.get());
    } finally {
      Thread.interrupted();
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {200, 503})
  void interruptionDuringBodyReadReleasesResponseAndDoesNotRetry(int status) throws Exception {
    AtomicInteger requests = new AtomicInteger();
    AtomicBoolean bodyClosed = new AtomicBoolean();
    HttpServer server = respondingServer(status, requests);
    Profile profile =
        new Profile(
            1, "http://127.0.0.1:" + server.getAddress().getPort(), "TEST_ONLY_TOKEN", null, null);
    PoolingHttpClientConnectionManager connections = new PoolingHttpClientConnectionManager();
    try (Transport transport =
        new Transport(
            profile,
            ClientOptions.builder().build(),
            () ->
                failingBodyClient(
                    connections,
                    () -> {
                      InterruptedIOException failure =
                          new InterruptedIOException("TEST_ONLY_TOKEN");
                      failure.initCause(new InterruptedException("TEST_ONLY_TOKEN"));
                      return failure;
                    },
                    bodyClosed),
            Clock.systemUTC(),
            seconds -> fail("Cancellation must not retry"))) {
      CancellationException error =
          assertThrows(
              CancellationException.class,
              () -> transport.get(List.of("shares"), Map.of(), value -> value));
      assertTrue(Thread.currentThread().isInterrupted());
      assertNull(error.getCause());
      assertFalse(error.toString().contains("TEST_ONLY_TOKEN"));
      assertEquals(1, requests.get());
      assertTrue(bodyClosed.get());
      assertEquals(0, connections.getTotalStats().getLeased());
    } finally {
      Thread.interrupted();
      connections.close();
      server.stop(0);
    }
  }

  @Test
  void interruptionDuringBackoffRestoresFlagAndStopsAfterResponseRelease() throws Exception {
    AtomicInteger requests = new AtomicInteger();
    HttpServer server = respondingServer(503, requests);
    Profile profile =
        new Profile(
            1, "http://127.0.0.1:" + server.getAddress().getPort(), "TEST_ONLY_TOKEN", null, null);
    PoolingHttpClientConnectionManager connections = new PoolingHttpClientConnectionManager();
    List<Integer> waits = new ArrayList<>();
    try (Transport transport =
        new Transport(
            profile,
            ClientOptions.builder().build(),
            () ->
                HttpClients.custom()
                    .disableAutomaticRetries()
                    .setConnectionManager(connections)
                    .build(),
            Clock.systemUTC(),
            seconds -> {
              waits.add(seconds);
              assertEquals(0, connections.getTotalStats().getLeased());
              throw new InterruptedException("TEST_ONLY_TOKEN");
            })) {
      CancellationException error =
          assertThrows(
              CancellationException.class,
              () -> transport.get(List.of("shares"), Map.of(), value -> value));
      assertTrue(Thread.currentThread().isInterrupted());
      assertNull(error.getCause());
      assertFalse(error.toString().contains("TEST_ONLY_TOKEN"));
      assertEquals(1, requests.get());
      assertEquals(List.of(1), waits);
    } finally {
      Thread.interrupted();
      connections.close();
      server.stop(0);
    }
  }

  @Test
  void readTimeoutRemainsRetryable() throws Exception {
    AtomicInteger requests = new AtomicInteger();
    AtomicBoolean bodyClosed = new AtomicBoolean();
    HttpServer server = respondingServer(200, requests);
    Profile profile =
        new Profile(
            1, "http://127.0.0.1:" + server.getAddress().getPort(), "TEST_ONLY_TOKEN", null, null);
    PoolingHttpClientConnectionManager connections = new PoolingHttpClientConnectionManager();
    List<Integer> waits = new ArrayList<>();
    try (Transport transport =
        new Transport(
            profile,
            ClientOptions.builder().build(),
            () ->
                failingBodyClient(
                    connections, () -> new SocketTimeoutException("TEST_ONLY_TOKEN"), bodyClosed),
            Clock.systemUTC(),
            waits::add)) {
      OpenSharingException error =
          assertThrows(
              OpenSharingException.class,
              () -> transport.get(List.of("shares"), Map.of(), value -> value));
      assertEquals("NETWORK_ERROR", error.getCode());
      assertEquals(200, error.getHttpStatus());
      assertNull(error.getCause());
      assertFalse(error.toString().contains("TEST_ONLY_TOKEN"));
      assertFalse(Thread.currentThread().isInterrupted());
      assertEquals(4, requests.get());
      assertEquals(List.of(1, 2, 4), waits);
      assertTrue(bodyClosed.get());
      assertEquals(0, connections.getTotalStats().getLeased());
    } finally {
      connections.close();
      server.stop(0);
    }
  }

  private static HttpServer respondingServer(int status, AtomicInteger requests)
      throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/shares",
        exchange -> {
          requests.incrementAndGet();
          byte[] body = "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(status, body.length);
          try (var output = exchange.getResponseBody()) {
            output.write(body);
          }
        });
    server.start();
    return server;
  }

  private static CloseableHttpClient failingBodyClient(
      PoolingHttpClientConnectionManager connections,
      Supplier<IOException> failure,
      AtomicBoolean bodyClosed) {
    return HttpClients.custom()
        .disableAutomaticRetries()
        .setConnectionManager(connections)
        .addInterceptorLast(
            (HttpResponseInterceptor)
                (response, context) ->
                    response.setEntity(
                        new HttpEntityWrapper(response.getEntity()) {
                          @Override
                          public InputStream getContent() throws IOException {
                            return new FilterInputStream(super.getContent()) {
                              @Override
                              public int read(byte[] bytes, int offset, int length)
                                  throws IOException {
                                throw failure.get();
                              }

                              @Override
                              public void close() throws IOException {
                                bodyClosed.set(true);
                                super.close();
                              }
                            };
                          }
                        }))
        .build();
  }

  @Test
  void dnsFailureExhaustsRetriesWithoutLeakingNativeError() throws Exception {
    Profile profile =
        new Profile(1, "http://dns-test.invalid/open-sharing", "TEST_ONLY_TOKEN", null, null);
    AtomicInteger attempts = new AtomicInteger();
    List<Integer> waits = new ArrayList<>();
    try (Transport transport =
        new Transport(
            profile,
            ClientOptions.builder().build(),
            () ->
                HttpClients.custom()
                    .disableAutomaticRetries()
                    .setDnsResolver(
                        host -> {
                          attempts.incrementAndGet();
                          throw new UnknownHostException("TEST_ONLY_TOKEN");
                        })
                    .build(),
            Clock.systemUTC(),
            waits::add)) {
      OpenSharingException error =
          assertThrows(
              OpenSharingException.class,
              () ->
                  transport.get(
                      List.of("shares"), Map.of("pageToken", "a+b /?&="), value -> value));
      assertEquals("NETWORK_ERROR", error.getCode());
      assertEquals("OpenSharing DNS resolution failed.", error.getMessage());
      assertNull(error.getHttpStatus());
      assertNull(error.getServerErrorCode());
      assertNull(error.getCause());
      assertFalse(error.toString().contains("TEST_ONLY_TOKEN"));
      assertEquals(4, attempts.get());
      assertEquals(List.of(1, 2, 4), waits);
    }
  }

  @Test
  void dnsRetryStopsWhenRequestSucceeds() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/open-sharing/shares",
        exchange -> {
          byte[] body = "{\"items\":[]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, body.length);
          try (var output = exchange.getResponseBody()) {
            output.write(body);
          }
        });
    server.start();
    AtomicInteger attempts = new AtomicInteger();
    List<Integer> waits = new ArrayList<>();
    Profile profile =
        new Profile(
            1,
            "http://dns-test.invalid:" + server.getAddress().getPort() + "/open-sharing",
            "TEST_ONLY_TOKEN",
            null,
            null);
    try (Transport transport =
        new Transport(
            profile,
            ClientOptions.builder().build(),
            () ->
                HttpClients.custom()
                    .disableAutomaticRetries()
                    .setDnsResolver(
                        host -> {
                          if (attempts.incrementAndGet() == 1)
                            throw new UnknownHostException("TEST_ONLY_TOKEN");
                          return new InetAddress[] {InetAddress.getByName("127.0.0.1")};
                        })
                    .build(),
            Clock.systemUTC(),
            waits::add)) {
      var result = transport.get(List.of("shares"), Map.of(), value -> value);
      assertEquals(0, result.path("items").size());
      assertEquals(2, attempts.get());
      assertEquals(List.of(1), waits);
    } finally {
      server.stop(0);
    }
  }

  @Test
  void refusedConnectionDoesNotRetry() throws Exception {
    try (Socket bound = new Socket()) {
      bound.bind(new InetSocketAddress("127.0.0.1", 0));
      Profile profile =
          new Profile(1, "http://127.0.0.1:" + bound.getLocalPort(), "TEST_ONLY_TOKEN", null, null);
      AtomicInteger attempts = new AtomicInteger();
      try (Transport transport =
          new Transport(
              profile,
              ClientOptions.builder().build(),
              () ->
                  HttpClients.custom()
                      .disableAutomaticRetries()
                      .addInterceptorFirst(
                          (org.apache.http.HttpRequestInterceptor)
                              (request, context) -> attempts.incrementAndGet())
                      .build(),
              Clock.systemUTC(),
              seconds -> fail("Connection refusal must not wait or retry"))) {
        OpenSharingException error =
            assertThrows(
                OpenSharingException.class,
                () -> transport.get(List.of("shares"), Map.of(), value -> value));
        assertEquals("NETWORK_ERROR", error.getCode());
        assertEquals("OpenSharing connection refused.", error.getMessage());
        assertNull(error.getHttpStatus());
        assertNull(error.getServerErrorCode());
        assertNull(error.getCause());
        assertFalse(error.toString().contains("TEST_ONLY_TOKEN"));
        assertEquals(1, attempts.get());
      }
    }
  }
}
