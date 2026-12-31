package io.opensharing.catalog.polaris;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opensharing.auth.AuthContext;
import io.opensharing.auth.UserContext;
import io.opensharing.catalog.Asset;
import io.opensharing.catalog.AssetLocation;
import io.opensharing.catalog.AssetType;
import io.opensharing.catalog.CredentialRequest;
import io.opensharing.catalog.DataSourceFormat;
import io.opensharing.catalog.ResolveOptions;
import io.opensharing.catalog.ResolvedAsset;
import io.opensharing.catalog.StorageCredentials;
import io.opensharing.catalog.StorageOperation;
import io.opensharing.catalog.TableProperties;
import io.opensharing.catalog.polaris.FakePolaris.Reply;
import io.opensharing.catalog.polaris.FakePolaris.Request;
import io.opensharing.exception.AssetAccessDeniedException;
import io.opensharing.exception.AssetNotFoundException;
import io.opensharing.exception.CatalogAuthenticationException;
import io.opensharing.exception.CatalogException;
import io.opensharing.exception.UnsupportedAssetTypeException;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PolarisCatalogConnectorTest {

  private static final String TABLE = "sales.marketing.campaigns";
  private static final String TABLE_PATH =
      PolarisClient.CATALOG_API + "/sales/namespaces/marketing/tables/campaigns";
  private static final Asset ASSET = new Asset(AssetType.TABLE, TABLE);

  /** A call made for a recipient, which names the share's owner and carries no token. */
  private static final AuthContext FOR_RECIPIENT =
      new AuthContext("opensharing-server", UserContext.fromUserIdAndName("42", null));

  /** A provider's own request, which carries their Polaris token. */
  private static final AuthContext PROVIDER =
      new AuthContext("opensharing-server", new UserContext("42", "provider-token", "alice"));

  private static final ObjectMapper JSON = new ObjectMapper();

  private static FakePolaris polaris;
  private final AtomicInteger issued = new AtomicInteger();
  private PolarisCatalogConnector connector;

  @BeforeAll
  static void startPolaris() {
    polaris = new FakePolaris();
  }

  @AfterAll
  static void stopPolaris() {
    polaris.close();
  }

  @BeforeEach
  void startConnector() {
    polaris.reset();
    polaris.on(
        "POST",
        PolarisClient.TOKEN_PATH,
        request ->
            Reply.ok(PolarisResponses.token("server-token-" + issued.incrementAndGet(), 3600)));
    PolarisClient client = new PolarisClient(polaris.uri(), null);
    connector =
        new PolarisCatalogConnector(
            client,
            new PolarisAccessToken(
                client,
                "client-id",
                "client-secret",
                "PRINCIPAL_ROLE:opensharing_reader",
                Clock.systemUTC()),
            null,
            Map.of(),
            "service_admin");
  }

  @Test
  void resolvesATableForARecipientAsTheServersPrincipal() throws Exception {
    serveTable(PolarisResponses.metadata());

    ResolvedAsset resolved = connector.resolveAsset(ASSET, ResolveOptions.DEFAULT, FOR_RECIPIENT);

    assertEquals(AssetType.TABLE, resolved.type());
    assertEquals(TABLE, resolved.fullName());
    assertEquals(PolarisResponses.TABLE_UUID, resolved.catalogAssetId());
    assertEquals(new AssetLocation(PolarisResponses.LOCATION, List.of()), resolved.location());
    TableProperties table = (TableProperties) resolved.additionalProperties();
    assertEquals(DataSourceFormat.ICEBERG, table.dataSourceFormat());
    assertEquals(PolarisResponses.METADATA_LOCATION, table.metadataLocation());
    assertEquals(json(PolarisResponses.metadata()), json(table.metadata()));
    assertEquals(List.of(), table.readCredentials());
    Request load = only(polaris.requests("GET", TABLE_PATH));
    assertEquals("server-token-1", load.bearerToken());
    assertNull(load.query());
    assertNull(load.header("x-iceberg-access-delegation"));
  }

  @Test
  void resolvesReadCredentialsAndReferencedSnapshotsOnlyWhenAsked() {
    serveTable(PolarisResponses.metadata());

    ResolvedAsset resolved =
        connector.resolveAsset(ASSET, new ResolveOptions(true, true), FOR_RECIPIENT);

    StorageCredentials credentials =
        only(((TableProperties) resolved.additionalProperties()).readCredentials());
    assertEquals(PolarisResponses.LOCATION, credentials.prefix());
    assertEquals("server-key", credentials.credentials().get(StorageCredentials.ACCESS_KEY_ID));
    assertEquals("us-west-2", credentials.credentials().get(StorageCredentials.REGION));
    Request load = only(polaris.requests("GET", TABLE_PATH));
    assertEquals("snapshots=refs", load.query());
    assertEquals("vended-credentials", load.header("x-iceberg-access-delegation"));
  }

  @Test
  void vendsCredentialsWithoutFilteringSnapshotsWhenAskedForCredentialsAlone() {
    serveTable(PolarisResponses.metadata());

    ResolvedAsset resolved =
        connector.resolveAsset(ASSET, new ResolveOptions(true, false), FOR_RECIPIENT);

    assertEquals(1, ((TableProperties) resolved.additionalProperties()).readCredentials().size());
    Request load = only(polaris.requests("GET", TABLE_PATH));
    assertNull(load.query());
    assertEquals("vended-credentials", load.header("x-iceberg-access-delegation"));
  }

  @Test
  void filtersSnapshotsWithoutVendingCredentialsWhenAskedForSnapshotsAlone() {
    serveTable(PolarisResponses.metadata());

    ResolvedAsset resolved =
        connector.resolveAsset(ASSET, new ResolveOptions(false, true), FOR_RECIPIENT);

    assertEquals(List.of(), ((TableProperties) resolved.additionalProperties()).readCredentials());
    Request load = only(polaris.requests("GET", TABLE_PATH));
    assertEquals("snapshots=refs", load.query());
    assertNull(load.header("x-iceberg-access-delegation"));
  }

  @Test
  void checksAProvidersAccessToTheTablesDataWhateverTheResolveOptions() {
    serveTable(PolarisResponses.metadata());

    // As the core adds a table to a share.
    ResolvedAsset resolved = connector.resolveAsset(ASSET, ResolveOptions.DEFAULT, PROVIDER);

    List<Request> loads = polaris.requests("GET", TABLE_PATH);
    assertEquals(
        List.of("provider-token", "server-token-1"),
        loads.stream().map(Request::bearerToken).toList());
    // Asking for credentials makes Polaris check TABLE_READ_DATA, not only TABLE_READ_PROPERTIES.
    assertEquals("vended-credentials", loads.get(0).header("x-iceberg-access-delegation"));
    assertNull(loads.get(1).header("x-iceberg-access-delegation"));
    assertEquals(List.of(), ((TableProperties) resolved.additionalProperties()).readCredentials());
  }

  @Test
  void checksAProvidersAccessAsTheProviderAndReadsTheTableAsTheServer() {
    serveTable(PolarisResponses.metadata());

    ResolvedAsset resolved =
        connector.resolveAsset(ASSET, ResolveOptions.WITH_READ_CREDENTIALS, PROVIDER);

    List<Request> loads = polaris.requests("GET", TABLE_PATH);
    assertEquals(
        List.of("provider-token", "server-token-1"),
        loads.stream().map(Request::bearerToken).toList());
    // Polaris vends credentials only to a caller who may read the table's data.
    assertEquals("vended-credentials", loads.get(0).header("x-iceberg-access-delegation"));
    // The credentials vended to the provider may allow writes, so none of them come back.
    StorageCredentials credentials =
        only(((TableProperties) resolved.additionalProperties()).readCredentials());
    assertEquals("server-key", credentials.credentials().get(StorageCredentials.ACCESS_KEY_ID));
  }

  @Test
  void refusesATableTheProviderMayNotRead() {
    polaris.on("GET", TABLE_PATH, Reply.error(403, "ForbiddenException"));

    assertThrows(
        AssetAccessDeniedException.class,
        () -> connector.resolveAsset(ASSET, ResolveOptions.DEFAULT, PROVIDER));
    assertEquals(
        List.of("provider-token"),
        polaris.requests("GET", TABLE_PATH).stream().map(Request::bearerToken).toList());
  }

  @Test
  void reportsAProviderTokenPolarisRejectsAsUnauthenticated() {
    polaris.on("GET", TABLE_PATH, Reply.error(401, "NotAuthorizedException"));

    assertThrows(
        CatalogAuthenticationException.class,
        () -> connector.resolveAsset(ASSET, ResolveOptions.DEFAULT, PROVIDER));
  }

  @Test
  void refusesATableReplacedWhileItIsBeingAdded() {
    polaris.on(
        "GET",
        TABLE_PATH,
        request ->
            Reply.ok(
                PolarisResponses.loadTable(
                    PolarisResponses.metadata(
                        PolarisResponses.LOCATION,
                        "provider-token".equals(request.bearerToken())
                            ? PolarisResponses.TABLE_UUID
                            : "another-uuid",
                        "{}"))));

    CatalogException failed =
        assertThrows(
            CatalogException.class,
            () -> connector.resolveAsset(ASSET, ResolveOptions.DEFAULT, PROVIDER));
    assertEquals(
        "Polaris table '" + TABLE + "' was replaced while it was being added", failed.getMessage());
  }

  @Test
  void refusesATableThatPolarisReturnsWithoutAMetadataLocation() {
    polaris.on(
        "GET",
        TABLE_PATH,
        Reply.ok("{\"metadata\": " + PolarisResponses.metadata() + ", \"config\": {}}"));

    CatalogException failed =
        assertThrows(
            CatalogException.class,
            () -> connector.resolveAsset(ASSET, ResolveOptions.DEFAULT, FOR_RECIPIENT));
    assertEquals(
        "Polaris returned table '" + TABLE + "' without a metadata-location", failed.getMessage());
  }

  @Test
  void refusesATableThatPolarisReturnsWithoutAUuidOrALocation() {
    String metadata = PolarisResponses.metadata();
    for (String[] missing :
        List.of(
            new String[] {"table-uuid", metadata.replaceFirst("\"table-uuid\": \"[^\"]*\", ", "")},
            new String[] {"location", metadata.replaceFirst("\"location\": \"[^\"]*\",", "")})) {
      polaris.on("GET", TABLE_PATH, Reply.ok(PolarisResponses.loadTable(missing[1])));

      CatalogException failed =
          assertThrows(
              CatalogException.class,
              () -> connector.resolveAsset(ASSET, ResolveOptions.DEFAULT, FOR_RECIPIENT));
      assertEquals(
          "Polaris returned table '" + TABLE + "' without a " + missing[0], failed.getMessage());
    }
  }

  @Test
  void reportsAProvidersLoadWithoutATableUuidAsSuch() {
    polaris.on(
        "GET",
        TABLE_PATH,
        request ->
            Reply.ok(
                PolarisResponses.loadTable(
                    "provider-token".equals(request.bearerToken())
                        ? PolarisResponses.metadata().replace("\"table-uuid\"", "\"no-uuid\"")
                        : PolarisResponses.metadata())));

    CatalogException failed =
        assertThrows(
            CatalogException.class,
            () -> connector.resolveAsset(ASSET, ResolveOptions.DEFAULT, PROVIDER));
    assertEquals(
        "Polaris returned table '" + TABLE + "' without a table-uuid", failed.getMessage());
  }

  @Test
  void reportsATableMissingFromPolarisAsNotFound() {
    polaris.on("GET", TABLE_PATH, Reply.error(404, "NoSuchTableException"));

    assertThrows(
        AssetNotFoundException.class,
        () -> connector.resolveAsset(ASSET, ResolveOptions.DEFAULT, FOR_RECIPIENT));
  }

  @Test
  void reportsATableTheServerMayNotReadAsOneThatMayNotBeShared() {
    polaris.on("GET", TABLE_PATH, Reply.error(403, "ForbiddenException"));

    assertThrows(
        AssetAccessDeniedException.class,
        () -> connector.resolveAsset(ASSET, ResolveOptions.DEFAULT, FOR_RECIPIENT));
  }

  @Test
  void retriesWithANewServerTokenWhenPolarisRejectsTheCurrentOne() {
    polaris.on(
        "GET",
        TABLE_PATH,
        request ->
            "server-token-1".equals(request.bearerToken())
                ? Reply.error(401, "NotAuthorizedException")
                : Reply.ok(PolarisResponses.loadTable(PolarisResponses.metadata())));

    connector.resolveAsset(ASSET, ResolveOptions.DEFAULT, FOR_RECIPIENT);

    assertEquals(
        List.of("server-token-1", "server-token-2"),
        polaris.requests("GET", TABLE_PATH).stream().map(Request::bearerToken).toList());
  }

  @Test
  void failsAsTheCatalogWhenPolarisRejectsTheServersNewTokenToo() {
    polaris.on("GET", TABLE_PATH, Reply.error(401, "NotAuthorizedException"));

    // Not as an authentication failure, which would read as the caller's own.
    CatalogException failed =
        assertThrows(
            CatalogException.class,
            () -> connector.resolveAsset(ASSET, ResolveOptions.DEFAULT, FOR_RECIPIENT));
    assertFalse(failed instanceof CatalogAuthenticationException);
    assertEquals("Polaris rejected the OpenSharing server's token", failed.getMessage());
    // Retried once, with a new token, and no more.
    assertEquals(
        List.of("server-token-1", "server-token-2"),
        polaris.requests("GET", TABLE_PATH).stream().map(Request::bearerToken).toList());
  }

  @Test
  void failsAsTheCatalogWhenPolarisWontIssueTheServerAToken() {
    // As a proxy that isn't Polaris might answer, which mustn't read as a missing table.
    polaris.on("POST", PolarisClient.TOKEN_PATH, Reply.error(404, "NotFoundException"));
    serveTable(PolarisResponses.metadata());

    CatalogException failed =
        assertThrows(
            CatalogException.class,
            () -> connector.resolveAsset(ASSET, ResolveOptions.DEFAULT, FOR_RECIPIENT));
    assertFalse(failed instanceof AssetNotFoundException);
    assertEquals(List.of(), polaris.requests("GET", TABLE_PATH));
  }

  @Test
  void namesNoTableWithAFullNameThatIsNotCatalogNamespaceTable() {
    assertThrows(
        AssetNotFoundException.class,
        () ->
            connector.resolveAsset(
                new Asset(AssetType.TABLE, "marketing.campaigns"),
                ResolveOptions.DEFAULT,
                FOR_RECIPIENT));
    assertEquals(List.of(), polaris.requests());
  }

  @Test
  void hasNoVolumes() {
    assertThrows(
        UnsupportedAssetTypeException.class,
        () ->
            connector.resolveAsset(
                new Asset(AssetType.VOLUME, TABLE), ResolveOptions.DEFAULT, FOR_RECIPIENT));
  }

  @Test
  void refusesATableThatKeepsFilesOutsideItsLocation() {
    for (String property :
        List.of(
            "write.data.path",
            "write.object-storage.path",
            "write.folder-storage.path",
            "write.metadata.path")) {
      serveTable(
          PolarisResponses.metadata(
              PolarisResponses.LOCATION,
              PolarisResponses.TABLE_UUID,
              "{\"%s\": \"s3://elsewhere/campaigns\"}".formatted(property)));

      assertThrows(
          UnsupportedAssetTypeException.class,
          () -> connector.resolveAsset(ASSET, ResolveOptions.DEFAULT, FOR_RECIPIENT),
          property);
      assertThrows(
          UnsupportedAssetTypeException.class,
          () ->
              connector.getStorageCredentials(
                  request(PolarisResponses.TABLE_UUID, null), FOR_RECIPIENT),
          property);
    }
  }

  @Test
  void refusesATableWithAnOldDataPathOutsideItsLocationThoughTheCurrentOneIsUnder() {
    // Files written while write.folder-storage.path was in force stay there.
    serveTable(
        PolarisResponses.metadata(
            PolarisResponses.LOCATION,
            PolarisResponses.TABLE_UUID,
            "{\"write.data.path\": \"%s/data\", \"write.folder-storage.path\": \"s3://old/data\"}"
                .formatted(PolarisResponses.LOCATION)));

    UnsupportedAssetTypeException refused =
        assertThrows(
            UnsupportedAssetTypeException.class,
            () -> connector.resolveAsset(ASSET, ResolveOptions.DEFAULT, FOR_RECIPIENT));
    assertTrue(refused.getMessage().contains("write.folder-storage.path"), refused.getMessage());
  }

  @Test
  void refusesATableWhoseCurrentMetadataIsOutsideItsLocation() {
    polaris.on(
        "GET",
        TABLE_PATH,
        Reply.ok(
            "{\"metadata-location\": \"s3://elsewhere/campaigns/metadata/00002.metadata.json\","
                + " \"metadata\": "
                + PolarisResponses.metadata()
                + ", \"config\": {}}"));

    UnsupportedAssetTypeException refused =
        assertThrows(
            UnsupportedAssetTypeException.class,
            () -> connector.resolveAsset(ASSET, ResolveOptions.DEFAULT, FOR_RECIPIENT));
    assertTrue(refused.getMessage().contains("at its metadata-location"), refused.getMessage());
    assertThrows(
        UnsupportedAssetTypeException.class,
        () ->
            connector.getStorageCredentials(
                request(PolarisResponses.TABLE_UUID, null), FOR_RECIPIENT));
  }

  @Test
  void vendsReadCredentialsOnly() {
    serveTable(PolarisResponses.metadata());

    assertThrows(
        UnsupportedOperationException.class,
        () ->
            connector.getStorageCredentials(
                new CredentialRequest(
                    AssetType.TABLE, TABLE, PolarisResponses.TABLE_UUID, null, null, null),
                FOR_RECIPIENT));
    assertEquals(List.of(), polaris.requests("GET", TABLE_PATH));
  }

  @Test
  void sharesATableThatKeepsItsDataUnderItsLocation() {
    serveTable(
        PolarisResponses.metadata(
            PolarisResponses.LOCATION,
            PolarisResponses.TABLE_UUID,
            "{\"write.data.path\": \"" + PolarisResponses.LOCATION + "/data\"}"));

    assertEquals(
        PolarisResponses.TABLE_UUID,
        connector.resolveAsset(ASSET, ResolveOptions.DEFAULT, FOR_RECIPIENT).catalogAssetId());
  }

  @Test
  void vendsTheServersCredentialsForTheSharedTableWhoeverAsks() {
    serveTable(PolarisResponses.metadata());

    for (AuthContext auth : List.of(FOR_RECIPIENT, PROVIDER)) {
      StorageCredentials credentials =
          only(connector.getStorageCredentials(request(PolarisResponses.TABLE_UUID, null), auth));

      assertEquals(PolarisResponses.LOCATION, credentials.prefix());
      assertEquals("server-key", credentials.credentials().get(StorageCredentials.ACCESS_KEY_ID));
    }
    for (Request load : polaris.requests("GET", TABLE_PATH)) {
      assertEquals("server-token-1", load.bearerToken());
      assertEquals("snapshots=refs", load.query());
      assertEquals("vended-credentials", load.header("x-iceberg-access-delegation"));
    }
  }

  @Test
  void refusesCredentialsForATableReplacedSinceItWasShared() {
    serveTable(PolarisResponses.metadata());

    assertThrows(
        AssetNotFoundException.class,
        () -> connector.getStorageCredentials(request("another-uuid", null), FOR_RECIPIENT));
  }

  @Test
  void vendsCredentialsForTheTablesLocationOnly() {
    serveTable(PolarisResponses.metadata());

    assertEquals(
        1,
        connector
            .getStorageCredentials(
                request(PolarisResponses.TABLE_UUID, PolarisResponses.LOCATION + "/"),
                FOR_RECIPIENT)
            .size());
    CatalogException refused =
        assertThrows(
            CatalogException.class,
            () ->
                connector.getStorageCredentials(
                    request(PolarisResponses.TABLE_UUID, "s3://bucket/sales/other"),
                    FOR_RECIPIENT));
    assertEquals(CatalogException.class, refused.getClass());
    assertEquals(
        "storage location 's3://bucket/sales/other' is not part of table '" + TABLE + "'",
        refused.getMessage());
    // A location that only starts with the table's, or contains it, isn't the table's.
    for (String outside : List.of(PolarisResponses.LOCATION + "-old", "s3://bucket/sales")) {
      CatalogException outsideRefused =
          assertThrows(
              CatalogException.class,
              () ->
                  connector.getStorageCredentials(
                      request(PolarisResponses.TABLE_UUID, outside), FOR_RECIPIENT));
      assertEquals(
          "storage location '" + outside + "' is not part of table '" + TABLE + "'",
          outsideRefused.getMessage());
    }
  }

  @Test
  void reportsAnyOtherPolarisFailureAsTheCatalogs() {
    polaris.on("GET", TABLE_PATH, Reply.error(503, "ServiceUnavailableException"));

    PolarisException failed =
        assertThrows(
            PolarisException.class,
            () -> connector.resolveAsset(ASSET, ResolveOptions.DEFAULT, FOR_RECIPIENT));
    assertEquals(503, failed.status());
  }

  /**
   * Serves the table with {@code metadata}. Each token gets its own credentials, so a test can tell
   * which token they were vended to: the server's or the provider's.
   */
  private void serveTable(String metadata) {
    polaris.on(
        "GET",
        TABLE_PATH,
        request ->
            Reply.ok(
                request.header("x-iceberg-access-delegation") == null
                    ? PolarisResponses.loadTable(metadata)
                    : PolarisResponses.loadTableWithCredentials(metadata, keyFor(request))));
  }

  private static String keyFor(Request request) {
    return request.bearerToken().startsWith("server-token") ? "server-key" : "provider-key";
  }

  private static CredentialRequest request(String catalogAssetId, String storageLocation) {
    return new CredentialRequest(
        AssetType.TABLE, TABLE, catalogAssetId, storageLocation, StorageOperation.READ, null);
  }

  private static JsonNode json(String text) throws Exception {
    return JSON.readTree(text);
  }

  private static <T> T only(List<T> items) {
    assertEquals(1, items.size(), items.toString());
    return items.get(0);
  }
}
