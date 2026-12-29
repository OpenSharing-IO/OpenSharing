package io.opensharing.catalog.polaris;

import com.linecorp.armeria.common.AggregatedHttpRequest;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.common.QueryParams;
import com.linecorp.armeria.server.Server;
import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * A server that answers the Polaris requests a test sets up, and records every request. A test
 * class starts one and resets it before each test, since stopping a server takes seconds.
 *
 * <p>A request no test set up, or whose answer fails, gets 418, a status Polaris never sends. Code
 * under test might still retry it or take it for an answer, so the next {@link #reset} or the
 * {@link #close} fails on it too, unless a test that expects it takes it with {@link
 * #takeFailures}.
 */
final class FakePolaris implements AutoCloseable {

  /** A request as the fake received it, with its path still percent-encoded. */
  record Request(
      String method, String path, String query, Map<String, String> headers, String body) {

    String header(String name) {
      return headers.get(name.toLowerCase(Locale.ROOT));
    }

    /** The token in the request's {@code Authorization: Bearer} header, or null. */
    String bearerToken() {
      String authorization = header("authorization");
      return authorization != null && authorization.startsWith("Bearer ")
          ? authorization.substring("Bearer ".length())
          : null;
    }

    /** The request's form-encoded body. */
    QueryParams form() {
      return QueryParams.fromQueryString(body);
    }
  }

  /**
   * What the fake answers a request with.
   *
   * @param json the body, which a status that never carries one, such as 204, goes without
   */
  record Reply(int status, String json) {

    static Reply ok(String json) {
      return new Reply(200, json);
    }

    /** An answer without a body, such as a 204. */
    static Reply empty(int status) {
      return new Reply(status, null);
    }

    /** An error in the Iceberg REST error model, which Polaris's REST APIs answer with. */
    static Reply error(int status, String type) {
      return new Reply(
          status,
          "{\"error\": {\"message\": \"%s from the fake\", \"type\": \"%s\", \"code\": %d}}"
              .formatted(type, type, status));
    }

    /** An OAuth error, which Polaris's token endpoint answers with. */
    static Reply oauthError(int status, String error) {
      return new Reply(
          status,
          "{\"error\": \"%s\", \"error_description\": \"%s from the fake\"}"
              .formatted(error, error));
    }
  }

  private final Map<String, Function<Request, Reply>> routes = new ConcurrentHashMap<>();
  private final List<Request> requests = new CopyOnWriteArrayList<>();
  private final List<AssertionError> failures = new CopyOnWriteArrayList<>();
  private final Server server;

  FakePolaris() {
    server =
        Server.builder()
            .http(0)
            .serviceUnder(
                "/",
                // Off the event loop, so a test's answer that blocks holds up no other request.
                (ctx, req) ->
                    HttpResponse.of(
                        req.aggregate().thenApplyAsync(this::answer, ctx.blockingTaskExecutor())))
            .build();
    server.start().join();
  }

  /**
   * Forgets every answer set up and every request received, for the next test.
   *
   * @throws AssertionError when a request got 418 since the last reset and no test took it
   */
  void reset() {
    List<AssertionError> missed = takeFailures();
    routes.clear();
    requests.clear();
    failIfAny(missed);
  }

  /** The requests that got 418 since the last reset, which the fake then no longer fails on. */
  List<AssertionError> takeFailures() {
    List<AssertionError> taken = List.copyOf(failures);
    failures.removeAll(taken);
    return taken;
  }

  URI uri() {
    return URI.create("http://127.0.0.1:" + server.activeLocalPort());
  }

  /** Answers {@code method} requests for {@code path}, percent-encoded, with {@code handler}. */
  FakePolaris on(String method, String path, Function<Request, Reply> handler) {
    routes.put(method + " " + path, handler);
    return this;
  }

  FakePolaris on(String method, String path, Reply reply) {
    return on(method, path, request -> reply);
  }

  List<Request> requests() {
    return List.copyOf(requests);
  }

  List<Request> requests(String method, String path) {
    return requests.stream()
        .filter(request -> request.method().equals(method) && request.path().equals(path))
        .toList();
  }

  private HttpResponse answer(AggregatedHttpRequest received) {
    String target = received.path();
    int query = target.indexOf('?');
    Map<String, String> headers = new HashMap<>();
    received.headers().forEach((name, value) -> headers.put(name.toString(), value));
    Request request =
        new Request(
            received.method().name(),
            query < 0 ? target : target.substring(0, query),
            query < 0 ? null : target.substring(query + 1),
            Map.copyOf(headers),
            received.contentUtf8());
    requests.add(request);
    Function<Request, Reply> handler = routes.get(request.method() + " " + request.path());
    // An unexpected status, so a request no test set up, or whose answer failed, fails loudly
    // rather than looking like an answer Polaris could give.
    Reply reply;
    if (handler == null) {
      reply = unexpected("no fake answer for " + request.path(), null);
    } else {
      try {
        reply = handler.apply(request);
      } catch (RuntimeException | AssertionError failed) {
        reply =
            unexpected("the fake's answer for " + request.path() + " failed: " + failed, failed);
      }
      if (reply == null
          || reply.json() == null && !HttpStatus.valueOf(reply.status()).isContentAlwaysEmpty()) {
        reply = unexpected("the fake's answer for " + request.path() + " has no body", null);
      }
    }
    HttpStatus status = HttpStatus.valueOf(reply.status());
    return status.isContentAlwaysEmpty()
        ? HttpResponse.of(status)
        : HttpResponse.of(status, MediaType.JSON_UTF_8, reply.json());
  }

  private Reply unexpected(String message, Throwable cause) {
    failures.add(new AssertionError(message, cause));
    String text = message.replace("\\", "\\\\").replace("\"", "'").replaceAll("\\p{Cntrl}", " ");
    return new Reply(418, "{\"error\": \"" + text + "\"}");
  }

  private static void failIfAny(List<AssertionError> failures) {
    if (failures.isEmpty()) {
      return;
    }
    AssertionError failure =
        new AssertionError(
            "The fake Polaris answered "
                + failures.size()
                + " request(s) with 418 that no test expected, first: "
                + failures.get(0).getMessage(),
            failures.get(0));
    failures.stream().skip(1).forEach(failure::addSuppressed);
    throw failure;
  }

  /**
   * Stops the server.
   *
   * @throws AssertionError when a request got 418 since the last reset and no test took it
   */
  @Override
  public void close() {
    List<AssertionError> missed = takeFailures();
    server.stop().join();
    failIfAny(missed);
  }
}
