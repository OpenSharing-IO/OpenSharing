package io.opensharing.client.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

import com.sun.net.httpserver.HttpServer;
import io.opensharing.client.ClientOptions;
import io.opensharing.client.OpenSharingException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.NoRouteToHostException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.http.HttpHost;
import org.apache.http.HttpRequest;
import org.apache.http.HttpVersion;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.utils.URLEncodedUtils;
import org.apache.http.conn.ClientConnectionManager;
import org.apache.http.entity.BasicHttpEntity;
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.message.BasicHttpResponse;
import org.apache.http.params.HttpParams;
import org.apache.http.protocol.HttpContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class TransportFailuresTest {
  @ParameterizedTest
  @ValueSource(strings = {"", "a+b /?&=", "a%2Bb"})
  void actualRequestPreservesPrefixSegmentsAndQuery(String token) throws Exception {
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
      assertEquals(
          "{}", transport.get(List.of("shares", "a/b %"), query, value -> value).toString());
      assertEquals(
          "/open%2F%73haring//v1/shares/a%2Fb%20%25",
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
  @ValueSource(strings = {"before_setup", "during_setup", "backoff"})
  void expirationPreventsNextDispatch(String phase) {
    Instant expiry = Instant.parse("2030-01-01T00:00:00Z");
    AtomicReference<Instant> now =
        new AtomicReference<>(phase.equals("before_setup") ? expiry : expiry.minusSeconds(1));
    AtomicInteger creations = new AtomicInteger();
    AtomicInteger sends = new AtomicInteger();
    List<Integer> waits = new ArrayList<>();
    Profile profile =
        new Profile(
            1, PROFILE.endpoint(), PROFILE.bearerToken(), ExpirationTime.fromInstant(expiry), null);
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
      assertEquals(phase.equals("before_setup") ? 0 : 1, creations.get());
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

  @Test
  void exactFractionControlsDispatch() {
    Instant boundary = Instant.parse("2030-01-01T00:00:00.123456Z");
    AtomicReference<Instant> now = new AtomicReference<>(boundary);
    AtomicInteger sends = new AtomicInteger();
    ExpirationTime expiration =
        new ExpirationTime(boundary.getEpochSecond(), new BigDecimal("0.123456000000000001"));
    Profile profile = new Profile(1, PROFILE.endpoint(), PROFILE.bearerToken(), expiration, null);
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
      transport.get(List.of("shares"), Map.of(), value -> value);
      assertEquals(1, sends.get());
      now.set(boundary.plusNanos(1));
      OpenSharingException error =
          assertThrows(
              OpenSharingException.class,
              () -> transport.get(List.of("shares"), Map.of(), value -> value));
      assertEquals("PROFILE_TOKEN_EXPIRED", error.getCode());
      assertEquals(1, sends.get());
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
  void sessionSetupFailureIsSafeAndOnlyLaterCallRetriesSetup() {
    AtomicInteger creations = new AtomicInteger();
    List<Integer> waits = new ArrayList<>();
    Response response = new Response(200, "{}", false);
    try (Transport transport =
        new Transport(
            PROFILE,
            ClientOptions.builder().build(),
            () -> {
              if (creations.incrementAndGet() == 1) {
                throw new org.apache.http.ssl.SSLInitializationException("TEST_ONLY_TOKEN", null);
              }
              return client(request -> response);
            },
            Clock.systemUTC(),
            waits::add)) {
      OpenSharingException error =
          assertThrows(
              OpenSharingException.class,
              () -> transport.get(List.of("shares"), Map.of(), value -> value));
      assertEquals("CLIENT_ERROR", error.getCode());
      assertNull(error.getHttpStatus());
      assertSafe(error);
      assertEquals(1, creations.get());
      assertEquals(0, response.closes);
      assertEquals(List.of(), waits);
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
      try (Transport transport =
          new Transport(
              PROFILE,
              ClientOptions.builder().build(),
              () -> {
                if (original instanceof RuntimeException runtime) throw runtime;
                throw (Error) original;
              },
              Clock.systemUTC(),
              seconds -> org.junit.jupiter.api.Assertions.fail("Must not retry setup"))) {
        assertSame(
            original,
            assertThrows(
                original.getClass(),
                () -> transport.get(List.of("shares"), Map.of(), value -> value)));
      }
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
