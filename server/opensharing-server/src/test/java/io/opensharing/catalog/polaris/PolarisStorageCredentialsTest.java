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
  void takesTheClientSettingsFromOnePlace() {
    // A credential that names its own endpoint keeps it, with neither the config's region nor its
    // addressing style, which may be another store's.
    Map<String, String> secrets = new HashMap<>(s3Secrets());
    secrets.put("s3.endpoint", "https://own.example.com");
    Map<String, String> config =
        Map.of(
            "s3.endpoint", "https://other.example.com",
            "s3.path-style-access", "true",
            "client.region", "us-west-2");

    StorageCredentials minted = PolarisStorageCredentials.from(new Vended(TABLE, secrets), config);

    assertEquals("https://own.example.com", minted.credentials().get(StorageCredentials.ENDPOINT));
    assertEquals("us-east-1", minted.credentials().get(StorageCredentials.REGION));
    assertFalse(minted.pathStyleAccess());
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
  void takesTheConfigsStoreForCredentialsThatNameNoEndpoint() {
    // The endpoint names the store, and the credential's own region is a region in it.
    Map<String, String> secrets = new HashMap<>(s3Secrets());
    secrets.put("client.region", "eu-west-1");
    secrets.put("s3.path-style-access", "false");
    Map<String, String> config =
        Map.of(
            "s3.endpoint", "https://minio.example.com",
            "s3.path-style-access", "true",
            "client.region", "us-west-2");

    StorageCredentials minted = PolarisStorageCredentials.from(new Vended(TABLE, secrets), config);

    assertEquals(
        "https://minio.example.com", minted.credentials().get(StorageCredentials.ENDPOINT));
    assertTrue(minted.pathStyleAccess());
    assertEquals("eu-west-1", minted.credentials().get(StorageCredentials.REGION));
  }

  @Test
  void takesTheConfigsSettingsForCredentialsThatNameTheConfigsEndpoint() {
    Map<String, String> secrets = new HashMap<>(s3Secrets());
    secrets.put("s3.endpoint", "HTTP://minio:9000/");
    Map<String, String> config =
        Map.of(
            "s3.endpoint", "http://minio:9000",
            "s3.path-style-access", "true",
            "client.region", "us-west-2");

    StorageCredentials minted = PolarisStorageCredentials.from(new Vended(TABLE, secrets), config);

    assertEquals("HTTP://minio:9000/", minted.credentials().get(StorageCredentials.ENDPOINT));
    assertTrue(minted.pathStyleAccess());
    assertEquals("us-west-2", minted.credentials().get(StorageCredentials.REGION));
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
  void refusesAnotherStorageAccountsSasToken() {
    String prefix = "abfss://container@account.dfs.core.windows.net/sales/campaigns";
    for (Map<String, String> config :
        List.of(
            Map.of("adls.sas-token.another.dfs.core.windows.net", "sas-of-another"),
            Map.of(
                "adls.sas-token.another.dfs.core.windows.net", "sas-of-another",
                "adls.sas-token.third", "sas-of-third"))) {
      Vended entry = new Vended(prefix, config);

      CatalogException refused =
          assertThrows(
              CatalogException.class, () -> PolarisStorageCredentials.from(entry, Map.of()));
      assertEquals(
          "Polaris returned a SAS token for another storage account, none for '" + prefix + "'",
          refused.getMessage());
    }
  }

  @Test
  void leavesTheExpiryUnsetRatherThanTakeAnotherStorageAccounts() {
    String prefix = "abfss://container@account.dfs.core.windows.net/sales/campaigns";

    StorageCredentials minted =
        PolarisStorageCredentials.from(
            new Vended(
                prefix,
                Map.of(
                    "adls.sas-token.account.dfs.core.windows.net",
                    "sas-by-host",
                    "adls.sas-token-expires-at-ms.another.dfs.core.windows.net",
                    EXPIRES)),
            Map.of());

    assertEquals(Map.of(StorageCredentials.SAS_TOKEN, "sas-by-host"), minted.credentials());
    assertNull(minted.expiration());
  }

  @Test
  void prefersTheBareSasTokenToAnotherStorageAccounts() {
    String prefix = "abfss://container@account.dfs.core.windows.net/sales/campaigns";

    StorageCredentials minted =
        PolarisStorageCredentials.from(
            new Vended(
                prefix,
                Map.of(
                    "adls.sas-token", "sas-bare",
                    "adls.sas-token-expires-at-ms", EXPIRES,
                    "adls.sas-token.another.dfs.core.windows.net", "sas-of-another")),
            Map.of());

    assertEquals(Map.of(StorageCredentials.SAS_TOKEN, "sas-bare"), minted.credentials());
    assertEquals(EXPIRATION, minted.expiration());
  }

  @Test
  void takesTheAccountHostsExpiryForATokenKeyedByTheAccountsName() {
    String prefix = "abfss://container@account.dfs.core.windows.net/sales/campaigns";

    StorageCredentials minted =
        PolarisStorageCredentials.from(
            new Vended(
                prefix,
                Map.of(
                    "adls.sas-token.account",
                    "sas-by-name",
                    "adls.sas-token-expires-at-ms.account.dfs.core.windows.net",
                    EXPIRES)),
            Map.of());

    assertEquals(EXPIRATION, minted.expiration());
  }

  @Test
  void matchesTheStorageAccountsHostWhateverItsCaseOrPort() {
    // Polaris keys a token by the host as the location spells it.
    for (String[] spelling :
        List.of(
            new String[] {"Account.DFS.core.windows.net:443", "account.dfs.core.windows.net"},
            new String[] {"MyAcct.dfs.core.windows.net", "MyAcct.dfs.core.windows.net"},
            new String[] {"myacct.dfs.core.windows.net", "MyAcct.dfs.core.windows.net"})) {
      String prefix = "abfss://container@" + spelling[0] + "/sales/campaigns";

      StorageCredentials minted =
          PolarisStorageCredentials.from(
              new Vended(
                  prefix,
                  Map.of(
                      "adls.sas-token." + spelling[1],
                      "sas",
                      "adls.sas-token-expires-at-ms." + spelling[1],
                      EXPIRES)),
              Map.of());

      assertEquals(Map.of(StorageCredentials.SAS_TOKEN, "sas"), minted.credentials(), prefix);
      assertEquals(EXPIRATION, minted.expiration(), prefix);
    }
  }

  @Test
  void matchesTheStorageAccountsNameAndItsHostsExpiryWhateverTheirCase() {
    String prefix = "abfss://container@myacct.dfs.core.windows.net/sales/campaigns";

    StorageCredentials minted =
        PolarisStorageCredentials.from(
            new Vended(
                prefix,
                Map.of(
                    "adls.sas-token.MyAcct",
                    "sas-by-name",
                    "adls.sas-token-expires-at-ms.MyAcct.dfs.core.windows.net",
                    EXPIRES)),
            Map.of());

    assertEquals(Map.of(StorageCredentials.SAS_TOKEN, "sas-by-name"), minted.credentials());
    assertEquals(EXPIRATION, minted.expiration());
  }

  @Test
  void takesTheBareExpiryForATokenKeyedByTheAccount() {
    String prefix = "abfss://container@account.dfs.core.windows.net/sales/campaigns";

    StorageCredentials minted =
        PolarisStorageCredentials.from(
            new Vended(
                prefix,
                Map.of(
                    "adls.sas-token.account.dfs.core.windows.net",
                    "sas-by-host",
                    "adls.sas-token-expires-at-ms",
                    EXPIRES)),
            Map.of());

    assertEquals(EXPIRATION, minted.expiration());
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
  void refusesAGcsCredentialWithABlankTokenOrAnExpiryThatIsNotATime() {
    String prefix = "gs://bucket/sales/campaigns";
    Vended blank =
        new Vended(prefix, Map.of("gcs.oauth2.token", " ", "gcs.oauth2.token-expires-at", EXPIRES));
    Vended notATime =
        new Vended(
            prefix,
            Map.of(
                "gcs.oauth2.token", "gcs-oauth-token",
                "gcs.oauth2.token-expires-at", "2026-01-01T00:00:00Z"));

    assertEquals(
        "Polaris returned credentials for '" + prefix + "' without 'gcs.oauth2.token'",
        assertThrows(CatalogException.class, () -> PolarisStorageCredentials.from(blank, Map.of()))
            .getMessage());
    assertEquals(
        "Polaris returned credentials for '"
            + prefix
            + "' whose gcs.oauth2.token-expires-at is not a time",
        assertThrows(
                CatalogException.class, () -> PolarisStorageCredentials.from(notATime, Map.of()))
            .getMessage());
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

    CatalogException refused =
        assertThrows(
            CatalogException.class,
            () -> PolarisStorageCredentials.from(new Vended(TABLE, secrets), Map.of()));
    assertEquals(
        "Polaris returned credentials for '"
            + TABLE
            + "' whose s3.session-token-expires-at-ms is not a time",
        refused.getMessage());
  }

  @Test
  void refusesAnS3SecretWithoutItsSecretKeyNamingTheKeyButNotTheId() {
    Vended entry = new Vended(TABLE, Map.of("s3.access-key-id", "key-id"));

    CatalogException refused =
        assertThrows(CatalogException.class, () -> PolarisStorageCredentials.from(entry, Map.of()));
    assertEquals(
        "Polaris returned credentials for '" + TABLE + "' without 's3.secret-access-key'",
        refused.getMessage());
  }

  @Test
  void refusesAnAddressingStyleThatIsNeitherTrueNorFalse() {
    Map<String, String> config =
        Map.of("s3.endpoint", "https://minio.example.com", "s3.path-style-access", "yes");

    CatalogException refused =
        assertThrows(
            CatalogException.class,
            () -> PolarisStorageCredentials.from(new Vended(TABLE, s3Secrets()), config));
    assertEquals(
        "Polaris returned credentials for '"
            + TABLE
            + "' whose s3.path-style-access is neither true nor false",
        refused.getMessage());
  }

  @Test
  void takesAClientSettingFromConfigWhenTheCredentialsOwnIsBlank() {
    Map<String, String> secrets = new HashMap<>(s3Secrets());
    secrets.put("client.region", " ");

    StorageCredentials minted =
        PolarisStorageCredentials.from(
            new Vended(TABLE, secrets), Map.of("client.region", "us-west-2"));

    assertEquals("us-west-2", minted.credentials().get(StorageCredentials.REGION));
  }

  @Test
  void addressesAwsS3VirtualHostedWhateverPolarisSaysOfThePathStyle() {
    // Without an endpoint the credentials are AWS's, which carry no addressing style.
    StorageCredentials minted =
        PolarisStorageCredentials.from(
            new Vended(TABLE, s3Secrets()), Map.of("s3.path-style-access", "true"));

    assertNull(minted.credentials().get(StorageCredentials.PATH_STYLE_ACCESS));
    assertNull(minted.credentials().get(StorageCredentials.ENDPOINT));
  }

  @Test
  void ignoresTheConfigsSecretsWhenStorageCredentialsNameOtherLocations() {
    List<StorageCredentials> minted =
        PolarisStorageCredentials.from(
            List.of(new Vended("s3://other/data", s3Secrets())), s3Secrets(), TABLE);

    assertEquals(
        List.of("s3://other/data"), minted.stream().map(StorageCredentials::prefix).toList());
  }

  @Test
  void mapsACredentialWithoutAConfigOrWithNullProperties() {
    Map<String, String> secrets = new HashMap<>(s3Secrets());
    secrets.put("client.region", null);

    StorageCredentials minted = PolarisStorageCredentials.from(new Vended(TABLE, secrets), null);

    assertEquals("key-id", minted.credentials().get(StorageCredentials.ACCESS_KEY_ID));
    assertNull(minted.credentials().get(StorageCredentials.REGION));
  }

  @Test
  void vendsNothingFromAResponseWithoutCredentialsOrConfig() {
    assertEquals(List.of(), PolarisStorageCredentials.from(null, null, TABLE));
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
    CatalogException refused =
        assertThrows(
            CatalogException.class,
            () -> PolarisStorageCredentials.from(new Vended(" ", s3Secrets()), Map.of()));
    assertEquals("Polaris returned credentials without a storage prefix", refused.getMessage());
  }

  @Test
  void mapsEveryEntryOfStorageCredentialsWithTheClientSettingsOfTheConfig() {
    // Only the client settings of the config reach the entries: not its own copy of a secret,
    // even one an entry lacks, which could belong to another location.
    Map<String, String> config =
        Map.of(
            "client.region", "us-west-2",
            "s3.access-key-id", "config-key-id",
            "s3.secret-access-key", "config-secret",
            "s3.session-token", "config-session",
            "s3.session-token-expires-at-ms", EXPIRES);
    Map<String, String> secrets = new HashMap<>(s3Secrets());
    secrets.remove("s3.session-token");
    secrets.remove("s3.session-token-expires-at-ms");
    List<StorageCredentials> minted =
        PolarisStorageCredentials.from(
            List.of(new Vended(TABLE, secrets), new Vended("s3://other/data", secrets)),
            config,
            TABLE);

    assertEquals(
        List.of(TABLE, "s3://other/data"),
        minted.stream().map(StorageCredentials::prefix).toList());
    for (StorageCredentials credentials : minted) {
      assertEquals("key-id", credentials.credentials().get(StorageCredentials.ACCESS_KEY_ID));
      assertEquals("secret", credentials.credentials().get(StorageCredentials.SECRET_ACCESS_KEY));
      assertEquals("us-west-2", credentials.credentials().get(StorageCredentials.REGION));
      assertNull(credentials.credentials().get(StorageCredentials.SESSION_TOKEN));
      assertNull(credentials.expiration());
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
  void readsAdlsAndGcsCredentialsForTheTableFromConfigWithoutStorageCredentials() {
    String adls = "abfss://container@account.dfs.core.windows.net/sales/campaigns";
    String gcs = "gs://bucket/sales/campaigns";

    List<StorageCredentials> fromAdls =
        PolarisStorageCredentials.from(
            List.of(),
            Map.of(
                "adls.sas-token.account.dfs.core.windows.net",
                "sas",
                "adls.sas-token-expires-at-ms.account.dfs.core.windows.net",
                EXPIRES),
            adls);
    List<StorageCredentials> fromGcs =
        PolarisStorageCredentials.from(
            List.of(),
            Map.of("gcs.oauth2.token", "gcs-oauth-token", "gcs.oauth2.token-expires-at", EXPIRES),
            gcs);

    assertEquals(1, fromAdls.size());
    assertEquals(CloudProvider.AZURE, fromAdls.get(0).provider());
    assertEquals(EXPIRATION, fromAdls.get(0).expiration());
    assertEquals(1, fromGcs.size());
    assertEquals(CloudProvider.GCP, fromGcs.get(0).provider());
    assertEquals(EXPIRATION, fromGcs.get(0).expiration());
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
