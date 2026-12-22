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
import java.util.Optional;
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

    assertEquals(
        Optional.of("scoped"), client.exchange("provider-token", "PRINCIPAL_ROLE:share_creator"));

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
  void getsNoTokenForAnExchangePolarisRefuses() {
    polaris.on("POST", PolarisClient.TOKEN_PATH, Reply.oauthError(400, "invalid_scope"));
    assertEquals(Optional.empty(), client.exchange("provider-token", "PRINCIPAL_ROLE:x"));

    polaris.on("POST", PolarisClient.TOKEN_PATH, Reply.oauthError(401, "invalid_client"));
    assertEquals(Optional.empty(), client.exchange("provider-token", "PRINCIPAL_ROLE:x"));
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
  void loadsATablesCredentials() {
    polaris.on(
        "GET", TABLE_PATH + "/credentials", Reply.ok(PolarisResponses.loadCredentials("key-id")));

    List<Vended> credentials = client.loadCredentials(TABLE, "provider-token");

    assertEquals("provider-token", polaris.requests().get(0).bearerToken());
    assertEquals(1, credentials.size());
    assertEquals("key-id", credentials.get(0).config().get("s3.access-key-id"));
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
    assertEquals(new Answer(403, "ForbiddenException"), client.get(path, "provider-token"));

    polaris.on("GET", path, Reply.ok("{\"name\": \"service_admin\"}"));
    assertEquals(new Answer(200, null), client.get(path, "provider-token"));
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
  void printsTokensAndTablesWithoutTheirSecrets() {
    assertEquals(
        "AccessToken[redacted, expiresIn=PT1M]",
        new PolarisClient.AccessToken("live-token", Duration.ofMinutes(1)).toString());
    polaris.on(
        "GET",
        TABLE_PATH,
        Reply.ok(PolarisResponses.loadTableWithCredentials(PolarisResponses.metadata(), "key-id")));

    String table = client.loadTable(TABLE, "server-token", true, false).toString();

    assertFalse(table.contains("secret-of-key-id"), table);
    assertTrue(table.contains("s3.secret-access-key"), table);
  }
}
