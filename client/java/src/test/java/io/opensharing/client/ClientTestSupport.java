package io.opensharing.client;

import io.opensharing.client.internal.Profile;
import io.opensharing.client.internal.Transport;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.apache.http.HttpHost;
import org.apache.http.HttpRequest;
import org.apache.http.HttpVersion;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.conn.ClientConnectionManager;
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.message.BasicHttpResponse;
import org.apache.http.params.HttpParams;
import org.apache.http.protocol.HttpContext;

final class ClientTestSupport {
  static final Profile PROFILE =
      new Profile(1, "https://provider.example/open-sharing", "TEST_ONLY_TOKEN", null, null);

  @FunctionalInterface
  interface Exchange {
    CloseableHttpResponse respond(HttpRequest request) throws IOException;
  }

  static Transport transport(
      Supplier<CloseableHttpClient> factory, Clock clock, List<Integer> waits) {
    return new Transport(PROFILE, ClientOptions.builder().build(), factory, clock, waits::add);
  }

  @SuppressWarnings("deprecation")
  static final class HttpClient extends CloseableHttpClient {
    final AtomicInteger sends = new AtomicInteger();
    final AtomicInteger closes = new AtomicInteger();
    Exchange exchange = request -> new Response(200, "{}");
    boolean failFirstClose;

    @Override
    protected CloseableHttpResponse doExecute(
        HttpHost host, HttpRequest request, HttpContext context) throws IOException {
      sends.incrementAndGet();
      return exchange.respond(request);
    }

    @Override
    public void close() throws IOException {
      if (closes.incrementAndGet() == 1 && failFirstClose) throw new IOException("TEST_ONLY_TOKEN");
    }

    @Override
    public HttpParams getParams() {
      throw new UnsupportedOperationException();
    }

    @Override
    public ClientConnectionManager getConnectionManager() {
      throw new UnsupportedOperationException();
    }
  }

  static final class Response extends BasicHttpResponse implements CloseableHttpResponse {
    final AtomicInteger closes = new AtomicInteger();

    Response(int status, String body) {
      super(HttpVersion.HTTP_1_1, status, "test");
      setEntity(new ByteArrayEntity(body.getBytes(StandardCharsets.UTF_8)));
    }

    @Override
    public void close() {
      closes.incrementAndGet();
    }
  }
}
