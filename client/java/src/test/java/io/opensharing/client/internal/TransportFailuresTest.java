package io.opensharing.client.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.opensharing.client.ClientOptions;
import io.opensharing.client.OpenSharingException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.net.NoRouteToHostException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.http.HttpHost;
import org.apache.http.HttpRequest;
import org.apache.http.HttpVersion;
import org.apache.http.client.methods.CloseableHttpResponse;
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

class TransportFailuresTest {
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
