package io.opensharing.asset.table.iceberg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.opensharing.catalog.CloudProvider;
import io.opensharing.catalog.StorageCredentials;
import io.opensharing.exception.CatalogException;
import io.opensharing.protocol.iceberg.LoadTableResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class IcebergStorageCredentialTest {

  private static final Instant EXPIRATION = Instant.parse("2026-01-01T00:00:00Z");
  private static final String EXPIRES_AT = Long.toString(EXPIRATION.toEpochMilli());

  @Test
  void advertisesRefreshOnlyForExpiringCredentials() {
    // S3 requires both the session token and expiry.
    IcebergStorageCredential session =
        new IcebergStorageCredential(
            "s3://bucket/t",
            Map.of("s3.session-token", "token", "s3.session-token-expires-at-ms", "1"));
    // Session credentials advertise the S3 refresher.
    assertEquals(
        "path",
        session.configWithRefreshEndpoint("path").get("client.refresh-credentials-endpoint"));
    // Static S3 credentials and an incomplete session cannot use the refresher.
    for (Map<String, String> config :
        List.of(Map.of("s3.access-key-id", "key"), Map.of("s3.session-token", "token"))) {
      assertFalse(
          new IcebergStorageCredential("s3://bucket/t", config)
              .configWithRefreshEndpoint("path")
              .containsKey("client.refresh-credentials-endpoint"));
    }
    // GCS and ADLS use their own endpoint keys when expiration is present.
    IcebergStorageCredential gcs =
        new IcebergStorageCredential(
            "gs://bucket/t",
            Map.of("gcs.oauth2.token", "token", "gcs.oauth2.token-expires-at", "1"));
    IcebergStorageCredential adls =
        new IcebergStorageCredential(
            "abfss://container@acct/t", Map.of("adls.sas-token-expires-at-ms.acct", "1"));
    // Each refresher sees its provider's endpoint.
    assertEquals(
        "path",
        gcs.configWithRefreshEndpoint("path").get("gcs.oauth2.refresh-credentials-endpoint"));
    assertEquals(
        "path", adls.configWithRefreshEndpoint("path").get("adls.refresh-credentials-endpoint"));
    // Without expiry neither provider advertises refresh.
    assertFalse(
        new IcebergStorageCredential("gs://bucket/t", Map.of("gcs.oauth2.token", "token"))
            .configWithRefreshEndpoint("path")
            .containsKey("gcs.oauth2.refresh-credentials-endpoint"));
    assertFalse(
        new IcebergStorageCredential(
                "abfss://container@acct/t", Map.of("adls.sas-token.acct", "token"))
            .configWithRefreshEndpoint("path")
            .containsKey("adls.refresh-credentials-endpoint"));
  }

  @Test
  void rejectsCredentialsWithoutACloudProvider() {
    // A missing provider is a catalog error, rather than an unchecked null failure.
    CatalogException error =
        assertThrows(
            CatalogException.class,
            () ->
                IcebergStorageCredential.from(
                    new StorageCredentials("gs://bucket/table/", null, Map.of(), EXPIRATION)));
    // The error identifies the invalid catalog response.
    assertEquals("the catalog returned credentials without a cloud provider", error.getMessage());
  }

  @Test
  void rejectsCredentialsWithoutAPrefix() {
    // A missing or blank prefix is a catalog error, since clients pick credentials by prefix.
    for (String prefix : new String[] {null, " "}) {
      CatalogException error =
          assertThrows(
              CatalogException.class,
              () ->
                  IcebergStorageCredential.from(
                      new StorageCredentials(prefix, CloudProvider.AWS, Map.of(), EXPIRATION)));
      // The error identifies the invalid catalog response.
      assertEquals(
          "the catalog returned credentials without a storage prefix", error.getMessage());
    }
  }

  @Test
  void mapsAwsSessionCredentialsAndRegion() {
    // Map AWS session credentials with a region.
    IcebergStorageCredential credential =
        IcebergStorageCredential.from(
            new StorageCredentials(
                "s3://bucket/table/",
                CloudProvider.AWS,
                Map.of(
                    StorageCredentials.ACCESS_KEY_ID, "ASIATEST",
                    StorageCredentials.SECRET_ACCESS_KEY, "secret",
                    StorageCredentials.SESSION_TOKEN, "session",
                    StorageCredentials.REGION, "us-west-2"),
                EXPIRATION));

    // They keep their prefix, under Iceberg's s3.* and client.region keys, with the expiry.
    assertEquals("s3://bucket/table/", credential.prefix());
    assertEquals(
        Map.of(
            "s3.access-key-id", "ASIATEST",
            "s3.secret-access-key", "secret",
            "s3.session-token", "session",
            "s3.session-token-expires-at-ms", EXPIRES_AT,
            "client.region", "us-west-2"),
        credential.config());
  }

  @Test
  void mapsR2CredentialsWithTheAccountsEndpoint() {
    // Map R2 credentials for an r2:// prefix.
    IcebergStorageCredential credential =
        IcebergStorageCredential.from(
            new StorageCredentials(
                "r2://bucket@account.r2.cloudflarestorage.com/table/",
                CloudProvider.R2,
                Map.of(
                    StorageCredentials.ACCESS_KEY_ID, "key",
                    StorageCredentials.SECRET_ACCESS_KEY, "secret",
                    StorageCredentials.SESSION_TOKEN, "session"),
                EXPIRATION));

    // They are S3 credentials at the account's endpoint, with path-style access and region auto.
    // Iceberg's S3FileIO opens R2 objects through s3:// paths.
    assertEquals("s3://bucket/table/", credential.prefix());
    // The endpoint still identifies the R2 account.
    assertEquals(
        "https://account.r2.cloudflarestorage.com", credential.config().get("s3.endpoint"));
    assertEquals("true", credential.config().get("s3.path-style-access"));
    assertEquals("auto", credential.config().get("client.region"));
    assertEquals("key", credential.config().get("s3.access-key-id"));
  }

  @Test
  void keysAnAzureSasTokenByTheAccountsHostAndName() {
    // Map an Azure SAS token for an abfss:// prefix.
    IcebergStorageCredential credential =
        IcebergStorageCredential.from(
            new StorageCredentials(
                "abfss://container@account.dfs.core.windows.net/table/",
                CloudProvider.AZURE,
                Map.of(StorageCredentials.SAS_TOKEN, "sv=sig"),
                EXPIRATION));

    // The token and its expiry are keyed by the account's host and by its name.
    assertEquals(
        Map.of(
            "adls.sas-token.account.dfs.core.windows.net", "sv=sig",
            "adls.sas-token-expires-at-ms.account.dfs.core.windows.net", EXPIRES_AT,
            "adls.sas-token.account", "sv=sig",
            "adls.sas-token-expires-at-ms.account", EXPIRES_AT),
        credential.config());
  }

  @Test
  void mapsAGcsOauthToken() {
    // Map a GCS OAuth token.
    IcebergStorageCredential credential =
        IcebergStorageCredential.from(
            new StorageCredentials(
                "gs://bucket/table/",
                CloudProvider.GCP,
                Map.of(StorageCredentials.OAUTH_TOKEN, "ya29.token"),
                EXPIRATION));

    // It is gcs.oauth2.token, with its expiry.
    assertEquals(
        Map.of("gcs.oauth2.token", "ya29.token", "gcs.oauth2.token-expires-at", EXPIRES_AT),
        credential.config());
  }

  @Test
  void requiresAnExpirationAndTheProvidersFields() {
    // Credentials without an expiration are rejected.
    assertThrows(
        CatalogException.class,
        () ->
            IcebergStorageCredential.from(
                new StorageCredentials(
                    "gs://bucket/table/",
                    CloudProvider.GCP,
                    Map.of(StorageCredentials.OAUTH_TOKEN, "ya29.token"),
                    null)));
    // AWS credentials missing their secret are rejected.
    assertThrows(
        CatalogException.class,
        () ->
            IcebergStorageCredential.from(
                new StorageCredentials(
                    "s3://bucket/table/",
                    CloudProvider.AWS,
                    Map.of(StorageCredentials.ACCESS_KEY_ID, "ASIATEST"),
                    EXPIRATION)));
  }

  @Test
  void tableAndResponseDoNotPrintMetadataOrCredentialValues() {
    // Metadata can contain sensitive data.
    ObjectNode metadata = JsonNodeFactory.instance.objectNode().put("field", "private-metadata");
    // Credential values must be kept out of logs.
    IcebergStorageCredential credential =
        new IcebergStorageCredential("s3://bucket/table/", Map.of("secret-key", "private-value"));
    // The internal table holds both metadata and credentials.
    IcebergTable table =
        new IcebergTable("s3://bucket/table/metadata.json", metadata, List.of(credential));
    // The response also carries config values.
    LoadTableResponse response =
        new LoadTableResponse(
            table.metadataLocation(), metadata, credential.config(), List.of(credential));

    // Check both string representations.
    for (String printed : List.of(table.toString(), response.toString())) {
      // The location remains useful for diagnosis.
      assertTrue(printed.contains("s3://bucket/table/"));
      // The metadata is not exposed.
      assertFalse(printed.contains("private-metadata"));
      // The credential value is not exposed.
      assertFalse(printed.contains("private-value"));
    }
    // The response includes config keys and credential prefixes.
    assertTrue(response.toString().contains("secret-key"));
  }

  @Test
  void neverPrintsTheSecrets() {
    // Print mapped GCS credentials.
    String printed =
        IcebergStorageCredential.from(
                new StorageCredentials(
                    "gs://bucket/table/",
                    CloudProvider.GCP,
                    Map.of(StorageCredentials.OAUTH_TOKEN, "ya29.token"),
                    EXPIRATION))
            .toString();

    // The token is left out; its key name is kept.
    assertFalse(printed.contains("ya29.token"));
    assertTrue(printed.contains("gcs.oauth2.token"));
  }

  @Test
  void azurePathsNeedNotBeLegalUris() {
    // Hadoop paths may contain unescaped spaces or percent signs.
    for (String path : List.of("table with space/", "table%/")) {
      // Map the token using only the authority, not a URI parser for the path.
      IcebergStorageCredential credential =
          IcebergStorageCredential.from(
              new StorageCredentials(
                  "abfss://container@account.dfs.core.windows.net/" + path,
                  CloudProvider.AZURE,
                  Map.of(StorageCredentials.SAS_TOKEN, "sv=sig"),
                  EXPIRATION));

      // Both Iceberg account-key conventions retain the SAS token and expiration.
      assertEquals(
          Map.of(
              "adls.sas-token.account.dfs.core.windows.net", "sv=sig",
              "adls.sas-token-expires-at-ms.account.dfs.core.windows.net", EXPIRES_AT,
              "adls.sas-token.account", "sv=sig",
              "adls.sas-token-expires-at-ms.account", EXPIRES_AT),
          credential.config());
    }
  }

  @Test
  void rejectsPrefixesNoFileCanHaveAsCatalogErrors() {
    Map<CloudProvider, Map<String, String>> secrets =
        Map.of(
            CloudProvider.AWS,
            Map.of(
                StorageCredentials.ACCESS_KEY_ID, "key",
                StorageCredentials.SECRET_ACCESS_KEY, "secret"),
            CloudProvider.R2,
            Map.of(
                StorageCredentials.ACCESS_KEY_ID, "key",
                StorageCredentials.SECRET_ACCESS_KEY, "secret"),
            CloudProvider.AZURE,
            Map.of(StorageCredentials.SAS_TOKEN, "sv=sig"),
            CloudProvider.GCP,
            Map.of(StorageCredentials.OAUTH_TOKEN, "ya29.token"));
    Map<CloudProvider, List<String>> malformed =
        Map.of(
            // AWS prefixes need a scheme other than another cloud's, and a bucket under S3's.
            CloudProvider.AWS,
                List.of("s3://", "s3:///t/", "s3:/bucket/t/", "b/t", "gs://bucket/t/"),
            // GCS prefixes need a scheme other than another cloud's, and a bucket under gs.
            CloudProvider.GCP, List.of("gs://", "b/t", "s3://bucket/t/"),
            // Azure prefixes need container@host, with a host that names an account.
            CloudProvider.AZURE,
                List.of(
                    "abfss://acct.dfs.core.windows.net/t/",
                    "abfss://container@/t/",
                    "abfss://@acct.dfs.core.windows.net/t/",
                    "abfss://c@.dfs.core.windows.net/t/",
                    "gs://c@acct.dfs.core.windows.net/t/"),
            // R2 prefixes need bucket@host, with a host that can be an S3 endpoint.
            CloudProvider.R2,
                List.of(
                    "r2://bucket/table/",
                    "r2://bucket@https://acct.r2.cloudflarestorage.com/t/",
                    "r2://bucket@acct r2.cloudflarestorage.com/t/",
                    "s3://bucket@acct.r2.cloudflarestorage.com/t/"));
    malformed.forEach(
        (provider, prefixes) -> {
          for (String prefix : prefixes) {
            // Map credentials for a prefix no table file can have.
            CatalogException error =
                assertThrows(
                    CatalogException.class,
                    () ->
                        IcebergStorageCredential.from(
                            new StorageCredentials(
                                prefix, provider, secrets.get(provider), EXPIRATION)),
                    prefix);
            // The error names the provider of the invalid catalog response.
            assertEquals(
                "the catalog returned " + provider + " credentials for an invalid prefix",
                error.getMessage());
          }
        });
  }

  @Test
  void passesPrefixesInNoCloudsSchemeThroughUnchanged() {
    for (String prefix :
        List.of("file:///tmp/table/", "file:/tmp/table/", "/tmp/table/", "hdfs://namenode/t/")) {
      // Map AWS credentials for a local or HDFS prefix, which has no bucket to check.
      IcebergStorageCredential credential =
          IcebergStorageCredential.from(
              new StorageCredentials(
                  prefix,
                  CloudProvider.AWS,
                  Map.of(
                      StorageCredentials.ACCESS_KEY_ID, "key",
                      StorageCredentials.SECRET_ACCESS_KEY, "secret"),
                  EXPIRATION));
      // The prefix is kept as the catalog returned it.
      assertEquals(prefix, credential.prefix());
    }
  }

  @Test
  void rejectsAnOutOfRangeExpirationAsACatalogError() {
    for (Instant expiration : List.of(Instant.MAX, Instant.MIN)) {
      // Map credentials whose expiration has no epoch-millisecond value.
      CatalogException error =
          assertThrows(
              CatalogException.class,
              () ->
                  IcebergStorageCredential.from(
                      new StorageCredentials(
                          "gs://bucket/table/",
                          CloudProvider.GCP,
                          Map.of(StorageCredentials.OAUTH_TOKEN, "ya29.token"),
                          expiration)));
      // The error identifies the invalid catalog response.
      assertEquals(
          "the catalog returned credentials with an out-of-range expiration", error.getMessage());
    }
  }
}
