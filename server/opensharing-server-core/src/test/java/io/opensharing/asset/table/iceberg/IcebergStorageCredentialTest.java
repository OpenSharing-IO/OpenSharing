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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class IcebergStorageCredentialTest {

  private static final Instant EXPIRATION = Instant.parse("2026-01-01T00:00:00Z");
  private static final String EXPIRES_AT = Long.toString(EXPIRATION.toEpochMilli());

  @Test
  void legacyConfigAdvertisesRefreshOnlyForExpiringCredentials() {
    // S3 session credentials, with their expiry, advertise the S3 refresher.
    assertEquals(
        "path",
        refreshConfig("s3://bucket/t", "s3.session-token", "s3.session-token-expires-at-ms")
            .get("client.refresh-credentials-endpoint"));
    // Static S3 credentials and an incomplete session cannot use the refresher.
    assertFalse(
        refreshConfig("s3://bucket/t", "s3.access-key-id")
            .containsKey("client.refresh-credentials-endpoint"));
    assertFalse(
        refreshConfig("s3://bucket/t", "s3.session-token")
            .containsKey("client.refresh-credentials-endpoint"));
    // GCS and ADLS use their own endpoint keys when expiration is present.
    assertEquals(
        "path",
        refreshConfig("gs://bucket/t", "gcs.oauth2.token", "gcs.oauth2.token-expires-at")
            .get("gcs.oauth2.refresh-credentials-endpoint"));
    assertEquals(
        "path",
        refreshConfig("abfss://container@acct/t", "adls.sas-token-expires-at-ms.acct")
            .get("adls.refresh-credentials-endpoint"));
    // Without expiry neither provider advertises refresh.
    assertFalse(
        refreshConfig("gs://bucket/t", "gcs.oauth2.token")
            .containsKey("gcs.oauth2.refresh-credentials-endpoint"));
    assertFalse(
        refreshConfig("abfss://container@acct/t", "adls.sas-token.acct")
            .containsKey("adls.refresh-credentials-endpoint"));
  }

  /** The legacy config of one credential at {@code prefix} that sets {@code properties}. */
  private static Map<String, String> refreshConfig(String prefix, String... properties) {
    Map<String, String> config = new LinkedHashMap<>();
    for (String property : properties) {
      config.put(property, "1");
    }
    return IcebergStorageCredential.legacyConfig(
        List.of(new IcebergStorageCredential(prefix, config)), "path");
  }

  @Test
  void legacyConfigHasTheSasTokenOfEveryAzureAccount() {
    // A table in one Azure account with files in a second, most specific credential first.
    List<IcebergStorageCredential> credentials =
        List.of(
            azure("abfss://data@root.dfs.core.windows.net/table/", "root-sas"),
            azure("abfss://data@aux.dfs.core.windows.net/files/", "aux-sas"));

    Map<String, String> config = IcebergStorageCredential.legacyConfig(credentials, "path");

    // A client that reads only config finds a token for each account, by host and by name.
    assertEquals("root-sas", config.get("adls.sas-token.root.dfs.core.windows.net"));
    assertEquals("aux-sas", config.get("adls.sas-token.aux.dfs.core.windows.net"));
    assertEquals("root-sas", config.get("adls.sas-token.root"));
    assertEquals("aux-sas", config.get("adls.sas-token.aux"));
    // It holds every property of both credentials.
    credentials.forEach(
        credential ->
            credential.config().forEach((key, value) -> assertEquals(value, config.get(key))));
  }

  @Test
  void legacyConfigKeepsTheMostSpecificValueOfASharedProperty() {
    // Two S3 credentials set the same properties; the table's own comes first.
    List<IcebergStorageCredential> credentials =
        List.of(s3("s3://bucket/table/", "table-key"), s3("s3://bucket/", "bucket-key"));

    Map<String, String> config = IcebergStorageCredential.legacyConfig(credentials, "path");

    // config has S3's single key pair, the table's own.
    assertEquals("table-key", config.get("s3.access-key-id"));
    credentials
        .get(0)
        .config()
        .forEach((key, value) -> assertEquals(value, config.get(key), key));
  }

  @Test
  void legacyConfigHasTheMostSpecificS3CredentialWhenEveryOtherReplacesIt() {
    // An AWS session credential, and an R2 session credential, which also sets R2's endpoint.
    IcebergStorageCredential aws = s3("s3://bucket/table/", "aws-key");
    IcebergStorageCredential r2 = r2("r2-key", "r2-token");

    // R2's credential sets every property of the AWS one, so config has the AWS one, whole, and
    // none of R2's own properties, such as its endpoint.
    assertEquals(aws.config(), IcebergStorageCredential.legacyConfig(List.of(aws, r2), "path"));
    // With R2's first, the AWS credential sets no endpoint, so config has neither.
    assertEquals(Map.of(), IcebergStorageCredential.legacyConfig(List.of(r2, aws), "path"));
  }

  @Test
  void legacyConfigHasNoS3CredentialThatAnotherDoesNotReplace() {
    // An AWS session credential and R2 static keys: each sets a property the other doesn't.
    IcebergStorageCredential aws = s3("s3://bucket/table/", "aws-key");
    IcebergStorageCredential r2 = r2("r2-key", null);

    // A client applies config under each credential, so R2's endpoint would reach the AWS
    // credential's client, or the session token R2's. Nor does config have part of a credential,
    // such as session keys without their token, so it has neither.
    for (List<IcebergStorageCredential> credentials : List.of(List.of(aws, r2), List.of(r2, aws))) {
      assertEquals(Map.of(), IcebergStorageCredential.legacyConfig(credentials, "path"));
    }
  }

  @Test
  void legacyConfigCountsEveryCredentialWithS3PropertiesWhateverItsPrefix() {
    // AWS session credentials for a local table, and static AWS keys for its files in S3.
    IcebergStorageCredential local = s3("file:///data/table/", "local-key");
    IcebergStorageCredential files =
        IcebergStorageCredential.from(
            new StorageCredentials(
                "s3://bucket/files/",
                CloudProvider.AWS,
                Map.of(
                    StorageCredentials.ACCESS_KEY_ID, "static-key",
                    StorageCredentials.SECRET_ACCESS_KEY, "static-secret"),
                EXPIRATION));

    // The S3 client would otherwise send the static keys with the local session's token.
    assertEquals(Map.of(), IcebergStorageCredential.legacyConfig(List.of(local, files), "path"));
  }

  @Test
  void legacyConfigHasTheS3PropertiesOfASingleS3Credential() {
    // One S3 credential next to an Azure one.
    IcebergStorageCredential aws = s3("s3://bucket/table/", "table-key");
    IcebergStorageCredential adls =
        azure("abfss://data@aux.dfs.core.windows.net/files/", "aux-sas");

    Map<String, String> config = IcebergStorageCredential.legacyConfig(List.of(aws, adls), "path");

    // Both credentials' properties are there: only the S3 client reads the S3 ones.
    aws.config().forEach((key, value) -> assertEquals(value, config.get(key), key));
    adls.config().forEach((key, value) -> assertEquals(value, config.get(key), key));
  }

  private static IcebergStorageCredential azure(String prefix, String sasToken) {
    return IcebergStorageCredential.from(
        new StorageCredentials(
            prefix,
            CloudProvider.AZURE,
            Map.of(StorageCredentials.SAS_TOKEN, sasToken),
            EXPIRATION));
  }

  /** R2 keys for {@code r2://files@acct.r2.cloudflarestorage.com/x/}, a session's if a token. */
  private static IcebergStorageCredential r2(String accessKeyId, String sessionToken) {
    Map<String, String> keys = new LinkedHashMap<>();
    keys.put(StorageCredentials.ACCESS_KEY_ID, accessKeyId);
    keys.put(StorageCredentials.SECRET_ACCESS_KEY, accessKeyId + "-secret");
    if (sessionToken != null) {
      keys.put(StorageCredentials.SESSION_TOKEN, sessionToken);
    }
    return IcebergStorageCredential.from(
        new StorageCredentials(
            "r2://files@acct.r2.cloudflarestorage.com/x/", CloudProvider.R2, keys, EXPIRATION));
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
  void mapsAnS3CompatibleEndpointAndAddressingStyle() {
    IcebergStorageCredential credential =
        IcebergStorageCredential.from(
            new StorageCredentials(
                "s3://bucket/table/",
                CloudProvider.AWS,
                Map.of(
                    StorageCredentials.ACCESS_KEY_ID, "key",
                    StorageCredentials.SECRET_ACCESS_KEY, "secret",
                    StorageCredentials.SESSION_TOKEN, "session",
                    StorageCredentials.REGION, "us-east-1",
                    StorageCredentials.ENDPOINT, "http://minio.example.com:9000",
                    StorageCredentials.PATH_STYLE_ACCESS, "false"),
                EXPIRATION));

    assertEquals("http://minio.example.com:9000", credential.config().get("s3.endpoint"));
    assertEquals("false", credential.config().get("s3.path-style-access"));
    assertEquals("us-east-1", credential.config().get("client.region"));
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
  void keysAWasbSasTokenByTheAccountsDataLakeHostToo() {
    // Iceberg looks a token up by the host of each file's path, and a WASB table's files can be
    // abfss:// paths at the account's Data Lake host.
    IcebergStorageCredential credential =
        IcebergStorageCredential.from(
            new StorageCredentials(
                "wasbs://container@account.blob.core.windows.net/table/",
                CloudProvider.AZURE,
                Map.of(StorageCredentials.SAS_TOKEN, "sv=sig"),
                EXPIRATION));

    assertEquals(
        Map.of(
            "adls.sas-token.account.blob.core.windows.net", "sv=sig",
            "adls.sas-token-expires-at-ms.account.blob.core.windows.net", EXPIRES_AT,
            "adls.sas-token.account.dfs.core.windows.net", "sv=sig",
            "adls.sas-token-expires-at-ms.account.dfs.core.windows.net", EXPIRES_AT,
            "adls.sas-token.account", "sv=sig",
            "adls.sas-token-expires-at-ms.account", EXPIRES_AT),
        credential.config());
  }

  @Test
  void keysAWasbSasTokenByTheDataLakeHostWhateverTheBlobHostsCase() {
    IcebergStorageCredential credential =
        IcebergStorageCredential.from(
            new StorageCredentials(
                "wasbs://container@account.Blob.Core.Windows.Net/table/",
                CloudProvider.AZURE,
                Map.of(StorageCredentials.SAS_TOKEN, "sv=sig"),
                EXPIRATION));

    assertEquals("sv=sig", credential.config().get("adls.sas-token.account.dfs.core.windows.net"));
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
                List.of(
                    "s3://",
                    "s3:///t/",
                    "s3:/bucket/t/",
                    "b/t",
                    "gs://bucket/t/",
                    "wasbs://c@acct.blob.core.windows.net/t/"),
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
