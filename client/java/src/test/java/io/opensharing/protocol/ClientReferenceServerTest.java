package io.opensharing.protocol;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.opensharing.client.OpenSharingClient;
import io.opensharing.client.OpenSharingException;
import io.opensharing.client.PageRequest;
import io.opensharing.client.Schema;
import io.opensharing.client.Share;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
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

  private static void assertServerError(OpenSharingException error, int status, String serverCode) {
    assertEquals("SERVER_ERROR", error.getCode());
    assertNull(error.getField());
    assertEquals(status, error.getHttpStatus());
    assertEquals(serverCode, error.getServerErrorCode());
    assertFalse(error.getMessage().isBlank());
    assertNull(error.getCause());
  }
}
