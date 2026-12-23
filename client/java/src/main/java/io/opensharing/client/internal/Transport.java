package io.opensharing.client.internal;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opensharing.client.ClientOptions;
import io.opensharing.client.OpenSharingException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.Function;
import java.util.function.Supplier;
import javax.net.ssl.SSLException;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.utils.URIBuilder;
import org.apache.http.client.utils.URLEncodedUtils;
import org.apache.http.conn.ConnectTimeoutException;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.ssl.SSLInitializationException;

public final class Transport implements AutoCloseable {
  private static final ObjectMapper JSON =
      new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  private final Profile profile;
  private final ClientOptions options;
  private final Supplier<CloseableHttpClient> factory;
  private final Clock clock;
  private final Sleeper sleeper;
  private CloseableHttpClient client;

  @FunctionalInterface
  public interface Sleeper {
    void sleep(int seconds) throws InterruptedException;
  }

  public Transport(Profile profile, ClientOptions options) {
    this(
        profile,
        options,
        () -> HttpClients.custom().disableAutomaticRetries().build(),
        Clock.systemUTC(),
        seconds -> Thread.sleep(seconds * 1000L));
  }

  public Transport(
      Profile profile,
      ClientOptions options,
      Supplier<CloseableHttpClient> factory,
      Clock clock,
      Sleeper sleeper) {
    this.profile = profile;
    this.options = options;
    this.factory = factory;
    this.clock = clock;
    this.sleeper = sleeper;
  }

  public <T> T get(List<String> segments, Map<String, String> query, Function<JsonNode, T> decode) {
    String path = new URIBuilder().setPathSegments(segments).toString();
    URIBuilder parameters = new URIBuilder();
    query.forEach(parameters::addParameter);
    String suffix =
        parameters.getQueryParams().isEmpty()
            ? ""
            : "?" + URLEncodedUtils.format(parameters.getQueryParams(), StandardCharsets.UTF_8);
    URI uri = URI.create(profile.endpoint() + path + suffix);
    for (int attempt = 0; attempt < 4; attempt++) {
      checkExpiration();
      if (client == null) client = createClient();
      String token = profile.bearerToken();
      if (token.indexOf('\r') >= 0
          || token.indexOf('\n') >= 0
          || !StandardCharsets.ISO_8859_1.newEncoder().canEncode(token)) {
        throw new OpenSharingException(
            "CLIENT_ERROR", "Failed to construct OpenSharing HTTP request.");
      }
      HttpGet request = new HttpGet(uri);
      request.setHeader("Authorization", "Bearer " + token);
      request.setConfig(
          RequestConfig.custom()
              .setNormalizeUri(false)
              .setConnectTimeout(options.connectTimeoutSeconds() * 1000)
              .setSocketTimeout(options.readTimeoutSeconds() * 1000)
              .build());
      Integer status = null;
      boolean retry;
      OpenSharingException failure;
      checkExpiration();
      CloseableHttpResponse response = null;
      InputStream input = null;
      Throwable primary = null;
      try {
        try {
          response = client.execute(request);
          status = response.getStatusLine().getStatusCode();
          input = response.getEntity() == null ? null : response.getEntity().getContent();
          byte[] body = input == null ? new byte[0] : input.readAllBytes();
          if (status == 200) {
            JsonNode data;
            try {
              data = JSON.readTree(body);
            } catch (IOException e) {
              throw new OpenSharingException(
                  "INVALID_RESPONSE", "Invalid OpenSharing response.", null, 200, null);
            }
            return decode.apply(data);
          }
          failure = serverError(status, body);
          retry = retryable(status);
        } catch (IOException e) {
          for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof InterruptedException) throw cancelled();
          }
          if (status != null && status != 200) {
            failure = serverError(status, null);
            retry = retryable(status);
          } else {
            String kind = networkKind(e);
            if (kind == null) kind = "network I/O failed";
            failure =
                new OpenSharingException(
                    "NETWORK_ERROR", "OpenSharing " + kind + ".", null, status, null);
            retry =
                kind.equals("connection timed out")
                    || kind.equals("read timed out")
                    || kind.equals("connection reset")
                    || kind.equals("DNS resolution failed");
          }
        }
        primary = failure;
      } catch (RuntimeException | Error e) {
        primary = e;
        throw e;
      } finally {
        release(input, response, primary);
      }
      if (!retry || attempt == 3) throw failure;
      try {
        sleeper.sleep(1 << attempt);
      } catch (InterruptedException e) {
        throw cancelled();
      }
    }
    throw new AssertionError("unreachable");
  }

  private static void release(
      InputStream input, CloseableHttpResponse response, Throwable primary) {
    boolean failed = false;
    try {
      if (input != null) input.close();
    } catch (IOException e) {
      failed = true;
    }
    try {
      if (response != null) response.close();
    } catch (IOException e) {
      failed = true;
    }
    if (failed) {
      OpenSharingException cleanup =
          new OpenSharingException("CLIENT_ERROR", "Failed to release OpenSharing response.");
      if (primary == null) throw cleanup;
      primary.addSuppressed(cleanup);
    }
  }

  private static CancellationException cancelled() {
    Thread.currentThread().interrupt();
    return new CancellationException("OpenSharing request cancelled.");
  }

  private CloseableHttpClient createClient() {
    try {
      return factory.get();
    } catch (SSLInitializationException | UncheckedIOException e) {
      throw new OpenSharingException(
          "CLIENT_ERROR", "Failed to initialize OpenSharing HTTP client.");
    }
  }

  private void checkExpiration() {
    if (profile.expirationTime() != null && profile.expirationTime().isExpiredAt(clock.instant())) {
      throw new OpenSharingException(
          "PROFILE_TOKEN_EXPIRED",
          "The profile's bearer token has expired.",
          "expirationTime",
          null,
          null);
    }
  }

  private OpenSharingException serverError(int status, byte[] body) {
    String code = null;
    String message = "OpenSharing request failed with HTTP status " + status + ".";
    if (body != null) {
      try {
        JsonNode data = JSON.readTree(body);
        if (data != null
            && data.isObject()
            && data.path("errorCode").isTextual()
            && data.path("message").isTextual()) {
          code = safe(data.get("errorCode").textValue());
          message = safe(data.get("message").textValue());
        }
      } catch (IOException e) {
        // Preserve HTTP classification when the protocol error body is unreadable.
      }
    }
    return new OpenSharingException("SERVER_ERROR", message, null, status, code);
  }

  private String safe(String value) {
    return value
        .replace(profile.bearerToken(), "[REDACTED]")
        .replaceAll("https?://[^\\s\"<>]+", "[REDACTED_URL]");
  }

  private static boolean retryable(int status) {
    return status == 429 || status >= 500 && status <= 599;
  }

  private static String networkKind(IOException error) {
    if (error instanceof UnknownHostException) return "DNS resolution failed";
    if (error instanceof SSLException) return "certificate validation failed";
    if (error instanceof ConnectTimeoutException) return "connection timed out";
    if (error instanceof ConnectException
        && error.getMessage() != null
        && error.getMessage().toLowerCase(java.util.Locale.ROOT).contains("connection refused")) {
      return "connection refused";
    }
    if (error instanceof SocketTimeoutException) return "read timed out";
    if (error instanceof SocketException
        && "Connection reset".equalsIgnoreCase(error.getMessage())) {
      return "connection reset";
    }
    return null;
  }

  @Override
  public void close() {
    if (client != null) {
      try {
        client.close();
      } catch (IOException e) {
        throw new OpenSharingException("CLIENT_ERROR", "Failed to close OpenSharing client.");
      }
      client = null;
    }
  }
}
