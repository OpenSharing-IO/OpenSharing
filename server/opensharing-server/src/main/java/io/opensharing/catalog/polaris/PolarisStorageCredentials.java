package io.opensharing.catalog.polaris;

import io.opensharing.catalog.CloudProvider;
import io.opensharing.catalog.StorageCredentials;
import io.opensharing.exception.CatalogException;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

/**
 * The credentials Polaris vends, under the property names of Iceberg's file IO, as OpenSharing's
 * {@link StorageCredentials}: the reverse of what {@code IcebergStorageCredential} does with them.
 *
 * <p>Polaris puts a credential's secrets and their expiration in its {@code storage-credentials}
 * entry, but the settings that only configure a client, such as the S3 region and the endpoint of
 * an S3-compatible store, in the response's top-level {@code config} alone. A credential takes
 * those from {@code config} when its own entry has none.
 */
final class PolarisStorageCredentials {

  static final String S3_ACCESS_KEY_ID = "s3.access-key-id";
  static final String S3_SECRET_ACCESS_KEY = "s3.secret-access-key";
  static final String S3_SESSION_TOKEN = "s3.session-token";
  static final String S3_SESSION_TOKEN_EXPIRES_AT_MS = "s3.session-token-expires-at-ms";
  static final String S3_ENDPOINT = "s3.endpoint";
  static final String S3_PATH_STYLE_ACCESS = "s3.path-style-access";
  static final String CLIENT_REGION = "client.region";
  static final String ADLS_SAS_TOKEN = "adls.sas-token";
  static final String ADLS_SAS_TOKEN_EXPIRES_AT_MS = "adls.sas-token-expires-at-ms";
  static final String GCS_OAUTH2_TOKEN = "gcs.oauth2.token";
  static final String GCS_OAUTH2_TOKEN_EXPIRES_AT = "gcs.oauth2.token-expires-at";

  /** The S3 client settings Polaris returns in the top-level {@code config} only. */
  private static final List<String> S3_CLIENT_SETTINGS =
      List.of(CLIENT_REGION, S3_ENDPOINT, S3_PATH_STYLE_ACCESS);

  /**
   * The region an S3-compatible store is addressed in when Polaris names none, which every
   * OpenSharing client needs with an endpoint. It is the AWS SDK's own default, which the local
   * catalog's STS mode uses too; a store that checks the region needs the catalog's storage
   * configuration in Polaris to name it.
   */
  private static final String DEFAULT_S3_COMPATIBLE_REGION = "us-east-1";

  private PolarisStorageCredentials() {}

  /**
   * One entry of a Polaris response's {@code storage-credentials}.
   *
   * @param prefix the storage location the credential is for, such as the table's location
   * @param config the credential's properties, which hold live cloud secrets
   */
  record Vended(String prefix, Map<String, String> config) {

    Vended {
      config = config == null ? Map.of() : Map.copyOf(config);
    }

    /** Lists property names only; the values are live cloud secrets and must never be logged. */
    @Override
    public String toString() {
      return "Vended[prefix=" + prefix + ", config=" + new TreeSet<>(config.keySet()) + "]";
    }
  }

  /**
   * The credentials a response vends: one for each {@code storage-credentials} entry, or, from a
   * response without any that has a credential's secrets in its {@code config}, one for the table's
   * location.
   */
  static List<StorageCredentials> from(
      List<Vended> vended, Map<String, String> config, String tableLocation) {
    if (vended.isEmpty()) {
      return hasSecrets(config)
          ? List.of(from(new Vended(tableLocation, config), config))
          : List.of();
    }
    return vended.stream().map(entry -> from(entry, config)).toList();
  }

  /** The credential in {@code entry}, completed with the S3 client settings in {@code config}. */
  static StorageCredentials from(Vended entry, Map<String, String> config) {
    String prefix = entry.prefix();
    if (prefix == null || prefix.isBlank()) {
      throw new CatalogException("Polaris returned credentials without a storage prefix");
    }
    Map<String, String> properties = entry.config();
    if (properties.containsKey(S3_ACCESS_KEY_ID)) {
      Map<String, String> s3 = new HashMap<>(properties);
      for (String setting : S3_CLIENT_SETTINGS) {
        String value = config.get(setting);
        if (value != null && !value.isBlank()) {
          s3.putIfAbsent(setting, value);
        }
      }
      return s3(prefix, s3);
    }
    if (properties.containsKey(GCS_OAUTH2_TOKEN)) {
      return new StorageCredentials(
          prefix,
          CloudProvider.GCP,
          Map.of(StorageCredentials.OAUTH_TOKEN, require(properties, GCS_OAUTH2_TOKEN, prefix)),
          expiration(properties, GCS_OAUTH2_TOKEN_EXPIRES_AT, prefix));
    }
    Optional<String> sasToken = sasTokenKey(prefix, properties);
    if (sasToken.isPresent()) {
      return new StorageCredentials(
          prefix,
          CloudProvider.AZURE,
          Map.of(StorageCredentials.SAS_TOKEN, require(properties, sasToken.get(), prefix)),
          expiration(properties, sasExpirationKey(sasToken.get(), prefix, properties), prefix));
    }
    throw new CatalogException(
        "Polaris returned credentials for '"
            + prefix
            + "' with no S3, ADLS or GCS secret; its properties are "
            + new TreeSet<>(properties.keySet()));
  }

  /**
   * AWS credentials, or those of an S3-compatible store when Polaris names its endpoint.
   * OpenSharing needs the addressing style and region with an endpoint, and Polaris sends the
   * addressing style only when it is path style. Without an endpoint the addressing style is
   * dropped: OpenSharing's credentials carry it only for an S3-compatible store, so AWS S3 is read
   * virtual-hosted.
   */
  private static StorageCredentials s3(String prefix, Map<String, String> properties) {
    Map<String, String> values = new LinkedHashMap<>();
    values.put(StorageCredentials.ACCESS_KEY_ID, require(properties, S3_ACCESS_KEY_ID, prefix));
    values.put(
        StorageCredentials.SECRET_ACCESS_KEY, require(properties, S3_SECRET_ACCESS_KEY, prefix));
    putIfSet(values, StorageCredentials.SESSION_TOKEN, properties.get(S3_SESSION_TOKEN));
    String region = properties.get(CLIENT_REGION);
    String endpoint = properties.get(S3_ENDPOINT);
    if (endpoint != null && !endpoint.isBlank()) {
      values.put(StorageCredentials.ENDPOINT, endpoint);
      values.put(
          StorageCredentials.PATH_STYLE_ACCESS,
          Boolean.toString(Boolean.parseBoolean(properties.get(S3_PATH_STYLE_ACCESS))));
      if (region == null || region.isBlank()) {
        region = DEFAULT_S3_COMPATIBLE_REGION;
      }
    }
    putIfSet(values, StorageCredentials.REGION, region);
    return new StorageCredentials(
        prefix,
        CloudProvider.AWS,
        values,
        expiration(properties, S3_SESSION_TOKEN_EXPIRES_AT_MS, prefix));
  }

  /**
   * The property holding an ADLS credential's SAS token. Polaris keys it by the storage account's
   * host, by its name, and bare, for different clients; the host's key is preferred, then the
   * name's. Another account's token is never taken: a token keyed otherwise is used only when it
   * is the only one.
   */
  private static Optional<String> sasTokenKey(String prefix, Map<String, String> properties) {
    String host = accountHost(prefix);
    String byHost = ADLS_SAS_TOKEN + "." + host;
    if (properties.containsKey(byHost)) {
      return Optional.of(byHost);
    }
    int dot = host.indexOf('.');
    String byName = ADLS_SAS_TOKEN + "." + (dot < 0 ? host : host.substring(0, dot));
    if (properties.containsKey(byName)) {
      return Optional.of(byName);
    }
    List<String> keyed = keysUnder(ADLS_SAS_TOKEN + ".", properties);
    if (keyed.size() > 1) {
      throw new CatalogException(
          "Polaris returned SAS tokens for several storage accounts, none for '" + prefix + "'");
    }
    if (keyed.size() == 1) {
      return Optional.of(keyed.get(0));
    }
    return properties.containsKey(ADLS_SAS_TOKEN) ? Optional.of(ADLS_SAS_TOKEN) : Optional.empty();
  }

  /**
   * The property holding the expiry of the SAS token in {@code tokenKey}: the one keyed the same
   * way, else the account host's, else the only expiry there is.
   */
  private static String sasExpirationKey(
      String tokenKey, String prefix, Map<String, String> properties) {
    String paired = ADLS_SAS_TOKEN_EXPIRES_AT_MS + tokenKey.substring(ADLS_SAS_TOKEN.length());
    if (properties.containsKey(paired)) {
      return paired;
    }
    String byHost = ADLS_SAS_TOKEN_EXPIRES_AT_MS + "." + accountHost(prefix);
    if (properties.containsKey(byHost)) {
      return byHost;
    }
    List<String> keyed = keysUnder(ADLS_SAS_TOKEN_EXPIRES_AT_MS + ".", properties);
    return keyed.size() == 1 ? keyed.get(0) : paired;
  }

  private static List<String> keysUnder(String prefix, Map<String, String> properties) {
    return properties.keySet().stream().filter(key -> key.startsWith(prefix)).toList();
  }

  /** The storage account host of an {@code abfss://container@host/path} prefix. */
  private static String accountHost(String prefix) {
    int separator = prefix.indexOf("://");
    String rest = separator < 0 ? prefix : prefix.substring(separator + 3);
    int slash = rest.indexOf('/');
    String authority = slash < 0 ? rest : rest.substring(0, slash);
    return authority.substring(authority.indexOf('@') + 1);
  }

  private static boolean hasSecrets(Map<String, String> config) {
    return config.containsKey(S3_ACCESS_KEY_ID)
        || config.containsKey(GCS_OAUTH2_TOKEN)
        || config.keySet().stream()
            .anyMatch(key -> key.equals(ADLS_SAS_TOKEN) || key.startsWith(ADLS_SAS_TOKEN + "."));
  }

  /**
   * When the credential expires, or null when Polaris didn't say, which OpenSharing then refuses to
   * vend, as it does a catalog's credentials that never expire.
   */
  private static Instant expiration(Map<String, String> properties, String key, String prefix) {
    String value = properties.get(key);
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return Instant.ofEpochMilli(Long.parseLong(value.trim()));
    } catch (NumberFormatException | DateTimeException invalid) {
      throw new CatalogException(
          "Polaris returned credentials for '" + prefix + "' whose " + key + " is not a time",
          invalid);
    }
  }

  private static String require(Map<String, String> properties, String key, String prefix) {
    String value = properties.get(key);
    if (value == null || value.isBlank()) {
      throw new CatalogException(
          "Polaris returned credentials for '" + prefix + "' without '" + key + "'");
    }
    return value;
  }

  private static void putIfSet(Map<String, String> values, String key, String value) {
    if (value != null && !value.isBlank()) {
      values.put(key, value);
    }
  }
}
