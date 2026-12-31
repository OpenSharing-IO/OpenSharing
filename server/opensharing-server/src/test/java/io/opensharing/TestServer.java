package io.opensharing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpData;
import com.linecorp.armeria.common.HttpHeaderNames;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.common.RequestHeaders;
import com.linecorp.armeria.common.RequestHeadersBuilder;
import com.linecorp.armeria.common.ResponseHeaders;
import io.opensharing.catalog.CatalogConnector;
import io.opensharing.config.ServerProperties;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.util.Properties;
import java.util.function.UnaryOperator;

/** A standalone server on a free port, and a client that calls it as a provider. */
public final class TestServer implements AutoCloseable {

  private static final ObjectMapper JSON = new ObjectMapper();

  private final OpenSharingServer server;
  private final WebClient client;

  private TestServer(OpenSharingServer server) {
    this.server = server;
    this.client = WebClient.of("http://127.0.0.1:" + server.port());
  }

  /** Starts on a free port that is also the public URL, so links in responses point back to it. */
  public static TestServer start() {
    return start(new Properties());
  }

  /** Starts with {@code overrides} on top of {@code server.properties}, like {@link #start()}. */
  public static TestServer start(Properties overrides) {
    return start(overrides, UnaryOperator.identity());
  }

  /**
   * Starts like {@link #start(Properties)}, serving the catalog {@code catalog} makes of the
   * configured one, such as one that wraps it to fail a call.
   */
  public static TestServer start(Properties overrides, UnaryOperator<CatalogConnector> catalog) {
    int port = freePort();
    Properties props = new Properties();
    props.putAll(overrides);
    props.setProperty("server.port", Integer.toString(port));
    props.setProperty("server.public-url", "http://127.0.0.1:" + port);
    ServerProperties properties = new ServerProperties(props);
    return new TestServer(
        OpenSharingServer.start(properties, catalog.apply(OpenSharingServer.catalog(properties))));
  }

  private static int freePort() {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public OpenSharingServer server() {
    return server;
  }

  public Response get(String path, String token) {
    return call(HttpMethod.GET, path, token, null);
  }

  public Response post(String path, String token, String json) {
    return call(HttpMethod.POST, path, token, json);
  }

  public Response patch(String path, String token, String json) {
    return call(HttpMethod.PATCH, path, token, json);
  }

  public Response delete(String path, String token) {
    return call(HttpMethod.DELETE, path, token, null);
  }

  /**
   * Calls {@code path} with {@code token} as the bearer token, unless it is null, and with {@code
   * extraHeaders} as name, value pairs.
   */
  public Response call(
      HttpMethod method, String path, String token, String json, String... extraHeaders) {
    RequestHeadersBuilder headers = RequestHeaders.builder(method, path);
    if (token != null) {
      headers.add(HttpHeaderNames.AUTHORIZATION, "Bearer " + token);
    }
    for (int i = 0; i < extraHeaders.length; i += 2) {
      headers.add(extraHeaders[i], extraHeaders[i + 1]);
    }
    HttpRequest request =
        json == null
            ? HttpRequest.of(headers.build())
            : HttpRequest.of(
                headers.contentType(MediaType.JSON_UTF_8).build(), HttpData.ofUtf8(json));
    return Response.of(client.execute(request).aggregate().join());
  }

  @Override
  public void close() {
    server.close();
  }

  /**
   * A response with its raw {@code text}, and its body parsed as JSON, or a missing node when it
   * has none.
   */
  public record Response(int status, ResponseHeaders headers, String text, JsonNode body) {

    static Response of(AggregatedHttpResponse response) {
      String text = response.contentUtf8();
      try {
        return new Response(
            response.status().code(), response.headers(), text, JSON.readTree(text));
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    public String errorCode() {
      return body.path("errorCode").asText();
    }
  }
}
