package io.opensharing.client;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opensharing.client.ClientTestSupport.HttpClient;
import io.opensharing.client.ClientTestSupport.Response;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import org.apache.http.HttpEntityEnclosingRequest;
import org.apache.http.client.methods.HttpRequestBase;
import org.apache.http.client.utils.URIBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class OpenSharingClientTest {
  @TempDir Path directory;

  @Test
  void publicCreationValidatesLocalProfileWithoutConnecting() throws Exception {
    Path path =
        Files.writeString(
            directory.resolve("recipient.share"),
            "{\"shareCredentialsVersion\":1,\"endpoint\":\"http://127.0.0.1:1\",\"bearerToken\":\"TEST_ONLY_TOKEN\"}");
    try (OpenSharingClient client = OpenSharingClient.fromProfile(path)) {
      assertFalse(client.toString().contains("TEST_ONLY_TOKEN"));
    }
    try (OpenSharingClient client = OpenSharingClient.fromProfile(path, null)) {
      assertNotNull(client);
    }
  }

  @Test
  void creationAllocatesHttpWithoutSendingAndUnusedCloseReleasesIt() {
    AtomicInteger allocations = new AtomicInteger();
    HttpClient http = new HttpClient();
    OpenSharingClient client =
        new RestOpenSharingClient(
            ClientTestSupport.transport(
                () -> {
                  allocations.incrementAndGet();
                  return http;
                },
                Clock.systemUTC(),
                new ArrayList<>()));
    assertEquals(1, allocations.get());
    assertEquals(0, http.sends.get());
    assertEquals(0, http.closes.get());
    client.close();
    client.close();
    assertThrows(
        IllegalStateException.class, () -> client.listShares(PageRequest.builder().build()));
    assertEquals(1, allocations.get());
    assertEquals(0, http.sends.get());
    assertEquals(1, http.closes.get());
  }

  @ParameterizedTest
  @MethodSource("sharedSuccessFixtures")
  void onePageRequestRetainsMetadataAndOpaquePagination(
      String fixture,
      Page<Share> expected,
      PageRequest pageRequest,
      Map<String, String> expectedQuery)
      throws Exception {
    HttpClient http = new HttpClient();
    Response response =
        new Response(200, Files.readString(Path.of("..", "test-fixtures", "http", fixture)));
    http.exchange =
        request -> {
          assertEquals("GET", request.getRequestLine().getMethod());
          assertEquals(
              "Bearer TEST_ONLY_TOKEN", request.getFirstHeader("Authorization").getValue());
          var uri = new URIBuilder(((HttpRequestBase) request).getURI());
          assertEquals("/open-sharing/shares", uri.getPath());
          var query = new java.util.HashMap<String, String>();
          uri.getQueryParams().forEach(pair -> query.put(pair.getName(), pair.getValue()));
          assertEquals(expectedQuery, query);
          return response;
        };
    try (OpenSharingClient client = client(http)) {
      Page<Share> page = client.listShares(pageRequest);
      assertEquals(expected, page);
      if (fixture.equals("shares.json")) {
        assertEquals(
            List.of("team", "region"), new ArrayList<>(page.items().get(0).properties().keySet()));
      }
      assertEquals(1, http.sends.get());
      assertEquals(1, response.closes.get());
    }
    assertEquals(1, http.closes.get());
  }

  private static Stream<Arguments> sharedSuccessFixtures() {
    return Stream.of(
        Arguments.of(
            "shares.json",
            new Page<>(
                List.of(
                    new Share(
                        " vaccine_share ",
                        "opaque-id",
                        "Vaccines Δ",
                        "Shared clinical data",
                        Map.of("team", "research", "region", "EU")),
                    new Share("public", null, null, null, null),
                    new Share("empty_properties", null, null, null, Map.of())),
                "a+b /?&="),
            PageRequest.builder().maxResults(0).pageToken("a+b /?&=").build(),
            Map.of("maxResults", "0", "pageToken", "a+b /?&=")),
        Arguments.of(
            "empty-page.json",
            new Page<Share>(List.of(), "next"),
            PageRequest.builder().build(),
            Map.of()),
        Arguments.of(
            "optional-nulls.json",
            new Page<>(List.of(new Share("public", null, null, null, null)), null),
            PageRequest.builder().build(),
            Map.of()));
  }

  @Test
  void getShareUnwrapsCompleteMetadata() throws Exception {
    HttpClient http = new HttpClient();
    Response response = new Response(200, fixture("get-share.json"));
    http.exchange = request -> response;
    try (var client = client(http)) {
      assertEquals(
          new Share(
              "sales",
              "opaque-id",
              "Sales Δ",
              "Shared data",
              Map.of("team", "research", "region", "EU")),
          client.getShare("Sales"));
      assertEquals(1, http.sends.get());
      assertEquals(1, response.closes.get());
    }
  }

  @Test
  void getShareReusesOptionalNullHandling() throws Exception {
    JsonNode share =
        new ObjectMapper().readTree(fixture("optional-nulls.json")).get("items").get(0);
    HttpClient http = new HttpClient();
    http.exchange = request -> new Response(200, "{\"share\":" + share + "}");
    try (var client = client(http)) {
      assertEquals(new Share("public", null, null, null, null), client.getShare("public"));
    }
  }

  @Test
  void schemaPagePreservesBothFieldsAndContinuation() throws Exception {
    HttpClient http = new HttpClient();
    http.exchange = request -> new Response(200, fixture("schemas.json"));
    try (var client = client(http)) {
      assertEquals(
          new Page<>(
              List.of(new Schema(" raw Δ ", " Sales "), new Schema("public", "sales")), "a+b /?&="),
          client.listSchemas("Sales", PageRequest.builder().build()));
      assertEquals(1, http.sends.get());
    }
  }

  @ParameterizedTest
  @MethodSource("navigationPaths")
  void navigationEncodesRawNamesAndUsesOneRequest(String name, String encoded, boolean schemas)
      throws Exception {
    HttpClient http = new HttpClient();
    Response response =
        new Response(
            200,
            schemas
                ? "{\"items\":[{\"name\":\"raw\",\"share\":\"returned\"}]}"
                : "{\"share\":{\"name\":\"returned\"}}");
    http.exchange =
        request -> {
          var rawUri = ((HttpRequestBase) request).getURI();
          var uri = new URIBuilder(rawUri);
          assertEquals("GET", request.getRequestLine().getMethod());
          assertEquals(
              "/open-sharing/shares/" + encoded + (schemas ? "/schemas" : ""), rawUri.getRawPath());
          assertFalse(request instanceof HttpEntityEnclosingRequest);
          assertEquals(
              "Bearer TEST_ONLY_TOKEN", request.getFirstHeader("Authorization").getValue());
          var query = new java.util.HashMap<String, String>();
          uri.getQueryParams().forEach(pair -> query.put(pair.getName(), pair.getValue()));
          assertEquals(
              schemas ? Map.of("maxResults", "0", "pageToken", "a+b /?&=") : Map.of(), query);
          return response;
        };
    try (var client = client(http)) {
      if (schemas) {
        assertEquals(
            new Page<>(List.of(new Schema("raw", "returned")), null),
            client.listSchemas(
                name, PageRequest.builder().maxResults(0).pageToken("a+b /?&=").build()));
      } else {
        assertEquals(new Share("returned", null, null, null, null), client.getShare(name));
      }
      assertEquals(1, http.sends.get());
      assertEquals(1, response.closes.get());
    }
  }

  private static Stream<Arguments> navigationPaths() throws Exception {
    JsonNode fixture =
        new ObjectMapper()
            .readTree(
                Files.readString(
                    Path.of("..", "test-fixtures", "transport", "path-segments.json")));
    String[] encoded = fixture.get("encodedPath").asText().substring(1).split("/");
    var cases = new ArrayList<Arguments>();
    for (int i = 0; i < encoded.length; i++) {
      for (boolean schemas : List.of(false, true)) {
        cases.add(Arguments.of(fixture.get("segments").get(i).asText(), encoded[i], schemas));
      }
    }
    return cases.stream();
  }

  @Test
  void navigationRejectsInvalidNamesBeforeDispatchOrClosedCheck() {
    HttpClient http = new HttpClient();
    OpenSharingClient client = client(http);
    for (boolean closed : List.of(false, true)) {
      if (closed) client.close();
      assertThrows(NullPointerException.class, () -> client.getShare(null));
      assertThrows(NullPointerException.class, () -> client.listSchemas(null, null));
      for (String name : List.of("", ".", "..")) {
        assertThrows(IllegalArgumentException.class, () -> client.getShare(name));
        assertThrows(IllegalArgumentException.class, () -> client.listSchemas(name, null));
      }
    }
    assertThrows(IllegalStateException.class, () -> client.getShare("sales"));
    assertThrows(
        IllegalStateException.class,
        () -> client.listSchemas("sales", PageRequest.builder().build()));
    assertEquals(0, http.sends.get());
  }

  @ParameterizedTest
  @MethodSource("invalidNavigationResponses")
  void malformedNavigationResponsesAreNotRetried(String operation, String body) {
    HttpClient http = new HttpClient();
    Response response = new Response(200, body);
    http.exchange = request -> response;
    try (var client = client(http)) {
      OpenSharingException error =
          assertThrows(OpenSharingException.class, () -> navigation(client, operation));
      assertEquals("INVALID_RESPONSE", error.getCode());
      assertEquals(200, error.getHttpStatus());
      assertNull(error.getCause());
      assertFalse(error.toString().contains("TEST_ONLY_TOKEN"));
      assertEquals(1, http.sends.get());
      assertEquals(1, response.closes.get());
    }
  }

  private static Stream<Arguments> invalidNavigationResponses() throws Exception {
    var cases = new ArrayList<Arguments>();
    var fixtures = new ObjectMapper().readTree(fixture("invalid-navigation-responses.json"));
    for (String operation : List.of("getShare", "listSchemas")) {
      fixtures.get(operation).forEach(body -> cases.add(Arguments.of(operation, body.toString())));
    }
    return cases.stream();
  }

  private static Object navigation(OpenSharingClient client, String operation) {
    return operation.equals("getShare")
        ? client.getShare("Sales")
        : client.listSchemas("Sales", PageRequest.builder().build());
  }

  private static String fixture(String name) throws java.io.IOException {
    return Files.readString(Path.of("..", "test-fixtures", "http", name));
  }

  @ParameterizedTest
  @CsvSource(
      value = {
        "{}|",
        "{\"items\":null}|",
        "{\"items\":null,\"nextPageToken\":\"next\"}|next",
        "{\"items\":[],\"nextPageToken\":null}|",
        "{\"items\":[],\"nextPageToken\":\"\"}|"
      },
      delimiter = '|')
  void emptyPagesNormalizeMissingAndNullValues(String body, String token) {
    HttpClient http = new HttpClient();
    Response response = new Response(200, body);
    http.exchange = request -> response;
    try (OpenSharingClient client = client(http)) {
      assertEquals(
          new Page<Share>(List.of(), token), client.listShares(PageRequest.builder().build()));
      assertEquals(
          new Page<Schema>(List.of(), token),
          client.listSchemas("sales", PageRequest.builder().build()));
      assertEquals(2, http.sends.get());
      assertEquals(2, response.closes.get());
    }
  }

  @Test
  void invalidArgumentsDoNotDispatch() {
    HttpClient http = new HttpClient();
    try (OpenSharingClient client = client(http)) {
      NullPointerException missing =
          assertThrows(NullPointerException.class, () -> client.listShares(null));
      assertTrue(missing.getMessage().contains("pageRequest"));
      IllegalArgumentException size =
          assertThrows(
              IllegalArgumentException.class,
              () -> client.listShares(PageRequest.builder().maxResults(-1).build()));
      assertTrue(size.getMessage().contains("maxResults"));
      assertThrows(NullPointerException.class, () -> client.listSchemas("sales", null));
      assertThrows(
          IllegalArgumentException.class,
          () -> client.listSchemas("sales", PageRequest.builder().maxResults(-1).build()));
      assertEquals(0, http.sends.get());
    }
  }

  @ParameterizedTest
  @MethodSource("invalidShareResponses")
  void invalidResponsesAreNotRetried(String body) {
    HttpClient http = new HttpClient();
    Response response = new Response(200, body);
    http.exchange = request -> response;
    try (OpenSharingClient client = client(http)) {
      OpenSharingException error =
          assertThrows(
              OpenSharingException.class, () -> client.listShares(PageRequest.builder().build()));
      assertEquals("INVALID_RESPONSE", error.getCode());
      assertEquals(200, error.getHttpStatus());
      assertNull(error.getCause());
      assertFalse(error.toString().contains("TEST_ONLY_TOKEN"));
      assertEquals(1, http.sends.get());
      assertEquals(1, response.closes.get());
    }
  }

  private static Stream<String> invalidShareResponses() throws Exception {
    JsonNode cases =
        new ObjectMapper()
            .readTree(
                Files.readString(
                    Path.of("..", "test-fixtures", "http", "invalid-share-responses.json")));
    return StreamSupport.stream(cases.spliterator(), false).map(JsonNode::toString);
  }

  @Test
  void failedCloseKeepsClientClosedAndExplicitCloseRetriesCleanup() {
    HttpClient http = new HttpClient();
    http.failFirstClose = true;
    OpenSharingClient client = client(http);
    client.listShares(PageRequest.builder().build());
    OpenSharingException error = assertThrows(OpenSharingException.class, client::close);
    assertSafeClientError(error);
    assertThrows(
        IllegalStateException.class, () -> client.listShares(PageRequest.builder().build()));
    client.close();
    client.close();
    assertEquals(2, http.closes.get());
    assertEquals(1, http.sends.get());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void tryWithResourcesKeepsPrimaryFailure(boolean blockFails) {
    HttpClient http = new HttpClient();
    http.failFirstClose = true;
    OpenSharingClient client = client(http);
    IllegalStateException original = new IllegalStateException("processing failed");
    RuntimeException error =
        assertThrows(
            RuntimeException.class,
            () -> {
              try (client) {
                client.listShares(PageRequest.builder().build());
                if (blockFails) throw original;
              }
            });
    OpenSharingException cleanup;
    if (blockFails) {
      assertSame(original, error);
      assertEquals(1, error.getSuppressed().length);
      cleanup = assertInstanceOf(OpenSharingException.class, error.getSuppressed()[0]);
    } else {
      cleanup = assertInstanceOf(OpenSharingException.class, error);
    }
    assertSafeClientError(cleanup);
    assertThrows(
        IllegalStateException.class, () -> client.listShares(PageRequest.builder().build()));
    client.close();
    client.close();
    assertEquals(2, http.closes.get());
    assertEquals(1, http.sends.get());
  }

  @ParameterizedTest
  @CsvSource({
    "forbidden.json, 403, SERVER_ERROR, PERMISSION_DENIED, Access denied",
    "unfamiliar-error.json, 403, SERVER_ERROR, NEW_PROVIDER_ERROR, Request rejected"
  })
  void sharedErrorFixtures(
      String fixture, int status, String code, String serverCode, String message) throws Exception {
    HttpClient http = new HttpClient();
    Response response =
        new Response(status, Files.readString(Path.of("..", "test-fixtures", "http", fixture)));
    http.exchange = request -> response;
    try (OpenSharingClient client = client(http)) {
      OpenSharingException error =
          assertThrows(
              OpenSharingException.class, () -> client.listShares(PageRequest.builder().build()));
      assertEquals(code, error.getCode());
      assertNull(error.getField());
      assertEquals(status, error.getHttpStatus());
      assertEquals(serverCode, error.getServerErrorCode());
      assertNull(error.getCause());
      if (message != null) assertEquals(message, error.getMessage());
      assertFalse(error.getMessage().isBlank());
      assertFalse(error.toString().contains("TEST_ONLY_TOKEN"));
      assertEquals(1, http.sends.get());
      assertEquals(1, response.closes.get());
    }
    assertEquals(1, http.closes.get());
  }

  private static OpenSharingClient client(HttpClient http) {
    return new RestOpenSharingClient(
        ClientTestSupport.transport(() -> http, Clock.systemUTC(), new ArrayList<>()));
  }

  private static void assertSafeClientError(OpenSharingException error) {
    assertEquals("CLIENT_ERROR", error.getCode());
    assertNull(error.getField());
    assertNull(error.getHttpStatus());
    assertNull(error.getServerErrorCode());
    assertNull(error.getCause());
    var trace = new StringWriter();
    error.printStackTrace(new PrintWriter(trace));
    assertFalse(trace.toString().contains("TEST_ONLY_TOKEN"));
  }
}
