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

  /** Iceberg's ADLS refresher accepts one credential per storage account. */
  @Test
  void legacyConfigAdvertisesTheAdlsRefresherForOneCredentialPerAccount() {
    IcebergStorageCredential root = azure("abfss://data@root.dfs.core.windows.net/table/");
    // Credentials for two accounts can be refreshed.
    LoadTableResponse twoAccounts =
        load(List.of(root, azure("abfss://data@aux.dfs.core.windows.net/files/")));
    assertEquals(PATH, twoAccounts.config().get("adls.refresh-credentials-endpoint"));
    // Two credentials for one account, in any case, cannot.
    LoadTableResponse oneAccount =
        load(List.of(root, azure("abfss://logs@ROOT.dfs.core.windows.net/")));
    assertFalse(oneAccount.config().containsKey("adls.refresh-credentials-endpoint"));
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
              boolean withCredentials) {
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
    return service.loadTable(ctx, "share", "lake", "trips", "vended-credentials");
  }
}
