package io.opensharing.catalog.polaris;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.opensharing.catalog.CloudProvider;
import io.opensharing.catalog.StorageCredentials;
import io.opensharing.catalog.polaris.PolarisStorageCredentials.Vended;
import io.opensharing.exception.CatalogException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PolarisStorageCredentialsTest {

  private static final String TABLE = "s3://bucket/sales/campaigns";
  private static final String EXPIRES = "1767225600000";
  private static final Instant EXPIRATION = Instant.ofEpochMilli(Long.parseLong(EXPIRES));

  @Test
  void mapsAwsSessionCredentialsWithTheRegionFromConfig() {
    StorageCredentials minted =
        PolarisStorageCredentials.from(
            new Vended(TABLE, s3Secrets()), Map.of("client.region", "us-west-2"));

    assertEquals(TABLE, minted.prefix());
    assertEquals(CloudProvider.AWS, minted.provider());
    assertEquals(
        Map.of(
            StorageCredentials.ACCESS_KEY_ID, "key-id",
            StorageCredentials.SECRET_ACCESS_KEY, "secret",
            StorageCredentials.SESSION_TOKEN, "session",
            StorageCredentials.REGION, "us-west-2"),
        minted.credentials());
    assertEquals(EXPIRATION, minted.expiration());
    assertNull(minted.endpoint());
  }

  @Test
  void takesAnEndpointAndAddressingStyleFromConfigForAnS3CompatibleStore() {
    StorageCredentials minted =
        PolarisStorageCredentials.from(
            new Vended(TABLE, s3Secrets()),
            Map.of(
                "client.region", "eu-central-1",
                "s3.endpoint", "https://minio.example.com",
                "s3.path-style-access", "true"));

    assertEquals("https://minio.example.com", minted.endpoint());
    assertTrue(minted.pathStyleAccess());
    assertEquals("eu-central-1", minted.credentials().get(StorageCredentials.REGION));
  }

  @Test
  void addressesAnS3CompatibleStoreVirtualHostedInUsEast1UnlessPolarisSaysOtherwise() {
    StorageCredentials minted =
        PolarisStorageCredentials.from(
            new Vended(TABLE, s3Secrets()), Map.of("s3.endpoint", "https://minio.example.com"));

    assertFalse(minted.pathStyleAccess());
    assertEquals("us-east-1", minted.credentials().get(StorageCredentials.REGION));
  }

  @Test
  void prefersTheCredentialsOwnSettingsToConfigs() {
    Map<String, String> secrets = new HashMap<>(s3Secrets());
    secrets.put("client.region", "eu-west-1");

    StorageCredentials minted =
        PolarisStorageCredentials.from(
            new Vended(TABLE, secrets), Map.of("client.region", "us-west-2"));

    assertEquals("eu-west-1", minted.credentials().get(StorageCredentials.REGION));
  }

  @Test
  void mapsAnAdlsSasTokenByTheStorageAccountsHost() {
    String prefix = "abfss://container@account.dfs.core.windows.net/sales/campaigns";

    StorageCredentials minted =
        PolarisStorageCredentials.from(
            new Vended(
                prefix,
                Map.of(
                    "adls.sas-token.account.dfs.core.windows.net", "sas-by-host",
                    "adls.sas-token.account", "sas-by-name",
                    "adls.sas-token", "sas-bare",
                    "adls.account-name", "account",
                    "adls.sas-token-expires-at-ms.account.dfs.core.windows.net", EXPIRES)),
            Map.of());

    assertEquals(CloudProvider.AZURE, minted.provider());
    assertEquals(Map.of(StorageCredentials.SAS_TOKEN, "sas-by-host"), minted.credentials());
    assertEquals(EXPIRATION, minted.expiration());
  }

  @Test
  void mapsAnAdlsSasTokenByTheStorageAccountsNameWithTheExpiryKeyedTheSameWay() {
    String prefix = "abfss://container@account.dfs.core.windows.net/sales/campaigns";

    StorageCredentials minted =
        PolarisStorageCredentials.from(
            new Vended(
                prefix,
                Map.of(
                    "adls.sas-token.account", "sas-by-name",
                    "adls.sas-token-expires-at-ms.account", EXPIRES,
                    "adls.sas-token-expires-at-ms.another", "1")),
            Map.of());

    assertEquals(Map.of(StorageCredentials.SAS_TOKEN, "sas-by-name"), minted.credentials());
    assertEquals(EXPIRATION, minted.expiration());
  }

  @Test
  void refusesToGuessWhichOfSeveralAccountsSasTokensIsTheLocations() {
    String prefix = "abfss://container@account.dfs.core.windows.net/sales/campaigns";
    Vended entry =
        new Vended(
            prefix,
            Map.of(
                "adls.sas-token.another.dfs.core.windows.net", "sas-of-another",
                "adls.sas-token.third.dfs.core.windows.net", "sas-of-third"));

    CatalogException refused =
        assertThrows(CatalogException.class, () -> PolarisStorageCredentials.from(entry, Map.of()));
    assertEquals(
        "Polaris returned SAS tokens for several storage accounts, none for '" + prefix + "'",
        refused.getMessage());
  }

  @Test
  void mapsAGcsOAuthToken() {
    StorageCredentials minted =
        PolarisStorageCredentials.from(
            new Vended(
                "gs://bucket/sales/campaigns",
                Map.of(
                    "gcs.oauth2.token", "gcs-oauth-token", "gcs.oauth2.token-expires-at", EXPIRES)),
            Map.of());

    assertEquals(CloudProvider.GCP, minted.provider());
    assertEquals(Map.of(StorageCredentials.OAUTH_TOKEN, "gcs-oauth-token"), minted.credentials());
    assertEquals(EXPIRATION, minted.expiration());
  }

  @Test
  void leavesTheExpirationUnsetWhenPolarisGivesNone() {
    Map<String, String> secrets = new HashMap<>(s3Secrets());
    secrets.remove("s3.session-token-expires-at-ms");

    assertNull(PolarisStorageCredentials.from(new Vended(TABLE, secrets), Map.of()).expiration());
  }

  @Test
  void refusesAnExpirationThatIsNotATime() {
    Map<String, String> secrets = new HashMap<>(s3Secrets());
    secrets.put("s3.session-token-expires-at-ms", "tomorrow");

    assertThrows(
        CatalogException.class,
        () -> PolarisStorageCredentials.from(new Vended(TABLE, secrets), Map.of()));
  }

  @Test
  void namesThePropertiesButNotTheValuesOfCredentialsOfAnUnknownStorage() {
    CatalogException unknown =
        assertThrows(
            CatalogException.class,
            () ->
                PolarisStorageCredentials.from(
                    new Vended(TABLE, Map.of("oss.access-key", "live-secret")), Map.of()));

    assertEquals(
        "Polaris returned credentials for '"
            + TABLE
            + "' with no S3, ADLS or GCS secret; its properties are [oss.access-key]",
        unknown.getMessage());
  }

  @Test
  void refusesCredentialsWithoutAPrefix() {
    assertThrows(
        CatalogException.class,
        () -> PolarisStorageCredentials.from(new Vended(" ", s3Secrets()), Map.of()));
  }

  @Test
  void mapsEveryEntryOfStorageCredentialsWithTheClientSettingsOfTheConfig() {
    // The config's own copy of a credential must not reach the entries, which keep their own.
    Map<String, String> config =
        Map.of(
            "client.region", "us-west-2",
            "s3.access-key-id", "config-key-id",
            "s3.secret-access-key", "config-secret");
    List<StorageCredentials> minted =
        PolarisStorageCredentials.from(
            List.of(new Vended(TABLE, s3Secrets()), new Vended("s3://other/data", s3Secrets())),
            config,
            TABLE);

    assertEquals(
        List.of(TABLE, "s3://other/data"),
        minted.stream().map(StorageCredentials::prefix).toList());
    for (StorageCredentials credentials : minted) {
      assertEquals("key-id", credentials.credentials().get(StorageCredentials.ACCESS_KEY_ID));
      assertEquals("secret", credentials.credentials().get(StorageCredentials.SECRET_ACCESS_KEY));
      assertEquals("us-west-2", credentials.credentials().get(StorageCredentials.REGION));
    }
  }

  @Test
  void readsCredentialsForTheTableFromConfigWithoutStorageCredentials() {
    List<StorageCredentials> minted = PolarisStorageCredentials.from(List.of(), s3Secrets(), TABLE);

    assertEquals(1, minted.size());
    assertEquals(TABLE, minted.get(0).prefix());
    assertEquals("key-id", minted.get(0).credentials().get(StorageCredentials.ACCESS_KEY_ID));
  }

  @Test
  void vendsNothingWhenPolarisSendsNoSecrets() {
    assertEquals(
        List.of(), PolarisStorageCredentials.from(List.of(), Map.of("client.region", "x"), TABLE));
  }

  @Test
  void printsAVendedCredentialWithoutItsSecrets() {
    assertEquals(
        "Vended[prefix="
            + TABLE
            + ", config=[s3.access-key-id, s3.secret-access-key, s3.session-token,"
            + " s3.session-token-expires-at-ms]]",
        new Vended(TABLE, s3Secrets()).toString());
  }

  private static Map<String, String> s3Secrets() {
    return Map.of(
        "s3.access-key-id", "key-id",
        "s3.secret-access-key", "secret",
        "s3.session-token", "session",
        "s3.session-token-expires-at-ms", EXPIRES);
  }
}
