package io.opensharing.protocol.iceberg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.server.ServiceRequestContext;
import io.netty.util.AttributeKey;
import io.opensharing.asset.table.iceberg.IcebergStorageCredential;
import io.opensharing.asset.table.iceberg.IcebergTable;
import io.opensharing.asset.table.iceberg.ProtocolIcebergTables;
import io.opensharing.protocol.RecipientTokenDecorator;
import io.opensharing.recipient.RecipientPrincipal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class IcebergLoadTableRefreshTest {

  @Test
  void legacyConfigAdvertisesTheRefresherOfEachStorageWithOneExpiringCredential() {
    // One expiring S3 credential and one expiring GCS credential.
    IcebergStorageCredential refreshableS3 =
        new IcebergStorageCredential(
            "s3://bucket/table/",
            Map.of("s3.session-token", "first", "s3.session-token-expires-at-ms", "1"));
    IcebergStorageCredential gcs =
        new IcebergStorageCredential(
            "gs://bucket/table/",
            Map.of("gcs.oauth2.token", "second", "gcs.oauth2.token-expires-at", "1"));
    LoadTableResponse refreshable = load(List.of(refreshableS3, gcs));
    // Each refresher uses the shared table's credentials endpoint.
    assertEquals(PATH, refreshable.config().get("client.refresh-credentials-endpoint"));
    assertEquals(PATH, refreshable.config().get("gcs.oauth2.refresh-credentials-endpoint"));
    // Every credential supplies its properties.
    assertEquals("first", refreshable.config().get("s3.session-token"));
    assertEquals("second", refreshable.config().get("gcs.oauth2.token"));
    // Both complete credentials are vended.
    assertEquals(List.of(refreshableS3, gcs), refreshable.storageCredentials());

    // With static S3 keys, config names no S3 refresher, so the client keeps those keys.
    IcebergStorageCredential staticS3 =
        new IcebergStorageCredential(
            "s3://bucket/table/",
            Map.of("s3.access-key-id", "AKIATEST", "s3.secret-access-key", "secret"));
    LoadTableResponse fixed = load(List.of(staticS3, gcs));
    assertFalse(fixed.config().containsKey("client.refresh-credentials-endpoint"));
    assertEquals(PATH, fixed.config().get("gcs.oauth2.refresh-credentials-endpoint"));
  }

  /**
   * Iceberg's S3 refresher fails unless loadCredentials returns exactly one S3 credential, and its
   * GCS refresher likewise, so neither is advertised for a table with more.
   */
  @Test
  void legacyConfigAdvertisesNoRefresherForTwoCredentialsOfOneStorage() {
    // The table's own S3 credential and a bucket-wide one, both expiring.
    LoadTableResponse twoS3 =
        load(
            List.of(
                new IcebergStorageCredential(
                    "s3://bucket/table/",
                    Map.of("s3.session-token", "table", "s3.session-token-expires-at-ms", "1")),
                new IcebergStorageCredential(
                    "s3://bucket/",
                    Map.of("s3.session-token", "bucket", "s3.session-token-expires-at-ms", "1"))));
    assertFalse(twoS3.config().containsKey("client.refresh-credentials-endpoint"));
    // The table's own credential is still the one in config.
    assertEquals("table", twoS3.config().get("s3.session-token"));

    // Two GCS credentials.
    LoadTableResponse twoGcs =
        load(
            List.of(
                new IcebergStorageCredential(
                    "gs://bucket/table/",
                    Map.of("gcs.oauth2.token", "table", "gcs.oauth2.token-expires-at", "1")),
                new IcebergStorageCredential(
                    "gs://other/",
                    Map.of("gcs.oauth2.token", "other", "gcs.oauth2.token-expires-at", "1"))));
    assertFalse(twoGcs.config().containsKey("gcs.oauth2.refresh-credentials-endpoint"));
  }

  /** Iceberg's ADLS refresher needs one credential per storage account, matched by host. */
  @Test
  void legacyConfigAdvertisesTheAdlsRefresherForOneCredentialPerAccount() {
    IcebergStorageCredential root = azure("abfss://data@root.dfs.core.windows.net/table/");
    // The refresher picks an account's credential as the one whose prefix contains the account's
    // host, so it can refresh next to another account, even one whose name contains this one's,
    for (IcebergStorageCredential other :
        List.of(
            azure("abfss://data@aux.dfs.core.windows.net/files/"),
            azure("abfss://data@root2.dfs.core.windows.net/x/"),
            // the account under its Blob host, a container named after the account,
            azure("abfss://logs@root.blob.core.windows.net/"),
            azure("abfss://root@other.dfs.core.windows.net/x/"),
            // or a credential of another storage named after the account.
            new IcebergStorageCredential(
                "s3://root-lake/x/",
                Map.of("s3.session-token", "token", "s3.session-token-expires-at-ms", "1")))) {
      LoadTableResponse distinct = load(List.of(root, other));
      assertEquals(
          PATH, distinct.config().get("adls.refresh-credentials-endpoint"), other.prefix());
    }
    // None is advertised when another prefix contains the host: two containers of one account,
    // or another account whose host ends with this one's.
    for (String other :
        List.of(
            "abfss://logs@root.dfs.core.windows.net/",
            "abfss://data@aroot.dfs.core.windows.net/x/")) {
      LoadTableResponse ambiguous = load(List.of(root, azure(other)));
      assertFalse(ambiguous.config().containsKey("adls.refresh-credentials-endpoint"), other);
    }
  }

  /**
   * Iceberg's refresher looks up each Azure token by its path's host, which for a WASB table's
   * abfss files is a Data Lake host no WASB prefix contains, so none is advertised for one.
   */
  @Test
  void legacyConfigAdvertisesNoAdlsRefresherForAWasbCredential() {
    IcebergStorageCredential wasb = azure("wasbs://data@root.blob.core.windows.net/table/");
    assertFalse(load(List.of(wasb)).config().containsKey("adls.refresh-credentials-endpoint"));
    // Nor next to an abfss credential, since the refresher would serve the WASB table's files too.
    IcebergStorageCredential abfss = azure("abfss://data@aux.dfs.core.windows.net/files/");
    assertFalse(
        load(List.of(abfss, wasb)).config().containsKey("adls.refresh-credentials-endpoint"));
  }

  /** An expiring Azure credential for the account host in {@code prefix}. */
  private static IcebergStorageCredential azure(String prefix) {
    int at = prefix.indexOf('@');
    String host = prefix.substring(at + 1, prefix.indexOf('/', at));
    return new IcebergStorageCredential(
        prefix,
        Map.of("adls.sas-token." + host, "sas", "adls.sas-token-expires-at-ms." + host, "1"));
  }

  private static final String PATH = "v1/shares/share/namespaces/lake/tables/trips/credentials";

  /** loadTable with vended credentials through the real service, for a stubbed catalog lookup. */
  private static LoadTableResponse load(List<IcebergStorageCredential> credentials) {
    // Stub the catalog lookup so the test exercises the service's response configuration.
    ProtocolIcebergTables catalog =
        new ProtocolIcebergTables(null, null, null) {
          @Override
          public IcebergTable loadTable(
              RecipientPrincipal recipient,
              String share,
              String schema,
              String table,
              boolean withCredentials,
              boolean referencedSnapshotsOnly) {
            return new IcebergTable(
                "s3://bucket/table/metadata.json",
                JsonNodeFactory.instance.objectNode(),
                credentials);
          }
        };
    IcebergRestCatalogService service = new IcebergRestCatalogService(null, null, catalog);
    // A request context with the principal authentication normally attaches.
    ServiceRequestContext ctx = ServiceRequestContext.of(HttpRequest.of(HttpMethod.GET, "/"));
    ctx.setAttr(
        AttributeKey.valueOf(RecipientTokenDecorator.class, "recipient"),
        new RecipientPrincipal(UUID.randomUUID()));
    return service.loadTable(ctx, "share", "lake", "trips", null, "vended-credentials");
  }
}
