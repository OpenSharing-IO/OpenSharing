package io.opensharing.catalog.polaris;

import io.opensharing.catalog.CloudProvider;
import io.opensharing.catalog.StorageCredentials;
import io.opensharing.exception.CatalogException;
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
      Map<String, String> present = new HashMap<>();
      if (config != null) {
        config.forEach(
            (key, value) -> {
              if (key != null && value != null) {
                present.put(key, value);
              }
            });
      }
      config = Map.copyOf(present);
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
    Map<String, String> settings = config == null ? Map.of() : config;
    if (vended == null || vended.isEmpty()) {
      return hasSecrets(settings)
          ? List.of(from(new Vended(tableLocation, settings), settings))
          : List.of();
    }
    return vended.stream().map(entry -> from(entry, settings)).toList();
  }

  /** The credential in {@code entry}, completed with the S3 client settings in {@code config}. */
  static StorageCredentials from(Vended entry, Map<String, String> config) {
    Map<String, String> settings = config == null ? Map.of() : config;
    String prefix = entry.prefix();
    if (prefix == null || prefix.isBlank()) {
      throw new CatalogException("Polaris returned credentials without a storage prefix");
    }
    Map<String, String> properties = entry.config();
    if (properties.containsKey(S3_ACCESS_KEY_ID)) {
      Map<String, String> s3 = new HashMap<>(properties);
      // The endpoint names the store. A credential for another store than the config's keeps its
      // own settings, so it is never paired with that store's region or addressing style. One for
      // the config's store, naming no endpoint or the config's, takes the settings it leaves out
      // from the config, the endpoint together with its addressing style.
      String endpoint = properties.get(S3_ENDPOINT);
      if (isBlank(endpoint) || sameEndpoint(endpoint, settings.get(S3_ENDPOINT))) {
        if (isBlank(endpoint) && !isBlank(settings.get(S3_ENDPOINT))) {
          s3.put(S3_ENDPOINT, settings.get(S3_ENDPOINT));
          s3.remove(S3_PATH_STYLE_ACCESS);
        }
        if (isBlank(s3.get(S3_PATH_STYLE_ACCESS))) {
          putIfSet(s3, S3_PATH_STYLE_ACCESS, settings.get(S3_PATH_STYLE_ACCESS));
        }
        if (isBlank(properties.get(CLIENT_REGION))) {
          putIfSet(s3, CLIENT_REGION, settings.get(CLIENT_REGION));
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
          Boolean.toString(pathStyle(properties.get(S3_PATH_STYLE_ACCESS), prefix)));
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
   * name's, then the bare one. A token keyed by another account is never taken, so credentials
   * that have only such a token are a catalog error.
   */
  private static Optional<String> sasTokenKey(String prefix, Map<String, String> properties) {
    String host = accountHost(prefix);
    int dot = host.indexOf('.');
    for (String account : List.of(host, dot < 0 ? host : host.substring(0, dot))) {
      Optional<String> key = accountKey(ADLS_SAS_TOKEN, account, properties);
      if (key.isPresent()) {
        return key;
      }
    }
    if (properties.containsKey(ADLS_SAS_TOKEN)) {
      return Optional.of(ADLS_SAS_TOKEN);
    }
    if (!keysUnder(ADLS_SAS_TOKEN + ".", properties).isEmpty()) {
      throw new CatalogException(
          "Polaris returned a SAS token for another storage account, none for '" + prefix + "'");
    }
    return Optional.empty();
  }

  /**
   * The property holding the expiry of the SAS token in {@code tokenKey}: the one keyed the same
   * way, else the account host's, else the bare one. Another account's is never taken, so the
   * expiry is then unset.
   */
  private static String sasExpirationKey(
      String tokenKey, String prefix, Map<String, String> properties) {
    String account = tokenKey.substring(ADLS_SAS_TOKEN.length());
    Optional<String> paired =
        account.isEmpty()
            ? Optional.of(ADLS_SAS_TOKEN_EXPIRES_AT_MS).filter(properties::containsKey)
            : accountKey(ADLS_SAS_TOKEN_EXPIRES_AT_MS, account.substring(1), properties);
    return paired
        .or(() -> accountKey(ADLS_SAS_TOKEN_EXPIRES_AT_MS, accountHost(prefix), properties))
        .orElse(ADLS_SAS_TOKEN_EXPIRES_AT_MS);
  }

  /**
   * The property {@code property.account}, its account matched whatever its case: Polaris keys a
   * token by the account as the table's location spells it, and hosts are case-insensitive.
   */
  private static Optional<String> accountKey(
      String property, String account, Map<String, String> properties) {
    String exact = property + "." + account;
    if (properties.containsKey(exact)) {
      return Optional.of(exact);
    }
    return properties.keySet().stream()
        .filter(
            key ->
                key.length() == exact.length()
                    && key.startsWith(property + ".")
                    && key.regionMatches(true, 0, exact, 0, exact.length()))
        .sorted()
        .findFirst();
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
    String host = authority.substring(authority.indexOf('@') + 1);
    // Polaris keys tokens by the host alone.
    int port = host.indexOf(':');
    return port < 0 ? host : host.substring(0, port);
  }

  /** Whether two endpoint URLs name the same store, whatever their case or trailing slashes. */
  private static boolean sameEndpoint(String endpoint, String other) {
    return !isBlank(other)
        && withoutTrailingSlashes(endpoint).equalsIgnoreCase(withoutTrailingSlashes(other));
  }

  private static String withoutTrailingSlashes(String endpoint) {
    String trimmed = endpoint.trim();
    int end = trimmed.length();
    while (end > 0 && trimmed.charAt(end - 1) == '/') {
      end--;
    }
    return trimmed.substring(0, end);
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }

  private static boolean hasSecrets(Map<String, String> config) {
    return config.containsKey(S3_ACCESS_KEY_ID)
        || config.containsKey(GCS_OAUTH2_TOKEN)
        || config.keySet().stream()
            .anyMatch(key -> key.equals(ADLS_SAS_TOKEN) || key.startsWith(ADLS_SAS_TOKEN + "."));
  }

  /**
   * When the credential expires, or null when Polaris didn't say. The server refuses to vend a
   * recipient credentials without an expiry, through the Iceberg REST catalog or as temporary table
   * credentials, which is how a Polaris table's credentials reach recipients.
   */
  private static Instant expiration(Map<String, String> properties, String key, String prefix) {
    String value = properties.get(key);
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return Instant.ofEpochMilli(Long.parseLong(value.trim()));
    } catch (NumberFormatException invalid) {
      throw new CatalogException(
          "Polaris returned credentials for '" + prefix + "' whose " + key + " is not a time",
          invalid);
    }
  }

  /** {@code s3.path-style-access}, which Polaris sends only when it's {@code true}. */
  private static boolean pathStyle(String value, String prefix) {
    if (value == null || value.isBlank()) {
      return false;
    }
    if (value.trim().equalsIgnoreCase("true") || value.trim().equalsIgnoreCase("false")) {
      return Boolean.parseBoolean(value.trim());
    }
    throw new CatalogException(
        "Polaris returned credentials for '"
            + prefix
            + "' whose "
            + S3_PATH_STYLE_ACCESS
            + " is neither true nor false");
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
