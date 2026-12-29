package io.opensharing.protocol;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.opensharing.client.Asset;
import io.opensharing.client.AssetType;
import io.opensharing.client.OpenSharingClient;
import io.opensharing.client.OpenSharingException;
import io.opensharing.client.PageRequest;
import io.opensharing.client.Schema;
import io.opensharing.client.Share;
import io.opensharing.client.Table;
import io.opensharing.client.Volume;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@ExtendWith(ReferenceServerExtension.class)
class ClientReferenceServerTest {
  private static final String PROVIDER = "/api/1.0/opensharing/provider";
  private static final String ALICE = "alice-token";
  @TempDir Path directory;
  private Path profilePath;
  private ObjectNode profile;
  private List<Share> shares;
  private String hiddenShare;

  @BeforeEach
  void createSharedAssets(ReferenceServer server) throws Exception {
    String prefix = "java-" + UUID.randomUUID();
    List<Share> createdShares = new ArrayList<>();
    for (String suffix : List.of("a", "b", "hidden")) {
      String name = prefix + "-" + suffix;
      String body =
          """
          {"name":"%s","displayName":"Display %s","comment":"Shared data",
           "properties":{"team":"research","region":"EU"}}
          """
              .formatted(name, name);
      var created = server.request("POST", PROVIDER + "/shares", ALICE, body, 201);
      createdShares.add(
          new Share(
              name,
              created.path("id").asText(),
              "Display " + name,
              "Shared data",
              Map.of("team", "research", "region", "EU")));
    }
    shares = List.copyOf(createdShares.subList(0, 2));
    hiddenShare = createdShares.get(2).name();
    String recipientName = prefix + "-recipient";
    var recipient =
        server.request(
            "POST",
            PROVIDER + "/recipients",
            ALICE,
            """
            {"name":"%s","authenticationType":"TOKEN","tokenExpirationDays":30}
            """
                .formatted(recipientName),
            201);
    profile =
        (ObjectNode)
            server.request(
                "GET",
                URI.create(recipient.path("activationUrl").asText()).getPath(),
                null,
                null,
                200);
    for (Share share : shares) {
      server.request(
          "PATCH",
          PROVIDER + "/shares/" + share.name() + "/permissions",
          ALICE,
          """
          {"changes":[{"recipientName":"%s","add":["SELECT"]}]}
          """
              .formatted(recipientName),
          200);
    }
    profilePath = Files.writeString(directory.resolve("recipient.share"), profile.toString());
  }

  @Test
  void discoversOnlyGrantedShares() {
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      var page = client.listShares(PageRequest.builder().build());
      assertEquals(
          shares.stream().map(Share::name).toList(),
          page.items().stream().map(Share::name).toList());
      assertNull(page.nextPageToken());
    }
  }

  @Test
  void preservesShareMetadata() {
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      assertEquals(shares, client.listShares(PageRequest.builder().build()).items());
    }
  }

  @Test
  void paginatesWithoutRepeatingShares() {
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      var first = client.listShares(PageRequest.builder().maxResults(1).build());
      assertEquals(List.of(shares.get(0)), first.items());
      assertNotNull(first.nextPageToken());
      assertFalse(first.nextPageToken().isEmpty());
      var second =
          client.listShares(
              PageRequest.builder().maxResults(1).pageToken(first.nextPageToken()).build());
      assertEquals(List.of(shares.get(1)), second.items());
      assertNull(second.nextPageToken());
    }
  }

  @Test
  void zeroPageSizeRetainsContinuation() {
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      var empty = client.listShares(PageRequest.builder().maxResults(0).build());
      assertTrue(empty.items().isEmpty());
      assertNotNull(empty.nextPageToken());
      assertFalse(empty.nextPageToken().isEmpty());
      var resumed =
          client.listShares(PageRequest.builder().pageToken(empty.nextPageToken()).build());
      assertEquals(shares, resumed.items());
      assertNull(resumed.nextPageToken());
    }
  }

  @Test
  void invalidPageTokenRetainsHttp400() {
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      var error =
          assertThrows(
              OpenSharingException.class,
              () -> client.listShares(PageRequest.builder().pageToken("not-a-token").build()));
      assertServerError(error, 400, "INVALID_PARAMETER_VALUE");
    }
  }

  @Test
  void invalidBearerTokenRetainsHttp401() throws Exception {
    profile.put("bearerToken", "INVALID_TEST_TOKEN");
    profile.put("expirationTime", "unrecognized");
    Files.writeString(profilePath, profile.toString());
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      var error =
          assertThrows(
              OpenSharingException.class, () -> client.listShares(PageRequest.builder().build()));
      assertServerError(error, 401, "UNAUTHENTICATED");
      assertFalse(error.toString().contains("INVALID_TEST_TOKEN"));
    }
  }

  @Test
  void retainsConfiguredEndpointPathPrefix() {
    assertEquals(
        ReferenceServer.PROTOCOL_PATH, URI.create(profile.path("endpoint").asText()).getPath());
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      assertEquals(shares, client.listShares(PageRequest.builder().build()).items());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"2000-01-01", "2000-01-01T12:00Z", "unrecognized"})
  void unrecognizedExpirationLeavesAuthenticationToServer(String value) throws Exception {
    profile.put("expirationTime", value);
    Files.writeString(profilePath, profile.toString());
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      assertEquals(shares, client.listShares(PageRequest.builder().build()).items());
    }
  }

  @Test
  void getsCompleteShareMetadataWithCaseInsensitiveLookup() {
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      assertEquals(shares.get(0), client.getShare(shares.get(0).name().toUpperCase(Locale.ROOT)));
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void getSharePreservesMissingAndUngrantedErrors(boolean missing) {
    String name = hiddenShare + (missing ? "-missing" : "");
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      var error = assertThrows(OpenSharingException.class, () -> client.getShare(name));
      assertServerError(error, 404, "RESOURCE_DOES_NOT_EXIST");
      assertEquals("share '" + name + "' does not exist", error.getMessage());
    }
  }

  @Test
  void listsDistinctExposedSchemaAliases(ReferenceServer server) throws Exception {
    var expected = addSchemaObjects(server);
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      var page =
          client.listSchemas(
              shares.get(0).name().toUpperCase(Locale.ROOT), PageRequest.builder().build());
      assertEquals(expected, page.items());
      assertNull(page.nextPageToken());
    }
  }

  @Test
  void paginatesSchemas(ReferenceServer server) throws Exception {
    var expected = addSchemaObjects(server);
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      var first =
          client.listSchemas(shares.get(0).name(), PageRequest.builder().maxResults(1).build());
      assertEquals(List.of(expected.get(0)), first.items());
      assertNotNull(first.nextPageToken());
      var second =
          client.listSchemas(
              shares.get(0).name(),
              PageRequest.builder().maxResults(1).pageToken(first.nextPageToken()).build());
      assertEquals(List.of(expected.get(1)), second.items());
      assertNull(second.nextPageToken());
    }
  }

  @Test
  void zeroSchemaPageSizeRetainsContinuation(ReferenceServer server) throws Exception {
    var expected = addSchemaObjects(server);
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      var empty =
          client.listSchemas(shares.get(0).name(), PageRequest.builder().maxResults(0).build());
      assertTrue(empty.items().isEmpty());
      assertNotNull(empty.nextPageToken());
      var resumed =
          client.listSchemas(
              shares.get(0).name(), PageRequest.builder().pageToken(empty.nextPageToken()).build());
      assertEquals(expected, resumed.items());
      assertNull(resumed.nextPageToken());
    }
  }

  @Test
  void listsNoSchemasInAnEmptyGrantedShare() {
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      var page = client.listSchemas(shares.get(1).name(), PageRequest.builder().build());
      assertTrue(page.items().isEmpty());
      assertNull(page.nextPageToken());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void listSchemasPreservesMissingAndUngrantedErrors(boolean missing) {
    String name = hiddenShare + (missing ? "-missing" : "");
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      var error =
          assertThrows(
              OpenSharingException.class,
              () -> client.listSchemas(name, PageRequest.builder().build()));
      assertServerError(error, 404, "RESOURCE_DOES_NOT_EXIST");
      assertEquals("share '" + name + "' does not exist", error.getMessage());
    }
  }

  @Test
  void listSchemasPreservesInvalidTokenError() {
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      var error =
          assertThrows(
              OpenSharingException.class,
              () ->
                  client.listSchemas(
                      shares.get(0).name(),
                      PageRequest.builder().pageToken("not-a-token").build()));
      assertServerError(error, 400, "INVALID_PARAMETER_VALUE");
    }
  }

  @Test
  void navigationPreservesInvalidBearerError() throws Exception {
    profile.put("bearerToken", "INVALID_TEST_TOKEN");
    Files.writeString(profilePath, profile.toString());
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      var shareError =
          assertThrows(OpenSharingException.class, () -> client.getShare(shares.get(0).name()));
      assertServerError(shareError, 401, "UNAUTHENTICATED");
      var schemaError =
          assertThrows(
              OpenSharingException.class,
              () -> client.listSchemas(shares.get(0).name(), PageRequest.builder().build()));
      assertServerError(schemaError, 401, "UNAUTHENTICATED");
    }
  }

  private List<Schema> addSchemaObjects(ReferenceServer server) throws Exception {
    String name = shares.get(0).name();
    server.request(
        "PATCH",
        PROVIDER + "/shares/" + name,
        ALICE,
        """
        {"updates":[
          {"action":"ADD","dataObject":{"name":"main.sales.table1","type":"TABLE","sharedAs":"alpha.one"}},
          {"action":"ADD","dataObject":{"name":"main.sales.orders","type":"TABLE","sharedAs":"alpha.two"}},
          {"action":"ADD","dataObject":{"name":"main.hr.salaries","type":"TABLE","sharedAs":"beta.one"}}
        ]}
        """,
        200);
    return List.of(new Schema("alpha", name), new Schema("beta", name));
  }

  @ParameterizedTest
  @EnumSource(AssetType.class)
  void listsAssetsWithinTheRequestedSchemaAndType(AssetType type, ReferenceServer server)
      throws Exception {
    var expected =
        addDiscoveryAssets(server, type).stream().filter(a -> a.schema().equals("raw")).toList();
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      var page =
          client.listAssets(
              type,
              shares.get(0).name().toUpperCase(Locale.ROOT),
              "RAW",
              PageRequest.builder().build());
      assertEquals(expected, page.items());
      assertNull(page.nextPageToken());
    }
  }

  @ParameterizedTest
  @EnumSource(AssetType.class)
  void listsOnePageAcrossSchemasAndResumes(AssetType type, ReferenceServer server)
      throws Exception {
    var expected = addDiscoveryAssets(server, type);
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      var first =
          client.listAllAssets(
              type, shares.get(0).name(), PageRequest.builder().maxResults(2).build());
      assertEquals(expected.subList(0, 2), first.items());
      assertNotNull(first.nextPageToken());
      var second =
          client.listAllAssets(
              type,
              shares.get(0).name(),
              PageRequest.builder().pageToken(first.nextPageToken()).build());
      assertEquals(expected.subList(2, expected.size()), second.items());
      assertNull(second.nextPageToken());
    }
  }

  @ParameterizedTest
  @EnumSource(AssetType.class)
  void zeroAssetPageSizeRetainsScopedAndShareContinuation(AssetType type, ReferenceServer server)
      throws Exception {
    var expected = addDiscoveryAssets(server, type);
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      for (boolean all : List.of(false, true)) {
        var zero = PageRequest.builder().maxResults(0).build();
        var first =
            all
                ? client.listAllAssets(type, shares.get(0).name(), zero)
                : client.listAssets(type, shares.get(0).name(), "raw", zero);
        assertTrue(first.items().isEmpty());
        assertNotNull(first.nextPageToken());
        var next = PageRequest.builder().pageToken(first.nextPageToken()).build();
        var resumed =
            all
                ? client.listAllAssets(type, shares.get(0).name(), next)
                : client.listAssets(type, shares.get(0).name(), "raw", next);
        assertEquals(
            all ? expected : expected.stream().filter(a -> a.schema().equals("raw")).toList(),
            resumed.items());
        assertNull(resumed.nextPageToken());
      }
    }
  }

  @ParameterizedTest
  @EnumSource(AssetType.class)
  void getsTheRequestedAssetTypeUnderTheSameAlias(AssetType type, ReferenceServer server)
      throws Exception {
    var listed =
        addDiscoveryAssets(server, type).stream()
            .filter(a -> a.name().equals("orders"))
            .findFirst()
            .orElseThrow();
    Asset expected =
        listed instanceof Table t
            ? new Table(
                t.name(), t.share(), t.schema(), null, t.shareId(), t.id(), null, null, t.format())
            : listed;
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      assertEquals(
          expected,
          client.getAsset(type, shares.get(0).name().toUpperCase(Locale.ROOT), "RAW", "ORDERS"));
    }
  }

  @Test
  void getsIcebergMetadataWithoutInventingListingFields(ReferenceServer server) throws Exception {
    addDiscoveryAssets(server, AssetType.TABLE);
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      assertEquals(
          new Table(
              "trips",
              shares.get(0).name(),
              "raw",
              null,
              shares.get(0).id(),
              "main.lake.trips",
              null,
              null,
              List.of("iceberg")),
          client.getAsset(AssetType.TABLE, shares.get(0).name(), "raw", "trips"));
    }
  }

  @Test
  void existingSchemaWithOnlyTablesHasAnEmptyVolumePage(ReferenceServer server) throws Exception {
    addDiscoveryAssets(server, AssetType.TABLE);
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      var page =
          client.listAssets(
              AssetType.VOLUME, shares.get(0).name(), "tableonly", PageRequest.builder().build());
      assertTrue(page.items().isEmpty());
      assertNull(page.nextPageToken());
    }
  }

  @ParameterizedTest
  @MethodSource("assetOperations")
  void assetErrorsRetainServerStatusAndMessage(AssetType type, String operation) {
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      String share = shares.get(0).name();
      var error =
          assertThrows(
              OpenSharingException.class,
              () -> {
                switch (operation) {
                  case "list" ->
                      client.listAssets(type, share, "missing", PageRequest.builder().build());
                  case "all" ->
                      client.listAllAssets(type, hiddenShare, PageRequest.builder().build());
                  case "get" -> client.getAsset(type, share, "raw", "missing");
                  default -> throw new AssertionError(operation);
                }
              });
      assertServerError(error, 404, "RESOURCE_DOES_NOT_EXIST");
      String expected =
          switch (operation) {
            case "all" -> "share '" + hiddenShare + "' does not exist";
            case "list" -> "schema 'missing' does not exist in share '" + share + "'";
            case "get" ->
                (type == AssetType.TABLE ? "table" : "volume")
                    + " 'raw.missing' does not exist in share '"
                    + share
                    + "'";
            default -> throw new AssertionError(operation);
          };
      assertEquals(expected, error.getMessage());
    }
  }

  private static Stream<Arguments> assetOperations() {
    return Stream.of(AssetType.values())
        .flatMap(type -> Stream.of("list", "all", "get").map(op -> Arguments.of(type, op)));
  }

  @ParameterizedTest
  @EnumSource(AssetType.class)
  void invalidAssetPageTokenRetainsHttp400(AssetType type) {
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      assertServerError(
          assertThrows(
              OpenSharingException.class,
              () ->
                  client.listAllAssets(
                      type,
                      shares.get(0).name(),
                      PageRequest.builder().pageToken("not-a-token").build())),
          400,
          "INVALID_PARAMETER_VALUE");
    }
  }

  private List<Asset> addDiscoveryAssets(ReferenceServer server, AssetType type) throws Exception {
    var json = new ObjectMapper();
    var entries =
        json.readTree(
            Files.readString(Path.of("..", "test-fixtures", "integration", "assets.json")));
    var body = json.createObjectNode();
    var updates = body.putArray("updates");
    for (int i = entries.size() - 1; i >= 0; i--) {
      var e = entries.get(i);
      var object = updates.addObject().put("action", "ADD").putObject("dataObject");
      object.put("name", e.get("source").asText());
      object.put("type", e.get("type").asText());
      object.put("sharedAs", e.get("schema").asText() + "." + e.get("name").asText());
    }
    server.request(
        "PATCH", PROVIDER + "/shares/" + shares.get(0).name(), ALICE, body.toString(), 200);
    List<Asset> expected = new ArrayList<>();
    for (var e : entries)
      if (e.get("type").asText().equals(type.name())) {
        String name = e.get("name").asText(),
            schema = e.get("schema").asText(),
            source = e.get("source").asText();
        expected.add(
            type == AssetType.TABLE
                ? new Table(
                    name,
                    shares.get(0).name(),
                    schema,
                    e.get("location").asText(),
                    shares.get(0).id(),
                    source,
                    null,
                    strings(e.get("accessModes")),
                    strings(e.get("format")))
                : new Volume(
                    name,
                    shares.get(0).name(),
                    schema,
                    e.get("storageLocation").asText(),
                    shares.get(0).id(),
                    source));
      }
    return expected;
  }

  private static List<String> strings(JsonNode data) {
    return StreamSupport.stream(data.spliterator(), false).map(JsonNode::asText).toList();
  }

  @ParameterizedTest
  @ValueSource(strings = {"landing", "orders"})
  void discoversVolumeAndObtainsScopedCredentials(String name, ReferenceServer server)
      throws Exception {
    addDiscoveryAssets(server, AssetType.VOLUME);
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      var listed =
          (Volume)
              client
                  .listAssets(
                      AssetType.VOLUME, shares.get(0).name(), "raw", PageRequest.builder().build())
                  .items()
                  .stream()
                  .filter(asset -> asset.name().equals(name))
                  .findFirst()
                  .orElseThrow();
      var volume = client.volume(listed);
      var credentials = volume.generateTemporaryVolumeCredentials();
      assertEquals(listed.storageLocation(), credentials.location());
      assertNotNull(credentials.awsTempCredentials());
      assertFalse(credentials.awsTempCredentials().accessKeyId().isBlank());
      assertFalse(credentials.awsTempCredentials().secretAccessKey().isBlank());
      assertFalse(credentials.awsTempCredentials().sessionToken().isBlank());
      assertNull(credentials.awsTempCredentials().s3Endpoint());
      assertNull(credentials.awsTempCredentials().s3Region());
      assertNull(credentials.awsTempCredentials().s3PathStyleAccess());
      assertNull(credentials.azureUserDelegationSas());
      assertNull(credentials.gcpOauthToken());
      assertNull(credentials.r2Credentials());
      assertTrue(credentials.expirationTime() > System.currentTimeMillis());
      assertNotEquals(
          credentials.awsTempCredentials(),
          volume.generateTemporaryVolumeCredentials().awsTempCredentials());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"missing", "ungranted", "wrong_type"})
  void volumeCredentialsPreserveNotFoundErrors(String scenario, ReferenceServer server)
      throws Exception {
    addDiscoveryAssets(server, AssetType.VOLUME);
    String share = scenario.equals("ungranted") ? hiddenShare : shares.get(0).name();
    String name = scenario.equals("wrong_type") ? "trips" : "missing";
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      var volume = client.volume(new Volume(name, share, "raw", "s3://unused/", null, null));
      var error =
          assertThrows(OpenSharingException.class, volume::generateTemporaryVolumeCredentials);
      assertServerError(error, 404, "RESOURCE_DOES_NOT_EXIST");
      assertEquals(
          scenario.equals("ungranted")
              ? "share '" + share + "' does not exist"
              : "volume 'raw." + name + "' does not exist in share '" + share + "'",
          error.getMessage());
    }
  }

  @Test
  void volumeCredentialsPreserveInvalidBearerError(ReferenceServer server) throws Exception {
    addDiscoveryAssets(server, AssetType.VOLUME);
    profile.put("bearerToken", "INVALID_TEST_TOKEN");
    Files.writeString(profilePath, profile.toString());
    try (var client = OpenSharingClient.fromProfile(profilePath)) {
      var volume =
          client.volume(new Volume("landing", shares.get(0).name(), "raw", "unused", null, null));
      var error =
          assertThrows(OpenSharingException.class, volume::generateTemporaryVolumeCredentials);
      assertServerError(error, 401, "UNAUTHENTICATED");
      assertFalse(error.getMessage().contains("INVALID_TEST_TOKEN"));
    }
  }

  private static void assertServerError(OpenSharingException error, int status, String serverCode) {
    assertEquals("SERVER_ERROR", error.getCode());
    assertNull(error.getField());
    assertEquals(status, error.getHttpStatus());
    assertEquals(serverCode, error.getServerErrorCode());
    assertFalse(error.getMessage().isBlank());
    assertNull(error.getCause());
  }
}
