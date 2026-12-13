package io.opensharing.protocol.iceberg;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.opensharing.asset.table.iceberg.IcebergStorageCredential;
import io.opensharing.catalog.CloudProvider;
import io.opensharing.catalog.StorageCredentials;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LoadTableResponseTest {

  private static final Instant EXPIRATION = Instant.parse("2026-01-01T00:00:00Z");

  @Test
  void legacyConfigHasTheSasTokenOfEveryAzureAccount() {
    // A table in one Azure account with files in a second, most specific credential first.
    List<IcebergStorageCredential> credentials =
        List.of(
            azure("abfss://data@root.dfs.core.windows.net/table/", "root-sas"),
            azure("abfss://data@aux.dfs.core.windows.net/files/", "aux-sas"));

    Map<String, String> config = LoadTableResponse.legacyConfig(credentials);

    // A client that reads only config finds a token for each account, by host and by name.
    assertEquals("root-sas", config.get("adls.sas-token.root.dfs.core.windows.net"));
    assertEquals("aux-sas", config.get("adls.sas-token.aux.dfs.core.windows.net"));
    assertEquals("root-sas", config.get("adls.sas-token.root"));
    assertEquals("aux-sas", config.get("adls.sas-token.aux"));
    // It holds every property of both credentials.
    assertEquals(
        credentials.get(0).config().size() + credentials.get(1).config().size(), config.size());
  }

  @Test
  void legacyConfigKeepsTheMostSpecificValueOfASharedProperty() {
    // Two S3 credentials set the same properties; the table's own comes first.
    List<IcebergStorageCredential> credentials =
        List.of(s3("s3://bucket/table/", "table-key"), s3("s3://bucket/", "bucket-key"));

    Map<String, String> config = LoadTableResponse.legacyConfig(credentials);

    // config has S3's single key pair, the table's own.
    assertEquals("table-key", config.get("s3.access-key-id"));
    assertEquals(credentials.get(0).config(), config);
  }

  private static IcebergStorageCredential azure(String prefix, String sasToken) {
    return IcebergStorageCredential.from(
        new StorageCredentials(
            prefix,
            CloudProvider.AZURE,
            Map.of(StorageCredentials.SAS_TOKEN, sasToken),
            EXPIRATION));
  }

  private static IcebergStorageCredential s3(String prefix, String accessKeyId) {
    return IcebergStorageCredential.from(
        new StorageCredentials(
            prefix,
            CloudProvider.AWS,
            Map.of(
                StorageCredentials.ACCESS_KEY_ID, accessKeyId,
                StorageCredentials.SECRET_ACCESS_KEY, accessKeyId + "-secret",
                StorageCredentials.SESSION_TOKEN, accessKeyId + "-token"),
            EXPIRATION));
  }
}
