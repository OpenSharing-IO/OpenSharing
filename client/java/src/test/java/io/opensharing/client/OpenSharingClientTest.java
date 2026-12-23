package io.opensharing.client;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.opensharing.client.ClientTestSupport.HttpClient;
import io.opensharing.client.ClientTestSupport.Response;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.http.client.methods.HttpRequestBase;
import org.apache.http.client.utils.URIBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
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
  void creationAndUnusedCloseRemainLazy() {
    AtomicInteger allocations = new AtomicInteger();
    HttpClient http = new HttpClient();
    OpenSharingClient client =
        new OpenSharingClient(
            ClientTestSupport.transport(
                () -> {
                  allocations.incrementAndGet();
                  return http;
                },
                Clock.systemUTC(),
                new ArrayList<>()));
    client.close();
    client.close();
    assertEquals(
        "CLIENT_CLOSED",
        assertThrows(
                OpenSharingException.class, () -> client.listShares(PageRequest.builder().build()))
            .getCode());
    assertEquals(0, allocations.get());
    assertEquals(0, http.sends.get());
    assertEquals(0, http.closes.get());
  }

  @Test
  void onePageRequestRetainsMetadataAndOpaquePagination() throws Exception {
    HttpClient http = new HttpClient();
    Response response =
        new Response(
            200,
            """
{"items":[{"name":" name Δ ","id":"opaque","displayName":"Display","comment":"Description",
 "properties":{"team":"research","other":"value"},"future":null},
 {"name":"minimal"},{"name":"empty","properties":{}}],
 "nextPageToken":"a+b /?&=","future":{"enabled":true}}
""");
    http.exchange =
        request -> {
          assertEquals("GET", request.getRequestLine().getMethod());
          assertEquals(
              "Bearer TEST_ONLY_TOKEN", request.getFirstHeader("Authorization").getValue());
          var uri = new URIBuilder(((HttpRequestBase) request).getURI());
          assertEquals("/open-sharing/shares", uri.getPath());
          var query = new java.util.HashMap<String, String>();
          uri.getQueryParams().forEach(pair -> query.put(pair.getName(), pair.getValue()));
          assertEquals(Map.of("maxResults", "0", "pageToken", "a+b /?&="), query);
          return response;
        };
    try (OpenSharingClient client = client(http)) {
      Page<Share> page =
          client.listShares(PageRequest.builder().maxResults(0).pageToken("a+b /?&=").build());
      assertEquals(
          List.of(
              new Share(
                  " name Δ ",
                  "opaque",
                  "Display",
                  "Description",
                  Map.of("team", "research", "other", "value")),
              new Share("minimal", null, null, null, null),
              new Share("empty", null, null, null, Map.of())),
          page.items());
      assertEquals("a+b /?&=", page.nextPageToken());
      assertEquals(1, http.sends.get());
      assertEquals(1, response.closes.get());
    }
    assertEquals(1, http.closes.get());
  }

  @Test
  void invalidArgumentsPrecedeHttpAllocation() {
    OpenSharingClient client =
        new OpenSharingClient(
            ClientTestSupport.transport(
                () -> {
                  throw new AssertionError("Invalid arguments must not allocate HTTP");
                },
                Clock.systemUTC(),
                new ArrayList<>()));
    OpenSharingException missing =
        assertThrows(OpenSharingException.class, () -> client.listShares(null));
    assertEquals("INVALID_ARGUMENT", missing.getCode());
    assertEquals("pageRequest", missing.getField());
    assertEquals("pageRequest must be a non-null PageRequest instance.", missing.getMessage());
    OpenSharingException size =
        assertThrows(
            OpenSharingException.class,
            () -> client.listShares(PageRequest.builder().maxResults(-1).build()));
    assertEquals("maxResults", size.getField());
    assertEquals(
        "maxResults must be null or an integer between 0 and 2147483647.", size.getMessage());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "null",
        "[]",
        "123",
        "{\"items\":null}",
        "{\"items\":{}}",
        "{\"items\":[null]}",
        "{\"items\":[{}]}",
        "{\"items\":[{\"name\":null}]}",
        "{\"items\":[{\"name\":3}]}",
        "{\"nextPageToken\":null}",
        "{\"items\":[{\"name\":\"n\",\"id\":null}]}",
        "{\"items\":[{\"name\":\"n\",\"displayName\":4}]}",
        "{\"items\":[{\"name\":\"n\",\"comment\":false}]}",
        "{\"items\":[{\"name\":\"n\",\"properties\":null}]}",
        "{\"items\":[{\"name\":\"n\",\"properties\":{\"key\":3}}]}"
      })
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
      assertEquals(1, http.sends.get());
      assertEquals(1, response.closes.get());
    }
  }

  @Test
  void failedCloseKeepsClientClosedAndExplicitCloseRetriesCleanup() {
    HttpClient http = new HttpClient();
    http.failFirstClose = true;
    OpenSharingClient client = client(http);
    client.listShares(PageRequest.builder().build());
    OpenSharingException error = assertThrows(OpenSharingException.class, client::close);
    assertEquals("CLIENT_ERROR", error.getCode());
    assertEquals(
        "CLIENT_CLOSED",
        assertThrows(
                OpenSharingException.class, () -> client.listShares(PageRequest.builder().build()))
            .getCode());
    client.close();
    client.close();
    assertEquals(2, http.closes.get());
    assertEquals(1, http.sends.get());
  }

  @Test
  void tryWithResourcesPreservesBlockFailureWhenCleanupFails() {
    HttpClient http = new HttpClient();
    http.failFirstClose = true;
    OpenSharingClient client = client(http);
    IllegalStateException original = new IllegalStateException("processing failed");
    IllegalStateException error =
        assertThrows(
            IllegalStateException.class,
            () -> {
              try (client) {
                client.listShares(PageRequest.builder().build());
                throw original;
              }
            });
    assertSame(original, error);
    assertEquals(1, error.getSuppressed().length);
    OpenSharingException cleanup =
        assertInstanceOf(OpenSharingException.class, error.getSuppressed()[0]);
    assertEquals("CLIENT_ERROR", cleanup.getCode());
    assertNull(cleanup.getCause());
    assertFalse(cleanup.toString().contains("TEST_ONLY_TOKEN"));
    assertEquals(
        "CLIENT_CLOSED",
        assertThrows(
                OpenSharingException.class, () -> client.listShares(PageRequest.builder().build()))
            .getCode());
    client.close();
    assertEquals(2, http.closes.get());
  }

  @Test
  void sharedResponseFixtures() throws Exception {
    HttpClient http = new HttpClient();
    var json = new ObjectMapper();
    Path fixtures = Path.of("..", "test-fixtures", "http");
    for (String fixture : List.of("shares.json", "empty-page.json")) {
      String body = Files.readString(fixtures.resolve(fixture));
      http.exchange = request -> new Response(200, body);
      try (OpenSharingClient client = client(http)) {
        Page<Share> page = client.listShares(PageRequest.builder().build());
        assertEquals(json.readTree(body).path("items").size(), page.items().size());
        assertEquals(json.readTree(body).path("nextPageToken").textValue(), page.nextPageToken());
      }
    }
  }

  private static OpenSharingClient client(HttpClient http) {
    return new OpenSharingClient(
        ClientTestSupport.transport(() -> http, Clock.systemUTC(), new ArrayList<>()));
  }
}
