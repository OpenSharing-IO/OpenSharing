package io.opensharing.client.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.opensharing.client.ClientOptions;
import io.opensharing.client.OpenSharingException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NoRouteToHostException;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLProtocolException;
import org.apache.http.HttpHost;
import org.apache.http.HttpRequest;
import org.apache.http.HttpResponseInterceptor;
import org.apache.http.HttpVersion;
import org.apache.http.NoHttpResponseException;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.utils.URLEncodedUtils;
import org.apache.http.conn.ClientConnectionManager;
import org.apache.http.entity.BasicHttpEntity;
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.entity.HttpEntityWrapper;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.impl.conn.PoolingHttpClientConnectionManager;
import org.apache.http.message.BasicHttpResponse;
import org.apache.http.params.HttpParams;
import org.apache.http.protocol.HttpContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class TransportTest {
  @ParameterizedTest
  @CsvSource({
    "GET,retry",
    "GET,expired_before",
    "GET,expired_during",
    "POST,retry",
    "POST,expired_before",
    "POST,expired_during"
  })
  void authenticationRunsPerAttemptBetweenExpirationChecks(String method, String phase) {
    Instant expiry = Instant.parse("2030-01-01T00:00:00Z");
    AtomicReference<Instant> now =
        new AtomicReference<>(phase.equals("expired_before") ? expiry : expiry.minusSeconds(1));
    AtomicInteger calls = new AtomicInteger();
    List<String> sent = new ArrayList<>();
    List<Integer> waits = new ArrayList<>();
    Profile profile = new Profile(1, PROFILE.endpoint(), PROFILE.bearerToken(), expiry, null);
    try (Transport transport =
        new Transport(
            profile,
            ClientOptions.builder().build(),
            () ->
                client(
                    request -> {
                      sent.add(request.getFirstHeader("Authorization").getValue());
                      return new Response(sent.size() == 1 ? 503 : 200, "{}", false);
                    }),
            clock(now),
            waits::add,
            () -> {
              if (phase.equals("expired_during")) now.set(expiry);
              return "Bearer TEST_ONLY_TOKEN_" + calls.incrementAndGet();
            })) {
      assertEquals(0, calls.get());
      Supplier<JsonNode> send =
          () ->
              method.equals("POST")
                  ? transport.post(List.of("credentials"), value -> value)
                  : transport.get(List.of("shares"), Map.of(), value -> value);
      if (phase.equals("retry")) {
        assertEquals("{}", send.get().toString());
        assertEquals(2, calls.get());
        assertEquals(List.of("Bearer TEST_ONLY_TOKEN_1", "Bearer TEST_ONLY_TOKEN_2"), sent);
        assertEquals(List.of(1), waits);
      } else {
        OpenSharingException error = assertThrows(OpenSharingException.class, send::get);
        assertEquals("PROFILE_TOKEN_EXPIRED", error.getCode());
        assertEquals(phase.equals("expired_before") ? 0 : 1, calls.get());
        assertEquals(List.of(), sent);
        assertEquals(List.of(), waits);
      }
    }
  }

  @Test
  void retriesWhenReusedConnectionClosesWithoutAResponse() throws Exception {
    List<InetSocketAddress> connections = new CopyOnWriteArrayList<>();
    List<URI> requests = new CopyOnWriteArrayList<>();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/shares",
        exchange -> {
          connections.add(exchange.getRemoteAddress());
          requests.add(exchange.getRequestURI());
          if (requests.size() == 2) {
            exchange.close();
            return;
          }
          byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, body.length);
          try (var output = exchange.getResponseBody()) {
            output.write(body);
          }
        });
    server.start();
    List<Integer> waits = new ArrayList<>();
    Profile profile =
        new Profile(
            1, "http://127.0.0.1:" + server.getAddress().getPort(), "TEST_ONLY_TOKEN", null, null);
    try (Transport transport =
        new Transport(
            profile,
            ClientOptions.builder().connectTimeoutSeconds(1).readTimeoutSeconds(1).build(),
            () -> HttpClients.custom().disableAutomaticRetries().build(),
            Clock.systemUTC(),
            waits::add)) {
      for (int call = 0; call < 2; call++) {
        assertEquals(
            "{}",
            transport.get(List.of("shares"), Map.of("pageToken", "a+b /?&="), value -> value)
                .toString());
      }
      assertEquals(3, requests.size());
      assertEquals(1L, requests.stream().distinct().count());
      assertEquals(connections.get(0), connections.get(1));
      assertNotEquals(connections.get(1), connections.get(2));
      assertEquals(List.of(1), waits);
    } finally {
      server.stop(0);
    }
  }

  @ParameterizedTest
  @CsvSource({
    "no_response, true", "no_response, false",
    "reset, true", "reset, false",
    "broken_pipe, true", "broken_pipe, false"
  })
  void connectionLossRetriesSameRequestAndRetainsSafeFinalError(String kind, boolean recover) {
    IOException failure =
        switch (kind) {
          case "no_response" -> new NoHttpResponseException("TEST_ONLY_TOKEN");
          case "reset" -> new SocketException("Connection reset by peer: TEST_ONLY_TOKEN");
          case "broken_pipe" ->
              new SocketException("Broken pipe (Write failed): TEST_ONLY_TOKEN");
          default -> throw new AssertionError(kind);
        };
    List<String> requests = new ArrayList<>();
    List<Integer> waits = new ArrayList<>();
    try (Transport transport =
        transport(
            request -> {
              requests.add(request.getRequestLine().getUri());
              if (!recover || requests.size() == 1) throw failure;
              return new Response(200, "{}", false);
            },
            waits)) {
      if (recover) {
        assertEquals(
            "{}",
            transport.get(List.of("shares"), Map.of("pageToken", "a+b /?&="), value -> value)
                .toString());
      } else {
        OpenSharingException error =
            assertThrows(
                OpenSharingException.class,
                () -> transport.get(
                    List.of("shares"), Map.of("pageToken", "a+b /?&="), value -> value));
        assertEquals("NETWORK_ERROR", error.getCode());
        assertNull(error.getHttpStatus());
        assertNull(error.getServerErrorCode());
        assertSafe(error);
      }
      assertEquals(recover ? 2 : 4, requests.size());
      assertEquals(1L, requests.stream().distinct().count());
      assertEquals(recover ? List.of(1) : List.of(1, 2, 4), waits);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  @ResourceLock(Resources.SYSTEM_PROPERTIES)
  void honorsJvmProxyAndBypassSettings(boolean bypass) throws Exception {
    AtomicInteger originRequests = new AtomicInteger(), proxyRequests = new AtomicInteger();
    HttpServer origin = respondingServer(200, originRequests);
    HttpServer proxy = respondingServer(200, proxyRequests);
    Map<String, String> previous = new HashMap<>();
    for (String key : List.of("http.proxyHost", "http.proxyPort", "http.nonProxyHosts")) {
      previous.put(key, System.getProperty(key));
    }
    try {
      System.setProperty("http.proxyHost", "127.0.0.1");
      System.setProperty("http.proxyPort", Integer.toString(proxy.getAddress().getPort()));
      System.setProperty("http.nonProxyHosts", bypass ? "127.0.0.1" : "");
      Profile profile =
          new Profile(
              1, "http://127.0.0.1:" + origin.getAddress().getPort(), "TEST_ONLY_TOKEN", null, null);
      try (Transport transport = new Transport(profile, ClientOptions.builder().build())) {
        assertEquals("{}", transport.get(List.of("shares"), Map.of(), value -> value).toString());
      }
      assertEquals(bypass ? 1 : 0, originRequests.get());
      assertEquals(bypass ? 0 : 1, proxyRequests.get());
    } finally {
      previous.forEach(
          (key, value) -> {
            if (value == null) System.clearProperty(key);
            else System.setProperty(key, value);
          });
      origin.stop(0);
      proxy.stop(0);
    }
  }

  @ParameterizedTest
  @CsvSource({"301, false", "302, false", "303, false", "307, false", "308, false", "302, true"})
  void redirectsAreNotFollowed(int status, boolean sameOrigin) throws Exception {
    HttpServer origin = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    HttpServer destination = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    AtomicInteger requests = new AtomicInteger(), redirected = new AtomicInteger();
    AtomicReference<String> authorization = new AtomicReference<>();
    HttpServer target = sameOrigin ? origin : destination;
    String location = "http://127.0.0.1:" + target.getAddress().getPort() + "/destination";
    try {
      for (HttpServer server : List.of(origin, destination)) {
        server.createContext(
            "/destination",
            exchange -> {
              redirected.incrementAndGet();
              byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
              exchange.sendResponseHeaders(200, body.length);
              try (var output = exchange.getResponseBody()) {
                output.write(body);
              }
            });
      }
      origin.createContext(
          "/shares",
          exchange -> {
            requests.incrementAndGet();
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.getResponseHeaders().set("Location", location);
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
          });
      origin.start();
      destination.start();
      Profile profile =
          new Profile(
              1, "http://127.0.0.1:" + origin.getAddress().getPort(), "TEST_ONLY_TOKEN", null, null);
      try (Transport transport = new Transport(profile, ClientOptions.builder().build())) {
        OpenSharingException error =
            assertThrows(
                OpenSharingException.class,
                () -> transport.get(List.of("shares"), Map.of(), value -> value));
        assertEquals("SERVER_ERROR", error.getCode());
        assertEquals(status, error.getHttpStatus());
        assertNull(error.getServerErrorCode());
        assertNull(error.getCause());
        assertFalse(error.toString().contains("TEST_ONLY_TOKEN"));
      }
      assertEquals(1, requests.get());
      assertEquals("Bearer TEST_ONLY_TOKEN", authorization.get());
      assertEquals(0, redirected.get());
    } finally {
      origin.stop(0);
      destination.stop(0);
    }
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

  static List<SSLException> tlsFailures() {
    return List.of(
        new SSLHandshakeException("protocol negotiation failed: TEST_ONLY_TOKEN"),
        new SSLProtocolException("protocol error: TEST_ONLY_TOKEN"),
        new SSLPeerUnverifiedException("certificate validation failed: TEST_ONLY_TOKEN"));
  }

  @ParameterizedTest
  @MethodSource("tlsFailures")
  void tlsFailureIsSafeAndDoesNotRetry(SSLException failure) {
    AtomicInteger attempts = new AtomicInteger();
    List<Integer> waits = new ArrayList<>();
    try (Transport transport =
        transport(
            request -> {
              attempts.incrementAndGet();
              throw failure;
            },
            waits)) {
      OpenSharingException error =
          assertThrows(
              OpenSharingException.class,
              () -> transport.get(List.of("shares"), Map.of(), value -> value));
      assertEquals("NETWORK_ERROR", error.getCode());
      assertEquals("OpenSharing TLS connection failed.", error.getMessage());
      assertNull(error.getHttpStatus());
      assertNull(error.getServerErrorCode());
      assertSafe(error);
      assertEquals(1, attempts.get());
      assertTrue(waits.isEmpty());
    }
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
            "http://dns_test.invalid:" + server.getAddress().getPort() + "/open-sharing",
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
                          assertEquals("dns_test.invalid", host);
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

  @ParameterizedTest
  @ValueSource(strings = {"", "a+b /?&=", "a%2Bb"})
  void actualRequestPreservesPrefixSegmentsAndQuery(String token) throws Exception {
    var fixture =
        new ObjectMapper()
            .readTree(Path.of("..", "test-fixtures", "transport", "path-segments.json").toFile());
    List<String> segments = new ArrayList<>();
    fixture.get("segments").forEach(segment -> segments.add(segment.textValue()));
    AtomicReference<URI> target = new AtomicReference<>();
    AtomicReference<String> auth = new AtomicReference<>();
    AtomicReference<byte[]> body = new AtomicReference<>();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          target.set(exchange.getRequestURI());
          auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
          body.set(exchange.getRequestBody().readAllBytes());
          byte[] result = "{}".getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, result.length);
          try (var output = exchange.getResponseBody()) {
            output.write(result);
          }
          exchange.close();
        });
    server.start();
    Profile profile =
        new Profile(
            1,
            "http://127.0.0.1:" + server.getAddress().getPort() + "/open%2f%73haring//v1",
            "TEST_ONLY_TOKEN",
            null,
            null);
    Map<String, String> query =
        token.isEmpty() ? Map.of() : Map.of("maxResults", "0", "pageToken", token);
    try (Transport transport = new Transport(profile, ClientOptions.builder().build())) {
      assertEquals("{}", transport.get(segments, query, value -> value).toString());
      assertEquals(
          "/open%2F%73haring//v1" + fixture.get("encodedPath").textValue(),
          target.get().getRawPath().replace("%2f", "%2F"));
      Map<String, String> decoded = new java.util.HashMap<>();
      URLEncodedUtils.parse(target.get(), StandardCharsets.UTF_8)
          .forEach(param -> decoded.put(param.getName(), param.getValue()));
      assertEquals(query, decoded);
      assertNull(target.get().getFragment());
      assertEquals("Bearer TEST_ONLY_TOKEN", auth.get());
      org.junit.jupiter.api.Assertions.assertArrayEquals(new byte[0], body.get());
    } finally {
      server.stop(0);
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {400, 401, 403, 404, 429, 500, 501, 503, 599})
  void statusControlsRetriesAndRetainsFinalError(int status) {
    List<Integer> waits = new ArrayList<>();
    List<Response> responses = new ArrayList<>();
    List<URI> urls = new ArrayList<>();
    try (Transport transport =
        new Transport(
            PROFILE,
            ClientOptions.builder().connectTimeoutSeconds(7).readTimeoutSeconds(9).build(),
            () ->
                client(
                    request -> {
                      HttpGet get = (HttpGet) request;
                      assertEquals(7000, get.getConfig().getConnectTimeout());
                      assertEquals(9000, get.getConfig().getSocketTimeout());
                      urls.add(get.getURI());
                      Response result =
                          new Response(
                              status,
                              "{\"errorCode\":\"NEW_PROVIDER_ERROR\",\"message\":\"failure "
                                  + responses.size()
                                  + "\",\"future\":null}",
                              false);
                      responses.add(result);
                      return result;
                    }),
            Clock.systemUTC(),
            waits::add)) {
      OpenSharingException error =
          assertThrows(
              OpenSharingException.class,
              () ->
                  transport.get(
                      List.of("shares"), Map.of("pageToken", "a+b /?&="), value -> value));
      int attempts = status == 429 || status >= 500 ? 4 : 1;
      assertEquals("SERVER_ERROR", error.getCode());
      assertEquals(status, error.getHttpStatus());
      assertEquals("NEW_PROVIDER_ERROR", error.getServerErrorCode());
      assertEquals("failure " + (attempts - 1), error.getMessage());
      assertEquals(attempts, responses.size());
      assertEquals(List.of(1, 2, 4).subList(0, attempts - 1), waits);
      assertEquals(1, urls.stream().distinct().count());
      responses.forEach(result -> assertEquals(1, result.closes));
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "<html>bad</html>",
        "[]",
        "null",
        "{}",
        "{\"errorCode\":null,\"message\":\"bad\"}",
        "{\"errorCode\":123,\"message\":\"bad\"}",
        "{\"errorCode\":\"BAD\"}",
        "{\"errorCode\":\"BAD\",\"message\":false}"
      })
  void unreadableErrorBodyKeepsStatusPolicy(String body) {
    for (int status : List.of(403, 503)) {
      AtomicInteger sends = new AtomicInteger();
      try (Transport transport =
          transport(
              request -> {
                sends.incrementAndGet();
                return new Response(status, body, false);
              },
              new ArrayList<>())) {
        OpenSharingException error =
            assertThrows(
                OpenSharingException.class,
                () -> transport.get(List.of("shares"), Map.of(), value -> value));
        assertEquals("SERVER_ERROR", error.getCode());
        assertEquals(status, error.getHttpStatus());
        assertNull(error.getServerErrorCode());
        assertEquals(
            "OpenSharing request failed with HTTP status " + status + ".", error.getMessage());
        assertEquals(status == 503 ? 4 : 1, sends.get());
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"before_request", "during_setup", "backoff"})
  void expirationPreventsNextDispatch(String phase) {
    Instant expiry = Instant.parse("2030-01-01T00:00:00Z");
    AtomicReference<Instant> now =
        new AtomicReference<>(phase.equals("before_request") ? expiry : expiry.minusSeconds(1));
    AtomicInteger creations = new AtomicInteger();
    AtomicInteger sends = new AtomicInteger();
    List<Integer> waits = new ArrayList<>();
    Profile profile =
        new Profile(
            1, PROFILE.endpoint(), PROFILE.bearerToken(), expiry, null);
    try (Transport transport =
        new Transport(
            profile,
            ClientOptions.builder().build(),
            () -> {
              creations.incrementAndGet();
              if (phase.equals("during_setup")) now.set(expiry);
              return client(
                  request -> {
                    sends.incrementAndGet();
                    return new Response(503, "{}", false);
                  });
            },
            clock(now),
            seconds -> {
              waits.add(seconds);
              now.set(expiry);
            })) {
      OpenSharingException error =
          assertThrows(
              OpenSharingException.class,
              () -> transport.get(List.of("shares"), Map.of(), value -> value));
      assertEquals("PROFILE_TOKEN_EXPIRED", error.getCode());
      assertEquals("expirationTime", error.getField());
      assertEquals(1, creations.get());
      assertEquals(phase.equals("backoff") ? 1 : 0, sends.get());
      assertEquals(phase.equals("backoff") ? List.of(1) : List.of(), waits);
    }
  }

  @Test
  void elapsedTimeDoesNotAddRetryDeadline() {
    AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2030-01-01T00:00:00Z"));
    AtomicInteger sends = new AtomicInteger();
    List<Integer> waits = new ArrayList<>();
    try (Transport transport =
        new Transport(
            PROFILE,
            ClientOptions.builder().build(),
            () ->
                client(
                    request -> {
                      if (sends.incrementAndGet() == 1) {
                        now.updateAndGet(value -> value.plusSeconds(600));
                        throw new java.net.SocketException("Connection reset");
                      }
                      return new Response(200, "{}", false);
                    }),
            clock(now),
            waits::add)) {
      assertEquals("{}", transport.get(List.of("shares"), Map.of(), value -> value).toString());
      assertEquals(2, sends.get());
      assertEquals(List.of(1), waits);
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {-1, 0, 1})
  void expirationBoundaryControlsDispatch(int nanosFromExpiration) {
    Instant boundary = Instant.parse("2030-01-01T00:00:00.123456789Z");
    AtomicReference<Instant> now = new AtomicReference<>(boundary.plusNanos(nanosFromExpiration));
    AtomicInteger sends = new AtomicInteger();
    Profile profile = new Profile(1, PROFILE.endpoint(), PROFILE.bearerToken(), boundary, null);
    try (Transport transport =
        new Transport(
            profile,
            ClientOptions.builder().build(),
            () ->
                client(
                    request -> {
                      sends.incrementAndGet();
                      return new Response(200, "{}", false);
                    }),
            clock(now),
            seconds -> fail("Unexpected retry"))) {
      if (nanosFromExpiration < 0) {
        assertEquals("{}", transport.get(List.of("shares"), Map.of(), value -> value).toString());
        assertEquals(1, sends.get());
      } else {
        OpenSharingException error =
            assertThrows(
                OpenSharingException.class,
                () -> transport.get(List.of("shares"), Map.of(), value -> value));
        assertEquals("PROFILE_TOKEN_EXPIRED", error.getCode());
        assertEquals("expirationTime", error.getField());
        assertEquals(
            "The profile's bearer token expired at 2030-01-01T00:00:00.123456789Z.",
            error.getMessage());
        assertEquals(0, sends.get());
      }
    }
  }

  private static Clock clock(AtomicReference<Instant> now) {
    return new Clock() {
      public ZoneId getZone() {
        return ZoneOffset.UTC;
      }

      public Clock withZone(ZoneId zone) {
        throw new UnsupportedOperationException();
      }

      public Instant instant() {
        return now.get();
      }
    };
  }

  @ParameterizedTest
  @ValueSource(strings = {"TEST_ONLY_TOKEN\n", "TEST_ONLY_TOKEN\r", "TEST_ONLY_TOKEN\u2603"})
  void invalidAuthHeadersAreSafelyRejectedBeforeSend(String token) {
    AtomicInteger sends = new AtomicInteger();
    List<Integer> waits = new ArrayList<>();
    Profile profile = new Profile(1, PROFILE.endpoint(), token, null, null);
    try (Transport transport =
        new Transport(
            profile,
            ClientOptions.builder().build(),
            () ->
                client(
                    request -> {
                      sends.incrementAndGet();
                      return new Response(200, "{}", false);
                    }),
            Clock.systemUTC(),
            waits::add)) {
      OpenSharingException error =
          assertThrows(
              OpenSharingException.class,
              () -> transport.get(List.of("shares"), Map.of(), value -> value));
      assertEquals("CLIENT_ERROR", error.getCode());
      assertNull(error.getHttpStatus());
      assertSafe(error);
      assertEquals(0, sends.get());
      assertEquals(List.of(), waits);
    }
  }

  @Test
  void sessionSetupFailureIsSafeAndOnlyLaterConstructionRetriesSetup() {
    AtomicInteger creations = new AtomicInteger();
    List<Integer> waits = new ArrayList<>();
    Response response = new Response(200, "{}", false);
    Supplier<Transport> create =
        () -> new Transport(
            PROFILE,
            ClientOptions.builder().build(),
            () -> {
              if (creations.incrementAndGet() == 1) {
                throw new org.apache.http.ssl.SSLInitializationException("TEST_ONLY_TOKEN", null);
              }
              return client(request -> response);
            },
            Clock.systemUTC(),
            waits::add);
    OpenSharingException error = assertThrows(OpenSharingException.class, create::get);
    assertEquals("CLIENT_ERROR", error.getCode());
    assertNull(error.getHttpStatus());
    assertSafe(error);
    assertEquals(1, creations.get());
    assertEquals(0, response.closes);
    assertEquals(List.of(), waits);
    try (Transport transport = create.get()) {
      assertEquals("{}", transport.get(List.of("shares"), Map.of(), value -> value).toString());
      assertEquals(2, creations.get());
      assertEquals(1, response.closes);
    }
  }

  @Test
  void programmingAndFatalSetupFailuresRemainNative() {
    for (Throwable original :
        List.of(
            new IllegalArgumentException("programming error"),
            new OutOfMemoryError("allocation failed"))) {
      assertSame(
          original,
          assertThrows(
              original.getClass(),
              () -> new Transport(
                  PROFILE,
                  ClientOptions.builder().build(),
                  () -> {
                    if (original instanceof RuntimeException runtime) throw runtime;
                    throw (Error) original;
                  },
                  Clock.systemUTC(),
                  seconds -> fail("Must not retry setup"))));
    }
  }

  private static final Profile PROFILE =
      new Profile(1, "https://provider.example", "TEST_ONLY_TOKEN", null, null);

  @Test
  void otherNetworkIoFailureDoesNotRetry() {
    AtomicInteger attempts = new AtomicInteger();
    List<Integer> waits = new ArrayList<>();
    try (Transport transport =
        transport(
            request -> {
              attempts.incrementAndGet();
              throw new NoRouteToHostException("TEST_ONLY_TOKEN");
            },
            waits)) {
      OpenSharingException error =
          assertThrows(
              OpenSharingException.class,
              () -> transport.get(List.of("shares"), Map.of(), value -> value));
      assertEquals("NETWORK_ERROR", error.getCode());
      assertNull(error.getHttpStatus());
      assertNull(error.getServerErrorCode());
      assertSafe(error);
      assertEquals(1, attempts.get());
      assertEquals(List.of(), waits);
    }
  }

  @ParameterizedTest
  @CsvSource({"200,1,NETWORK_ERROR", "403,1,SERVER_ERROR", "503,4,SERVER_ERROR"})
  void otherBodyIoFailurePreservesStatusPolicy(int status, int attempts, String code) {
    List<Response> responses = new ArrayList<>();
    List<Integer> waits = new ArrayList<>();
    try (Transport transport =
        transport(
            request -> {
              Response response = new Response(status, "{}", false);
              BasicHttpEntity entity = new BasicHttpEntity();
              entity.setContent(
                  new FilterInputStream(new java.io.ByteArrayInputStream(new byte[0])) {
                    @Override
                    public int read(byte[] buffer, int offset, int length) throws IOException {
                      throw new org.apache.http.ConnectionClosedException("TEST_ONLY_TOKEN");
                    }
                  });
              response.setEntity(entity);
              responses.add(response);
              return response;
            },
            waits)) {
      OpenSharingException error =
          assertThrows(
              OpenSharingException.class,
              () -> transport.get(List.of("shares"), Map.of(), value -> value));
      assertEquals(code, error.getCode());
      assertEquals(status, error.getHttpStatus());
      assertNull(error.getServerErrorCode());
      assertSafe(error);
      assertEquals(attempts, responses.size());
      assertEquals(List.of(1, 2, 4).subList(0, attempts - 1), waits);
      for (Response response : responses) assertEquals(1, response.closes);
    }
  }

  @ParameterizedTest
  @CsvSource({"200,CLIENT_ERROR", "403,SERVER_ERROR"})
  void responseCleanupFailurePreservesErrorClassification(int status, String code) {
    Response response = new Response(status, "{}", true);
    List<Integer> waits = new ArrayList<>();
    try (Transport transport = transport(request -> response, waits)) {
      OpenSharingException error =
          assertThrows(
              OpenSharingException.class,
              () -> transport.get(List.of("shares"), Map.of(), value -> value));
      assertEquals(code, error.getCode());
      assertSafe(error);
      if (status == 403) {
        assertEquals(403, error.getHttpStatus());
        assertEquals(1, error.getSuppressed().length);
        assertSafe(error.getSuppressed()[0]);
      } else {
        assertNull(error.getHttpStatus());
      }
      assertEquals(1, response.closes);
      assertEquals(List.of(), waits);
    }
  }

  @Test
  void cleanupDoesNotReplaceDecodeErrorOrCancellation() {
    for (RuntimeException original :
        List.of(
            new OpenSharingException("INVALID_RESPONSE", "Invalid response."),
            new CancellationException())) {
      Response response = new Response(200, "{}", true);
      try (Transport transport = transport(request -> response, new ArrayList<>())) {
        RuntimeException error =
            assertThrows(
                RuntimeException.class,
                () ->
                    transport.get(
                        List.of("shares"),
                        Map.of(),
                        value -> {
                          throw original;
                        }));
        assertSame(original, error);
        assertEquals(1, response.closes);
        assertEquals(1, error.getSuppressed().length);
        assertSafe(error.getSuppressed()[0]);
      }
    }
  }

  @Test
  void cleanupFailureDoesNotChangeRetryPolicy() {
    List<Integer> waits = new ArrayList<>();
    Response failed = new Response(503, "{}", true);
    Response success = new Response(200, "{}", false);
    AtomicInteger attempts = new AtomicInteger();
    try (Transport transport =
        transport(request -> attempts.incrementAndGet() == 1 ? failed : success, waits)) {
      assertEquals("{}", transport.get(List.of("shares"), Map.of(), value -> value).toString());
      assertEquals(2, attempts.get());
      assertEquals(List.of(1), waits);
      assertEquals(1, failed.closes);
      assertEquals(1, success.closes);
    }
  }

  @Test
  void programmingErrorsAreNotNetworkFallback() {
    IllegalArgumentException original = new IllegalArgumentException("programming error");
    try (Transport transport =
        transport(
            request -> {
              throw original;
            },
            new ArrayList<>())) {
      assertSame(
          original,
          assertThrows(
              IllegalArgumentException.class,
              () -> transport.get(List.of("shares"), Map.of(), value -> value)));
    }
  }

  @Test
  void serverErrorDoesNotExposeTokenOrPresignedUrl() {
    Response response =
        new Response(
            403,
            "{\"errorCode\":\"DENIED\",\"message\":\"TEST_ONLY_TOKEN"
                + " https://storage.example/a?signature=secret\"}",
            false);
    try (Transport transport = transport(request -> response, new ArrayList<>())) {
      OpenSharingException error =
          assertThrows(
              OpenSharingException.class,
              () -> transport.get(List.of("shares"), Map.of(), value -> value));
      assertSafe(error);
      assertFalse(error.getMessage().contains("https://storage.example"));
      assertFalse(error.getMessage().contains("signature=secret"));
    }
  }

  private static void assertSafe(Throwable error) {
    assertNull(error.getCause());
    assertFalse(error.toString().contains("TEST_ONLY_TOKEN"));
  }

  @FunctionalInterface
  private interface Exchange {
    CloseableHttpResponse execute(HttpRequest request) throws IOException;
  }

  private static Transport transport(Exchange exchange, List<Integer> waits) {
    return new Transport(
        PROFILE,
        ClientOptions.builder().build(),
        () -> client(exchange),
        Clock.systemUTC(),
        waits::add);
  }

  @SuppressWarnings("deprecation")
  private static CloseableHttpClient client(Exchange exchange) {
    return new CloseableHttpClient() {
      @Override
      protected CloseableHttpResponse doExecute(
          HttpHost host, HttpRequest request, HttpContext context) throws IOException {
        return exchange.execute(request);
      }

      @Override
      public void close() {}

      @Override
      public HttpParams getParams() {
        throw new UnsupportedOperationException();
      }

      @Override
      public ClientConnectionManager getConnectionManager() {
        throw new UnsupportedOperationException();
      }
    };
  }

  private static final class Response extends BasicHttpResponse implements CloseableHttpResponse {
    private final boolean failClose;
    private int closes;

    Response(int status, String body, boolean failClose) {
      super(HttpVersion.HTTP_1_1, status, "test");
      setEntity(new ByteArrayEntity(body.getBytes(StandardCharsets.UTF_8)));
      this.failClose = failClose;
    }

    @Override
    public void close() throws IOException {
      closes++;
      if (failClose) throw new IOException("TEST_ONLY_TOKEN");
    }
  }
}
