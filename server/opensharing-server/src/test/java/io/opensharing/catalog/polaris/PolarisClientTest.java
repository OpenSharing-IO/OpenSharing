package io.opensharing.catalog.polaris;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.opensharing.catalog.polaris.FakePolaris.Reply;
import io.opensharing.catalog.polaris.FakePolaris.Request;
import io.opensharing.catalog.polaris.PolarisClient.Answer;
import io.opensharing.catalog.polaris.PolarisClient.LoadedTable;
import io.opensharing.catalog.polaris.PolarisStorageCredentials.Vended;
import io.opensharing.exception.CatalogException;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PolarisClientTest {

  private static final String TABLE_PATH =
      PolarisClient.CATALOG_API + "/sales/namespaces/eu%1Fmarketing/tables/campaigns";
  private static final PolarisTableName TABLE =
      PolarisTableName.parse("sales.eu.marketing.campaigns").orElseThrow();

  private static FakePolaris polaris;
  private final PolarisClient client = new PolarisClient(polaris.uri(), "acme");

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
  void requestsATokenWithClientCredentialsInTheRealm() {
    polaris.on("POST", PolarisClient.TOKEN_PATH, Reply.ok(PolarisResponses.token("t1", 3600)));

    PolarisClient.AccessToken token =
        client.clientCredentials("client-id", "client-secret", "PRINCIPAL_ROLE:reader");

    assertEquals("t1", token.value());
    assertEquals(Duration.ofHours(1), token.expiresIn());
    Request request = polaris.requests().get(0);
    assertEquals("application/x-www-form-urlencoded", request.header("content-type"));
    assertEquals("acme", request.header("polaris-realm"));
    assertNull(request.header("authorization"));
    assertEquals("client_credentials", request.form().get("grant_type"));
    assertEquals("client-id", request.form().get("client_id"));
    assertEquals("client-secret", request.form().get("client_secret"));
    assertEquals("PRINCIPAL_ROLE:reader", request.form().get("scope"));
  }

  @Test
  void leavesALifetimeUnsetUnlessItIsAPositiveWholeNumberOfSeconds() {
    for (String expiresIn : List.of("0", "-60", "3600.5", "\"3600\"", "null")) {
      polaris.on(
          "POST",
          PolarisClient.TOKEN_PATH,
          Reply.ok("{\"access_token\": \"t1\", \"expires_in\": " + expiresIn + "}"));

      assertNull(
          client.clientCredentials("id", "secret", "PRINCIPAL_ROLE:r").expiresIn(), expiresIn);
    }
  }

  @Test
  void reportsRefusedClientCredentialsWithoutTheSecret() {
    polaris.on("POST", PolarisClient.TOKEN_PATH, Reply.oauthError(401, "unauthorized_client"));

    PolarisException refused =
        assertThrows(
            PolarisException.class,
            () -> client.clientCredentials("client-id", "client-secret", "PRINCIPAL_ROLE:reader"));

    assertEquals(401, refused.status());
    assertEquals("unauthorized_client", refused.errorType());
    assertFalse(refused.getMessage().contains("client-secret"), refused.getMessage());
  }

  @Test
  void exchangesATokenForOneScopedToARole() {
    polaris.on("POST", PolarisClient.TOKEN_PATH, Reply.ok(PolarisResponses.token("scoped", 60)));

    assertEquals("scoped", client.exchange("provider-token", "PRINCIPAL_ROLE:share_creator"));

    Request request = polaris.requests().get(0);
    assertEquals("provider-token", request.bearerToken());
    assertEquals(
        "urn:ietf:params:oauth:grant-type:token-exchange", request.form().get("grant_type"));
    assertEquals("provider-token", request.form().get("subject_token"));
    assertEquals(
        "urn:ietf:params:oauth:token-type:access_token", request.form().get("subject_token_type"));
    assertEquals("PRINCIPAL_ROLE:share_creator", request.form().get("scope"));
  }

  @Test
  void reportsARefusedExchangeWithPolarisReason() {
    polaris.on("POST", PolarisClient.TOKEN_PATH, Reply.oauthError(400, "invalid_scope"));

    PolarisException refused =
        assertThrows(
            PolarisException.class, () -> client.exchange("provider-token", "PRINCIPAL_ROLE:x"));
    assertEquals(400, refused.status());
    assertEquals("invalid_scope", refused.errorType());
  }

  @Test
  void failsAnExchangeThatPolarisCannotServe() {
    polaris.on("POST", PolarisClient.TOKEN_PATH, Reply.error(503, "ServiceUnavailableException"));

    assertEquals(
        503,
        assertThrows(
                PolarisException.class, () -> client.exchange("provider-token", "PRINCIPAL_ROLE:x"))
            .status());
  }

  @Test
  void loadsATableWithItsCredentialsAndReferencedSnapshotsOnly() {
    polaris.on(
        "GET",
        TABLE_PATH,
        Reply.ok(PolarisResponses.loadTableWithCredentials(PolarisResponses.metadata(), "key-id")));

    LoadedTable table = client.loadTable(TABLE, "server-token", true, true);

    Request request = polaris.requests().get(0);
    assertEquals("snapshots=refs", request.query());
    assertEquals("vended-credentials", request.header("x-iceberg-access-delegation"));
    assertEquals("server-token", request.bearerToken());
    assertEquals(PolarisResponses.METADATA_LOCATION, table.metadataLocation());
    assertEquals(PolarisResponses.TABLE_UUID, table.uuid());
    assertEquals(PolarisResponses.LOCATION, table.location());
    assertEquals(Map.of("owner", "alice"), table.properties());
    assertEquals("us-west-2", table.config().get("client.region"));
    Vended credential = table.storageCredentials().get(0);
    assertEquals(PolarisResponses.LOCATION, credential.prefix());
    assertEquals("key-id", credential.config().get("s3.access-key-id"));
  }

  @Test
  void loadsATableWithoutCredentialsOrTrimmedSnapshotsUnlessAsked() {
    polaris.on(
        "GET", TABLE_PATH, Reply.ok(PolarisResponses.loadTable(PolarisResponses.metadata())));

    LoadedTable table = client.loadTable(TABLE, "server-token", false, false);

    Request request = polaris.requests().get(0);
    assertNull(request.query());
    assertNull(request.header("x-iceberg-access-delegation"));
    assertEquals(List.of(), table.storageCredentials());
  }

  @Test
  void writesTheMetadataOutAsPolarisReturnedIt() throws Exception {
    polaris.on(
        "GET", TABLE_PATH, Reply.ok(PolarisResponses.loadTable(PolarisResponses.metadata())));

    ObjectMapper json = new ObjectMapper();
    assertEquals(
        json.readTree(PolarisResponses.metadata()),
        json.readTree(client.loadTable(TABLE, "server-token", false, false).metadataJson()));
  }

  @Test
  void refusesALoadTableAnswerWithoutMetadata() {
    polaris.on("GET", TABLE_PATH, Reply.ok("{\"metadata-location\": \"s3://b/m.json\"}"));

    CatalogException missing =
        assertThrows(
            CatalogException.class, () -> client.loadTable(TABLE, "server-token", false, false));
    assertFalse(missing instanceof PolarisException);
  }

  @Test
  void leavesOutTheNullValuesOfALoadedTablesConfig() {
    polaris.on(
        "GET",
        TABLE_PATH,
        Reply.ok(
            "{\"metadata-location\": \"s3://b/m.json\", \"metadata\": {},"
                + " \"config\": {\"client.region\": null, \"s3.endpoint\": \"https://s3\"}}"));

    assertEquals(
        Map.of("s3.endpoint", "https://s3"),
        client.loadTable(TABLE, "server-token", false, false).config());
  }

  @Test
  void reportsAnErrorWithPolarisStatusAndType() {
    polaris.on("GET", TABLE_PATH, Reply.error(404, "NoSuchTableException"));

    PolarisException missing =
        assertThrows(
            PolarisException.class, () -> client.loadTable(TABLE, "server-token", false, false));

    assertEquals(404, missing.status());
    assertEquals("NoSuchTableException", missing.errorType());
    assertEquals(
        "Polaris answered GET "
            + TABLE_PATH
            + " with 404 NoSuchTableException: NoSuchTableException from the fake",
        missing.getMessage());
  }

  @Test
  void answersAGetWithItsStatusAndErrorType() {
    String path = PolarisClient.MANAGEMENT_API + "/principal-roles/service_admin";
    polaris.on("GET", path, Reply.error(403, "ForbiddenException"));
    assertEquals(new Answer(403, "ForbiddenException", null), client.get(path, "provider-token"));

    polaris.on("GET", path, Reply.ok("{\"name\": \"service_admin\"}"));
    assertEquals(new Answer(200, null, "service_admin"), client.get(path, "provider-token"));

    polaris.on("GET", path, Reply.ok("<html>not Polaris</html>"));
    assertEquals(new Answer(200, null, null), client.get(path, "provider-token"));
  }

  @Test
  void sendsNoRealmWithoutOne() {
    polaris.on("POST", PolarisClient.TOKEN_PATH, Reply.ok(PolarisResponses.token("t1", 3600)));

    new PolarisClient(polaris.uri(), null).clientCredentials("id", "secret", "PRINCIPAL_ROLE:r");

    assertNull(polaris.requests().get(0).header("polaris-realm"));
  }

  @Test
  void reportsAPolarisItCannotReachAsACatalogFailure() {
    PolarisClient unreachable = new PolarisClient(URI.create("http://127.0.0.1:1"), null);

    CatalogException failed =
        assertThrows(
            CatalogException.class,
            () -> unreachable.clientCredentials("id", "s", "PRINCIPAL_ROLE:r"));
    assertInstanceOf(IOException.class, failed.getCause());
  }

  @Test
  void refusesAUriOrRealmItCouldNotSendWithoutEchoingTheUri() {
    for (String uri : List.of("https://polaris.example.com?secret=s", "https://p.example.com/#s")) {
      IllegalArgumentException refused =
          assertThrows(
              IllegalArgumentException.class, () -> new PolarisClient(URI.create(uri), null));
      assertEquals("Polaris's URI must not have a query or fragment", refused.getMessage());
    }
    for (String uri :
        List.of(
            "polaris.example.com",
            "ftp://polaris.example.com",
            "https:///no-host",
            "https://user:secret@polaris.example.com")) {
      IllegalArgumentException refused =
          assertThrows(
              IllegalArgumentException.class, () -> new PolarisClient(URI.create(uri), null));
      assertEquals(
          "Polaris's URI must be an absolute http or https URL with a host and no user info",
          refused.getMessage(),
          uri);
    }
    for (String realm : List.of("acme\r\nX-Injected: 1", "my realm", "réalm")) {
      IllegalArgumentException refused =
          assertThrows(
              IllegalArgumentException.class, () -> new PolarisClient(polaris.uri(), realm));
      assertEquals("Polaris's realm must be printable ASCII without spaces", refused.getMessage());
    }
  }

  @Test
  void printsTokensAndTablesWithoutTheirSecrets() {
    assertEquals(
        "AccessToken[redacted, expiresIn=PT1M]",
        new PolarisClient.AccessToken("live-token", Duration.ofMinutes(1)).toString());
    polaris.on(
        "GET",
        TABLE_PATH,
        Reply.ok(PolarisResponses.loadTableWithCredentials(PolarisResponses.metadata(), "key-id")));

    String table = client.loadTable(TABLE, "server-token", true, false).toString();

    for (String secret : List.of("secret-of-key-id", "session-of-key-id", "server-token")) {
      assertFalse(table.contains(secret), table);
    }
    assertTrue(table.contains("s3.secret-access-key"), table);
  }

  @Test
  void refusesStorageCredentialsThatAreNotAListOfObjects() {
    Map<String, String> refusals =
        Map.of(
            "{\"prefix\": \"s3://b\"}", "storage-credentials that are not a list",
            "\"none\"", "storage-credentials that are not a list",
            "[\"s3://b\"]", "a storage credential that is not an object");
    refusals.forEach(
        (credentials, refusal) -> {
          polaris.on(
              "GET",
              TABLE_PATH,
              Reply.ok(
                  "{\"metadata-location\": \"m\", \"metadata\": "
                      + PolarisResponses.metadata()
                      + ", \"storage-credentials\": "
                      + credentials
                      + "}"));

          CatalogException refused =
              assertThrows(
                  CatalogException.class,
                  () -> client.loadTable(TABLE, "server-token", true, false));
          assertEquals(
              "Polaris answered GET /api/catalog/v1" + TABLE.path() + " with " + refusal,
              refused.getMessage());
        });
  }
}
