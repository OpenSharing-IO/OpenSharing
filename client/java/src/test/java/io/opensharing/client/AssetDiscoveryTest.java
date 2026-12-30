package io.opensharing.client;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opensharing.client.ClientTestSupport.HttpClient;
import io.opensharing.client.ClientTestSupport.Response;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.apache.http.HttpEntityEnclosingRequest;
import org.apache.http.client.methods.HttpRequestBase;
import org.apache.http.client.utils.URIBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

class AssetDiscoveryTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final PageRequest PAGE =
      PageRequest.builder().maxResults(100).pageToken("a+b /?&=").build();

  @ParameterizedTest
  @MethodSource("assetFixtures")
  void routesAndDecodesTypedAssets(AssetType type, String operation, List<Asset> expected)
      throws Exception {
    var body = fixture(type == AssetType.TABLE ? "tables.json" : "volumes.json");
    HttpClient http = new HttpClient();
    Response response =
        new Response(200, (operation.equals("get") ? body.get("items").get(0) : body).toString());
    http.exchange =
        request -> {
          var uri = ((HttpRequestBase) request).getURI();
          String collection = type == AssetType.TABLE ? "tables" : "volumes";
          String path =
              "/open-sharing/shares/S%3B%C3%A9/"
                  + (operation.equals("all")
                      ? "all-" + collection
                      : "schemas/R%252F/" + collection + (operation.equals("get") ? "/a%2Bb" : ""));
          assertEquals(path, uri.getRawPath());
          assertEquals("GET", request.getRequestLine().getMethod());
          assertFalse(request instanceof HttpEntityEnclosingRequest);
          assertEquals(
              "Bearer TEST_ONLY_TOKEN", request.getFirstHeader("Authorization").getValue());
          var parameters = new URIBuilder(uri).getQueryParams();
          var query = new java.util.HashMap<String, String>();
          parameters.forEach(pair -> query.put(pair.getName(), pair.getValue()));
          assertEquals(query.size(), parameters.size());
          assertEquals(
              operation.equals("get")
                  ? Map.of()
                  : Map.of("maxResults", "100", "pageToken", "a+b /?&="),
              query);
          return response;
        };
    try (var client = client(http)) {
      Object actual = invoke(client, type, operation);
      assertEquals(
          operation.equals("get") ? expected.get(0) : new Page<>(expected, "a+b /?&="), actual);
      assertEquals(1, http.sends.get());
      assertEquals(1, response.closes.get());
    }
  }

  private static Stream<Arguments> assetFixtures() {
    List<Asset> tables =
        List.of(
            new Table(
                "orders",
                "Sales",
                " raw ",
                "s3://bucket/root/",
                "share-id",
                "table-id",
                List.of("s3://bucket/extra/"),
                List.of("url", "dir", "future-mode"),
                List.of("delta", "iceberg", "future-format")),
            new Table("legacy", "sales", "raw", null, null, null, null, null, null),
            new Table("empty", "sales", "raw", null, null, null, List.of(), null, List.of()));
    List<Asset> volumes =
        List.of(
            new Volume("images", "Sales", " raw ", "s3://bucket/images/", "share-id", "volume-id"),
            new Volume("minimal", "sales", "raw", "file:///tmp/volume", null, null));
    return Stream.of(AssetType.values())
        .flatMap(
            type ->
                Stream.of("list", "all", "get")
                    .map(op -> Arguments.of(type, op, type == AssetType.TABLE ? tables : volumes)));
  }

  @ParameterizedTest
  @MethodSource("invalidAssets")
  void malformedAssetsAreNotRetried(AssetType type, String operation, String body) {
    HttpClient http = new HttpClient();
    Response response = new Response(200, body);
    http.exchange = request -> response;
    try (var client = client(http)) {
      var error = assertThrows(OpenSharingException.class, () -> invoke(client, type, operation));
      assertEquals("INVALID_RESPONSE", error.getCode());
      assertEquals(200, error.getHttpStatus());
      assertNull(error.getCause());
      assertEquals(1, http.sends.get());
      assertEquals(1, response.closes.get());
    }
  }

  private static Stream<Arguments> invalidAssets() throws Exception {
    var data = fixture("invalid-asset-responses.json");
    var cases = new ArrayList<Arguments>();
    for (var type : AssetType.values())
      for (var body : data.get(type.name())) {
        cases.add(Arguments.of(type, "get", body.toString()));
        cases.add(Arguments.of(type, "list", "{\"items\":[" + body + "]}"));
      }
    return cases.stream();
  }

  @ParameterizedTest
  @EnumSource(AssetType.class)
  void emptyPagesAndOpaqueContinuationUseTheSharedContract(AssetType type) {
    HttpClient http = new HttpClient();
    for (String items : List.of("{}", "{\"items\":null}", "{\"items\":[]}")) {
      http.exchange = request -> new Response(200, items);
      try (var client = client(http)) {
        assertEquals(
            new Page<>(List.of(), null),
            client.listAssets(type, "s", "r", PageRequest.builder().build()));
        assertEquals(
            new Page<>(List.of(), null),
            client.listAllAssets(type, "s", PageRequest.builder().build()));
      }
    }
    http.exchange = request -> new Response(200, "{\"items\":[],\"nextPageToken\":\"a+b /?&=\"}");
    try (var client = client(http)) {
      assertEquals(
          new Page<>(List.of(), "a+b /?&="),
          client.listAllAssets(type, "s", PageRequest.builder().maxResults(0).build()));
    }
  }

  @Test
  void validatesTypeThenNamesThenPaginationAndClosedState() {
    HttpClient http = new HttpClient();
    try (var client = client(http)) {
      var invalidPage = PageRequest.builder().maxResults(-1).build();
      assertThrows(NullPointerException.class, () -> client.listAssets(null, ".", ".", invalidPage));
      assertThrows(NullPointerException.class, () -> client.listAllAssets(null, ".", invalidPage));
      assertThrows(NullPointerException.class, () -> client.getAsset(null, ".", ".", "."));
      assertThrows(
          IllegalArgumentException.class, () -> client.getAsset(AssetType.TABLE, ".", null, null));
      assertThrows(
          IllegalArgumentException.class, () -> client.getAsset(AssetType.TABLE, "s", ".", null));
      assertThrows(
          IllegalArgumentException.class, () -> client.listAllAssets(AssetType.TABLE, ".", null));
      assertThrows(
          NullPointerException.class, () -> client.listAssets(AssetType.TABLE, "s", "r", null));
      assertThrows(
          IllegalArgumentException.class,
          () -> client.listAllAssets(AssetType.TABLE, "s", invalidPage));
      for (String invalid : List.of("", ".", "..")) {
        assertThrows(
            IllegalArgumentException.class,
            () -> client.getAsset(AssetType.TABLE, invalid, "r", "a"));
        assertThrows(
            IllegalArgumentException.class,
            () -> client.getAsset(AssetType.TABLE, "s", invalid, "a"));
        assertThrows(
            IllegalArgumentException.class,
            () -> client.getAsset(AssetType.TABLE, "s", "r", invalid));
      }
      client.close();
      assertThrows(
          IllegalArgumentException.class, () -> client.listAssets(AssetType.TABLE, "s", ".", null));
      for (String op : List.of("list", "all", "get"))
        assertThrows(IllegalStateException.class, () -> invoke(client, AssetType.TABLE, op));
      assertEquals(0, http.sends.get());
    }
  }

  @Test
  void assetConstructorsShareLocationAndIdentifierOrder() {
    var table =
        new Table("a", "s", "r", "s3://bucket/root/", "share-id", "asset-id", null, null, null);
    var volume = new Volume("a", "s", "r", "s3://bucket/root/", "share-id", "asset-id");
    assertEquals(volume.storageLocation(), table.location());
    assertEquals(volume.shareId(), table.shareId());
    assertEquals(volume.id(), table.id());
  }

  @Test
  void tableSnapshotsOptionalListsWithoutInventingDefaults() {
    var values = new ArrayList<>(List.of("future"));
    var table = new Table("t", "s", "r", null, null, null, values, values, values);
    values.clear();
    assertEquals(List.of("future"), table.auxiliaryLocations());
    assertEquals(List.of("future"), table.accessModes());
    assertEquals(List.of("future"), table.format());
  }

  private static Object invoke(OpenSharingClient client, AssetType type, String op) {
    return switch (op) {
      case "list" -> client.listAssets(type, "S;é", "R%2F", PAGE);
      case "all" -> client.listAllAssets(type, "S;é", PAGE);
      case "get" -> client.getAsset(type, "S;é", "R%2F", "a+b");
      default -> throw new AssertionError(op);
    };
  }

  private static JsonNode fixture(String name) throws Exception {
    return JSON.readTree(Files.readString(Path.of("..", "test-fixtures", "http", name)));
  }

  private static OpenSharingClient client(HttpClient http) {
    return new RestOpenSharingClient(
        ClientTestSupport.transport(() -> http, Clock.systemUTC(), new ArrayList<>()));
  }
}
