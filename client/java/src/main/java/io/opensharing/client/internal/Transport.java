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
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import javax.net.ssl.SSLException;
import org.apache.http.NoHttpResponseException;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.methods.HttpRequestBase;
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
  private final Authentication authentication;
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
        () ->
            HttpClients.custom()
                .useSystemProperties()
                .disableAutomaticRetries()
                .disableRedirectHandling()
                .build(),
        Clock.systemUTC(),
        seconds -> Thread.sleep(seconds * 1000L));
  }

  public Transport(
      Profile profile,
      ClientOptions options,
      Supplier<CloseableHttpClient> factory,
      Clock clock,
      Sleeper sleeper) {
    this(profile, options, factory, clock, sleeper, Authentication.bearer(profile.bearerToken()));
  }

  Transport(
      Profile profile,
      ClientOptions options,
      Supplier<CloseableHttpClient> factory,
      Clock clock,
      Sleeper sleeper,
      Authentication authentication) {
    this.profile = profile;
    this.options = options;
    this.authentication = authentication;
    this.clock = clock;
    this.sleeper = sleeper;
    this.client = createClient(factory);
  }

  public <T> T get(List<String> segments, Map<String, String> query, Function<JsonNode, T> decode) {
    return request(false, segments, query, decode);
  }

  public <T> T post(List<String> segments, Function<JsonNode, T> decode) {
    return request(true, segments, Map.of(), decode);
  }

  private <T> T request(
      boolean post,
      List<String> segments,
      Map<String, String> query,
      Function<JsonNode, T> decode) {
    String path =
        segments.stream()
            .map(Transport::encodePathSegment)
            .collect(Collectors.joining("/", "/", ""));
    URIBuilder parameters = new URIBuilder();
    query.forEach(parameters::addParameter);
    String suffix =
        parameters.getQueryParams().isEmpty()
            ? ""
            : "?" + URLEncodedUtils.format(parameters.getQueryParams(), StandardCharsets.UTF_8);
    URI uri = URI.create(profile.endpoint() + path + suffix);
    for (int attempt = 0; attempt < 4; attempt++) {
      checkExpiration();
      String authorization = authentication.authorization();
      if (authorization.indexOf('\r') >= 0
          || authorization.indexOf('\n') >= 0
          || !StandardCharsets.ISO_8859_1.newEncoder().canEncode(authorization)) {
        throw new OpenSharingException(
            "CLIENT_ERROR", "Failed to construct OpenSharing HTTP request.");
      }
      HttpRequestBase request = post ? new HttpPost(uri) : new HttpGet(uri);
      request.setHeader("Authorization", authorization);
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

  private static String encodePathSegment(String segment) {
    // Adapt form encoding to RFC 3986: spaces use %20; only unreserved characters stay literal.
    return URLEncoder.encode(segment, StandardCharsets.UTF_8)
        .replace("+", "%20")
        .replace("*", "%2A")
        .replace("%7E", "~");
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

  private static CloseableHttpClient createClient(Supplier<CloseableHttpClient> factory) {
    try {
      return factory.get();
    } catch (SSLInitializationException | UncheckedIOException e) {
      throw new OpenSharingException(
          "CLIENT_ERROR", "Failed to initialize OpenSharing HTTP client.");
    }
  }

  private void checkExpiration() {
    if (profile.expirationTime() != null && !clock.instant().isBefore(profile.expirationTime())) {
      throw new OpenSharingException(
          "PROFILE_TOKEN_EXPIRED",
          "The profile's bearer token expired at " + profile.expirationTime() + ".",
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
    if (error instanceof SSLException) return "TLS connection failed";
    if (error instanceof ConnectTimeoutException) return "connection timed out";
    if (error instanceof ConnectException
        && error.getMessage() != null
        && error.getMessage().toLowerCase(java.util.Locale.ROOT).contains("connection refused")) {
      return "connection refused";
    }
    if (error instanceof SocketTimeoutException) return "read timed out";
    if (error instanceof NoHttpResponseException) return "connection reset";
    if (error instanceof SocketException && error.getMessage() != null) {
      String message = error.getMessage().toLowerCase(java.util.Locale.ROOT);
      if (message.startsWith("connection reset") || message.startsWith("broken pipe")) {
        return "connection reset";
      }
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
