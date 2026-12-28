package io.opensharing.catalog.polaris;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.opensharing.catalog.polaris.FakePolaris.Reply;
import io.opensharing.catalog.polaris.FakePolaris.Request;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class FakePolarisTest {

  private static final HttpClient HTTP = HttpClient.newHttpClient();

  private static FakePolaris polaris;

  @BeforeAll
  static void startPolaris() {
    polaris = new FakePolaris();
  }

  @AfterAll
  static void stopPolaris() {
    polaris.close();
  }

  @BeforeEach
  void resetPolaris() {
    polaris.reset();
  }

  @Test
  void answersWhatATestSetsUpAndRecordsTheRequest() throws Exception {
    polaris.on("POST", "/api/catalog/v1/oauth/tokens", Reply.ok("{\"access_token\": \"t1\"}"));

    HttpResponse<String> response =
        send(
            HttpRequest.newBuilder(polaris.uri().resolve("/api/catalog/v1/oauth/tokens?realm=a"))
                .header("Authorization", "Bearer token-1")
                .POST(HttpRequest.BodyPublishers.ofString("grant_type=client_credentials")));

    assertEquals(200, response.statusCode());
    assertEquals("{\"access_token\": \"t1\"}", response.body());
    Request request = polaris.requests().get(0);
    assertEquals("POST", request.method());
    assertEquals("/api/catalog/v1/oauth/tokens", request.path());
    assertEquals("realm=a", request.query());
    assertEquals("token-1", request.bearerToken());
    assertEquals("client_credentials", request.form().get("grant_type"));
  }

  @Test
  void keepsTheRequestsPathPercentEncoded() throws Exception {
    String path = "/api/catalog/v1/sales/namespaces/eu%1Fmarketing/tables/campaigns";
    polaris.on("GET", path, Reply.ok("{}"));

    assertEquals(200, send(HttpRequest.newBuilder(polaris.uri().resolve(path))).statusCode());
    assertEquals(1, polaris.requests("GET", path).size());
  }

  @Test
  void answersARequestNoTestSetUpWithAStatusPolarisNeverSends() throws Exception {
    assertEquals(418, send(HttpRequest.newBuilder(polaris.uri().resolve("/nowhere"))).statusCode());
  }

  @Test
  void answersARequestWhoseAnswerFailsWithAStatusPolarisNeverSends() throws Exception {
    polaris.on(
        "GET",
        "/broken",
        request -> {
          throw new IllegalStateException("a \"quoted\" failure");
        });

    HttpResponse<String> response = send(HttpRequest.newBuilder(polaris.uri().resolve("/broken")));

    assertEquals(418, response.statusCode());
    assertEquals(
        "the fake's answer for /broken failed: java.lang.IllegalStateException: a 'quoted' failure",
        new ObjectMapper().readTree(response.body()).path("error").asText());
  }

  @Test
  void writesErrorsInPolarisFormats() throws Exception {
    ObjectMapper json = new ObjectMapper();
    assertEquals(
        "NoSuchTableException",
        json.readTree(Reply.error(404, "NoSuchTableException").json()).at("/error/type").asText());
    assertEquals(
        "invalid_scope",
        json.readTree(Reply.oauthError(400, "invalid_scope").json()).path("error").asText());
  }

  @Test
  void forgetsItsAnswersAndRequestsWhenReset() throws Exception {
    polaris.on("GET", "/a", Reply.ok("{}"));
    send(HttpRequest.newBuilder(polaris.uri().resolve("/a")));

    polaris.reset();

    assertEquals(List.of(), polaris.requests());
    assertEquals(418, send(HttpRequest.newBuilder(polaris.uri().resolve("/a"))).statusCode());
    assertNull(polaris.requests().get(0).query());
  }

  private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
    return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }
}
