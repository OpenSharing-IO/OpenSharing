package io.opensharing.protocol;

import static io.opensharing.protocol.IcebergConfigTest.ICEBERG;
import static io.opensharing.protocol.IcebergConfigTest.assertAdvertised;
import static io.opensharing.protocol.IcebergConfigTest.assertIcebergError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.linecorp.armeria.common.HttpMethod;
import io.opensharing.TestServer.Response;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class IcebergLoadTableTest extends LocalIcebergTableSupport {

  private static String bearer;

  @BeforeAll
  static void shareTheTables() {
    createShare("iceberg-load");
    addObject("iceberg-load", "TABLE", "main.lake.trips", "lake.trips");
    addObject("iceberg-load", "TABLE", "main.lake.astray", "lake.astray");
    addObject("iceberg-load", "TABLE", "main.lake.unpointed", "lake.unpointed");
    addObject("iceberg-load", "TABLE", "main.lake.respelled", "lake.respelled");
    addObject("iceberg-load", "TABLE", "main.lake.history", "lake.history");
    addObject("iceberg-load", "TABLE", "main.sales.orders", "lake.orders");
    bearer = createAndActivateRecipient("iceberg-load-partner");
    grant("iceberg-load", "iceberg-load-partner");
  }

  @Test
  void loadsTheCurrentMetadataWithCredentialsForTheTablesLocation() {
    // Load the table, asking for vended credentials.
    Response loaded = load(table("LAKE", "TRIPS"), "vended-credentials");
    assertEquals(200, loaded.status());
    JsonNode body = loaded.body();
    // It returns the catalog's metadata location and the metadata JSON there, unchanged.
    assertEquals(file(TRIPS_METADATA), body.path("metadata-location").asText());
    JsonNode metadata = body.path("metadata");
    assertEquals(TABLE_UUID, metadata.path("table-uuid").asText());
    assertEquals(2, metadata.path("format-version").asInt());
    JsonNode column = metadata.path("schemas").path(0).path("fields").path(0);
    assertEquals("id", column.path("name").asText());

    // The local catalog vends placeholder AWS credentials, scoped to the table's location.
    JsonNode credentials = body.path("storage-credentials");
    assertEquals(1, credentials.size());
    assertEquals(location("trips"), credentials.path(0).path("prefix").asText());
    JsonNode config = credentials.path(0).path("config");
    assertTrue(config.path("s3.access-key-id").asText().startsWith("ASIA"));
    assertTrue(config.has("s3.secret-access-key"));
    assertTrue(config.path("s3.session-token-expires-at-ms").asLong() > 0);
    // Iceberg's S3 refresher refreshes only credentials whose prefix is s3://, and these are for
    // the local table's file:// location, so config names no refresher for them.
    JsonNode legacyConfig = body.path("config");
    assertTrue(legacyConfig.path("client.refresh-credentials-endpoint").isMissingNode());
    // Credential values remain the same in both representations.
    config.fields()
        .forEachRemaining(
            entry -> assertEquals(entry.getValue(), legacyConfig.path(entry.getKey())));
    // The endpoint is not copied into the storage credential itself.
    assertTrue(config.path("client.refresh-credentials-endpoint").isMissingNode());
  }

  /** As the Iceberg REST spec defines, credentials are only vended to a client that asks. */
  @Test
  void vendsCredentialsOnlyWhenTheClientAsksForThem() {
    // Without vended-credentials in the header, only the metadata comes back.
    for (String delegation : new String[] {null, "remote-signing"}) {
      Response loaded = load(table("lake", "trips"), delegation);
      assertEquals(200, loaded.status());
      assertEquals(TABLE_UUID, loaded.body().path("metadata").path("table-uuid").asText());
      assertTrue(loaded.body().path("storage-credentials").isMissingNode());
      assertTrue(loaded.body().path("config").isMissingNode());
    }

    // The header is a comma-separated list, in any case.
    Response loaded = load(table("lake", "trips"), "remote-signing, Vended-Credentials");
    assertEquals(1, loaded.body().path("storage-credentials").size());
  }

  /** As the Iceberg REST spec defines, the client chooses which snapshots the metadata lists. */
  @Test
  void listsOnlyTheSnapshotsOfBranchesAndTagsWhenTheClientAsksForRefs() {
    // Without the parameter, and with snapshots=all, the metadata lists every snapshot.
    for (String all : new String[] {"", "?snapshots=all"}) {
      Response loaded = server.get(table("lake", "history") + all, bearer);
      assertEquals(200, loaded.status());
      assertEquals(file(HISTORY_METADATA), loaded.body().path("metadata-location").asText());
      assertEquals(List.of(1L, 2L, 3L), snapshotIds(loaded, "snapshots"));
    }

    // With snapshots=refs it lists only the main branch's snapshot and the tagged one.
    Response refs = load(table("lake", "history") + "?snapshots=refs", "vended-credentials");
    assertEquals(200, refs.status());
    assertEquals(file(HISTORY_METADATA), refs.body().path("metadata-location").asText());
    assertEquals(List.of(1L, 3L), snapshotIds(refs, "snapshots"));
    // The rest of the metadata is unchanged: the snapshot log still names all three.
    assertEquals(List.of(1L, 2L, 3L), snapshotIds(refs, "snapshot-log"));
    assertEquals(3, refs.body().path("metadata").path("current-snapshot-id").asLong());
    assertEquals(1, refs.body().path("storage-credentials").size());

    // Any other value is a bad request.
    Response rejected = server.get(table("lake", "history") + "?snapshots=none", bearer);
    assertIcebergError(rejected, 400, "BadRequestException");
    assertEquals(
        "the snapshots parameter must be 'all' or 'refs'",
        rejected.body().path("error").path("message").asText());
  }

  /** A table root and its metadata may spell the same local directory as different URIs. */
  @Test
  void loadsMetadataWhoseFileUriIsSpelledDifferentlyFromTheTableLocation() {
    // The table root is file:///..., as Path.toUri() spells it; its metadata is file:/..., as
    // File.toURI() spells it. Both name the same file.
    String metadataLocation = tables.toFile().toURI() + RESPELLED_METADATA;
    assertEquals(tables.resolve(RESPELLED_METADATA), Path.of(URI.create(metadataLocation)));
    assertNotEquals(file(RESPELLED_METADATA), metadataLocation);

    // The table whose locations are spelled alike loads.
    assertEquals(200, server.get(table("lake", "trips"), bearer).status());
    // So does the table whose locations are spelled differently, with its metadata location as the
    // catalog has it.
    Response loaded = server.get(table("lake", "respelled"), bearer);
    assertEquals(200, loaded.status());
    assertEquals(metadataLocation, loaded.body().path("metadata-location").asText());
  }

  @Test
  void reportsTablesItCannotLoadAsNoSuchTable() {
    // A table the share doesn't have is a missing table.
    assertIcebergError(server.get(table("lake", "missing"), bearer), 404, "NoSuchTableException");
    // So is a Delta table, which the Iceberg catalog can't load.
    Response delta = server.get(table("lake", "orders"), bearer);
    assertIcebergError(delta, 404, "NoSuchTableException");
    assertEquals(
        "table 'lake.orders' is not an Iceberg table",
        delta.body().path("error").path("message").asText());
    // A schema the share doesn't have is a missing table too, as the Iceberg spec has it.
    assertIcebergError(server.get(table("missing", "trips"), bearer), 404, "NoSuchTableException");
  }

  /** What is wrong with the catalog's pointer stays in the log, as for any catalog failure. */
  @Test
  void reportsBadMetadataPointersAsServiceFailures() {
    // Metadata outside the table's location, or no metadata location, fails generically.
    for (String broken : new String[] {"astray", "unpointed"}) {
      Response failed = load(table("lake", broken), "vended-credentials");
      assertIcebergError(failed, 502, "ServiceFailureException");
      assertEquals(
          "the catalog failed to serve the request",
          failed.body().path("error").path("message").asText());
    }
  }

  @Test
  void configListsLoadTable() {
    // getConfig lists loadTable.
    JsonNode endpoints =
        server.get(ICEBERG + "/v1/config?warehouse=iceberg-load", bearer).body().path("endpoints");
    assertAdvertised(endpoints, "GET /v1/{prefix}/namespaces/{namespace}/tables/{table}");
  }

  /** Loads {@code path}, with {@code delegation} as the access delegation header unless null. */
  private static Response load(String path, String delegation) {
    return delegation == null
        ? server.get(path, bearer)
        : server.call(
            HttpMethod.GET, path, bearer, null, "X-Iceberg-Access-Delegation", delegation);
  }

  private static String table(String namespace, String table) {
    return ICEBERG + "/v1/shares/iceberg-load/namespaces/" + namespace + "/tables/" + table;
  }

  /** The snapshot ids of the entries of the loaded metadata's array {@code field}, in order. */
  private static List<Long> snapshotIds(Response loaded, String field) {
    List<Long> ids = new ArrayList<>();
    loaded
        .body()
        .path("metadata")
        .path(field)
        .forEach(entry -> ids.add(entry.path("snapshot-id").asLong()));
    return ids;
  }
}
