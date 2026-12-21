package io.opensharing.asset.table.iceberg;

import io.opensharing.asset.table.StorageLocations;
import io.opensharing.catalog.StorageCredentials;
import io.opensharing.exception.CatalogException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Catalog credentials for one storage prefix as an Iceberg REST {@code storage-credentials} entry,
 * under the property names Iceberg's file IO reads them by, so an Iceberg client reads the table's
 * files with no other setup:
 *
 * <pre>{@code
 * {"prefix": "<storage location>",
 *  "config": {"s3.access-key-id": "<key id>", "s3.secret-access-key": "<secret>", ...}}
 * }</pre>
 *
 * <p>Each set carries when it expires, so a client can refresh it before a long scan fails.
 */
public record IcebergStorageCredential(String prefix, Map<String, String> config) {

  static final String S3_ACCESS_KEY_ID = "s3.access-key-id";
  static final String S3_SECRET_ACCESS_KEY = "s3.secret-access-key";
  static final String S3_SESSION_TOKEN = "s3.session-token";
  static final String S3_SESSION_TOKEN_EXPIRES_AT_MS = "s3.session-token-expires-at-ms";
  static final String S3_ENDPOINT = "s3.endpoint";
  static final String S3_PATH_STYLE_ACCESS = "s3.path-style-access";
  static final String CLIENT_REGION = "client.region";
  static final String ADLS_SAS_TOKEN = "adls.sas-token.";
  static final String ADLS_SAS_TOKEN_EXPIRES_AT_MS = "adls.sas-token-expires-at-ms.";
  static final String GCS_OAUTH2_TOKEN = "gcs.oauth2.token";
  static final String GCS_OAUTH2_TOKEN_EXPIRES_AT = "gcs.oauth2.token-expires-at";
  static final String S3_REFRESH_ENDPOINT = "client.refresh-credentials-endpoint";
  static final String GCS_REFRESH_ENDPOINT = "gcs.oauth2.refresh-credentials-endpoint";
  static final String ADLS_REFRESH_ENDPOINT = "adls.refresh-credentials-endpoint";

  private static final Pattern STORAGE_NAME =
      Pattern.compile("[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*");

  private static final Pattern SCHEME = Pattern.compile("([A-Za-z][A-Za-z0-9+.-]*):");

  /** The Azure schemes Iceberg's ADLS file IO reads, wasb through the Data Lake APIs too. */
  private static final Set<String> ADLS_SCHEMES =
      Stream.of(StorageLocations.AZURE_SCHEMES, StorageLocations.WASB_SCHEMES)
          .flatMap(Set::stream)
          .collect(Collectors.toUnmodifiableSet());

  private static final Set<String> CLOUD_SCHEMES =
      Stream.of(
              StorageLocations.S3_SCHEMES,
              ADLS_SCHEMES,
              StorageLocations.GCS_SCHEMES,
              StorageLocations.R2_SCHEMES)
          .flatMap(Set::stream)
          .collect(Collectors.toUnmodifiableSet());

  public IcebergStorageCredential {
    config = config == null ? Map.of() : Map.copyOf(config);
  }

  /** {@code minted}'s credentials under Iceberg's names and file IO path scheme. */
  public static IcebergStorageCredential from(StorageCredentials minted) {
    if (minted.expiration() == null) {
      throw new CatalogException("the catalog returned credentials without an expiration");
    }
    if (minted.provider() == null) {
      throw new CatalogException("the catalog returned credentials without a cloud provider");
    }
    if (minted.prefix() == null || minted.prefix().isBlank()) {
      throw new CatalogException("the catalog returned credentials without a storage prefix");
    }
    String expiresAt;
    try {
      expiresAt = Long.toString(minted.expiration().toEpochMilli());
    } catch (ArithmeticException outOfRange) {
      throw new CatalogException(
          "the catalog returned credentials with an out-of-range expiration", outOfRange);
    }
    Map<String, String> config = new LinkedHashMap<>();
    String prefix = switch (minted.provider()) {
      case AWS -> {
        requireBucket(minted, StorageLocations.S3_SCHEMES);
        s3(config, minted, expiresAt);
        yield minted.prefix();
      }
      case R2 -> {
        if (!StorageLocations.R2_SCHEMES.contains(scheme(minted))) {
          throw invalidPrefix(minted, null);
        }
        StorageLocations.R2Object object;
        try {
          object = StorageLocations.r2Object(minted.prefix());
        } catch (IllegalStateException invalid) {
          throw invalidPrefix(minted, invalid);
        }
        requireName(object.bucket(), minted);
        requireName(object.host(), minted);
        s3(config, minted, expiresAt);
        config.put(S3_ENDPOINT, "https://" + object.host());
        config.put(S3_PATH_STYLE_ACCESS, "true");
        config.put(CLIENT_REGION, "auto");
        yield "s3://" + object.bucket() + "/" + object.key();
      }
      case AZURE -> {
        String sasToken = minted.require(StorageCredentials.SAS_TOKEN);
        // Iceberg releases differ on whether the token is keyed by the account's host or by its
        // name, so both are set.
        for (String account : azureAccounts(minted)) {
          config.put(ADLS_SAS_TOKEN + account, sasToken);
          config.put(ADLS_SAS_TOKEN_EXPIRES_AT_MS + account, expiresAt);
        }
        yield minted.prefix();
      }
      case GCP -> {
        requireBucket(minted, StorageLocations.GCS_SCHEMES);
        config.put(GCS_OAUTH2_TOKEN, minted.require(StorageCredentials.OAUTH_TOKEN));
        config.put(GCS_OAUTH2_TOKEN_EXPIRES_AT, expiresAt);
        yield minted.prefix();
      }
    };
    return new IcebergStorageCredential(prefix, config);
  }

  /** The property naming the refresh endpoint of this credential's file IO, or null if none. */
  private String refreshEndpointProperty() {
    if (config.containsKey(S3_SESSION_TOKEN)
        && config.containsKey(S3_SESSION_TOKEN_EXPIRES_AT_MS)) {
      return S3_REFRESH_ENDPOINT;
    } else if (config.containsKey(GCS_OAUTH2_TOKEN)
        && config.containsKey(GCS_OAUTH2_TOKEN_EXPIRES_AT)) {
      return GCS_REFRESH_ENDPOINT;
    } else if (config.keySet().stream()
        .anyMatch(key -> key.startsWith(ADLS_SAS_TOKEN_EXPIRES_AT_MS))) {
      return ADLS_REFRESH_ENDPOINT;
    }
    return null;
  }

  /**
   * Legacy loadTable config, for clients that read only it: the properties of {@code credentials},
   * most specific first, and the refresh endpoints Iceberg's file IO can use with them.
   *
   * <p>Clients that read {@code storage-credentials} also apply config under each credential, whose
   * own properties replace config's, so a property one S3 credential sets and another doesn't, such
   * as an R2 endpoint or a session token, would reach the other's client. Config therefore has the
   * S3 properties of only the most specific credential with S3 properties, whatever its prefix, and
   * only when every other one sets each of them too, so a client that reads only config gets one
   * whole credential or none. Likewise for GCS. Properties keyed by storage account, such as
   * Azure's {@code adls.sas-token.<account>}, are kept for every account, so a client that reads
   * only config also reads the table's files in other accounts.
   *
   * <p>Clients that read {@code storage-credentials} also apply config to each of them, and a
   * refresher replaces the credentials of its storage with those {@code loadCredentials} returns.
   * Iceberg's S3 and GCS refreshers accept exactly one credential of their storage, and its ADLS
   * refresher exactly one credential whose prefix contains the storage account's host, so each
   * endpoint is advertised only when {@code credentials} meet that and the credentials can expire.
   * Otherwise the client keeps the credentials it was given.
   */
  public static Map<String, String> legacyConfig(
      List<IcebergStorageCredential> credentials, String endpoint) {
    List<IcebergStorageCredential> withS3 = withProperties(credentials, "s3.");
    List<IcebergStorageCredential> withGcs = withProperties(credentials, "gcs.");
    Map<String, String> result = new LinkedHashMap<>();
    for (IcebergStorageCredential credential : credentials) {
      List<IcebergStorageCredential> sameStorage =
          withS3.contains(credential)
              ? withS3
              : withGcs.contains(credential) ? withGcs : List.of(credential);
      // Only the storage's most specific credential, whole, when the others replace all of it.
      Set<String> properties = credential.config().keySet();
      boolean replacedByEveryOther =
          sameStorage.stream().allMatch(other -> other.config().keySet().containsAll(properties));
      if (credential.equals(sameStorage.get(0)) && replacedByEveryOther) {
        credential.config().forEach(result::putIfAbsent);
      }
    }
    List<IcebergStorageCredential> s3 = inScheme(credentials, "s3");
    if (s3.size() == 1 && S3_REFRESH_ENDPOINT.equals(s3.get(0).refreshEndpointProperty())) {
      result.put(S3_REFRESH_ENDPOINT, endpoint);
    }
    List<IcebergStorageCredential> gcs = inScheme(credentials, "gs");
    if (gcs.size() == 1 && GCS_REFRESH_ENDPOINT.equals(gcs.get(0).refreshEndpointProperty())) {
      result.put(GCS_REFRESH_ENDPOINT, endpoint);
    }
    List<IcebergStorageCredential> adls =
        credentials.stream()
            .filter(credential -> ADLS_SCHEMES.contains(scheme(credential)))
            .toList();
    // Once advertised, Iceberg's refresher looks up every Azure token by its path's host, and a
    // WASB table's files can be abfss paths at a Data Lake host that no WASB prefix contains, so a
    // table with a WASB credential keeps the tokens it was given.
    boolean adlsRefreshable =
        adls.stream()
            .allMatch(
                c ->
                    !StorageLocations.WASB_SCHEMES.contains(scheme(c))
                        && ADLS_REFRESH_ENDPOINT.equals(c.refreshEndpointProperty()));
    // Iceberg's ADLS refresher picks an account's credential as the one, of any storage, whose
    // prefix contains the account's host, such as root.dfs.core.windows.net, so each host must be
    // in exactly one prefix.
    boolean oneCredentialPerHost =
        adls.stream()
            .map(IcebergStorageCredential::azureHost)
            .allMatch(
                host ->
                    credentials.stream().filter(c -> c.prefix().contains(host)).count() == 1);
    if (!adls.isEmpty() && adlsRefreshable && oneCredentialPerHost) {
      result.put(ADLS_REFRESH_ENDPOINT, endpoint);
    }
    return Map.copyOf(result);
  }

  /** The credentials with a property whose name starts with {@code start}, such as {@code s3.}. */
  private static List<IcebergStorageCredential> withProperties(
      List<IcebergStorageCredential> credentials, String start) {
    return credentials.stream()
        .filter(
            credential ->
                credential.config().keySet().stream().anyMatch(key -> key.startsWith(start)))
        .toList();
  }

  /** The credentials whose prefix starts with {@code scheme}, as Iceberg's refreshers pick them. */
  private static List<IcebergStorageCredential> inScheme(
      List<IcebergStorageCredential> credentials, String scheme) {
    return credentials.stream()
        .filter(credential -> credential.prefix().startsWith(scheme))
        .toList();
  }

  /** The lowercase scheme of the credential's prefix. */
  private static String scheme(IcebergStorageCredential credential) {
    return StorageLocations.scheme(credential.prefix());
  }

  /**
   * The storage account host of an Azure credential's prefix, as Iceberg's {@code ADLSLocation}
   * reads it.
   */
  private String azureHost() {
    String rest = prefix.substring(prefix.indexOf("://") + 3);
    int slash = rest.indexOf('/');
    String authority = slash < 0 ? rest : rest.substring(0, slash);
    return authority.substring(authority.indexOf('@') + 1);
  }

  private static void s3(Map<String, String> config, StorageCredentials minted, String expiresAt) {
    config.put(S3_ACCESS_KEY_ID, minted.require(StorageCredentials.ACCESS_KEY_ID));
    config.put(S3_SECRET_ACCESS_KEY, minted.require(StorageCredentials.SECRET_ACCESS_KEY));
    String sessionToken = minted.credentials().get(StorageCredentials.SESSION_TOKEN);
    if (sessionToken != null && !sessionToken.isBlank()) {
      config.put(S3_SESSION_TOKEN, sessionToken);
      config.put(S3_SESSION_TOKEN_EXPIRES_AT_MS, expiresAt);
    }
    String region = minted.credentials().get(StorageCredentials.REGION);
    if (region != null && !region.isBlank()) {
      config.put(CLIENT_REGION, region);
    }
    if (minted.endpoint() != null) {
      config.put(S3_ENDPOINT, minted.endpoint());
      config.put(S3_PATH_STYLE_ACCESS, String.valueOf(minted.pathStyleAccess()));
    }
  }

  /**
   * The storage account host of an {@code abfss://container@account.dfs.core.windows.net/} prefix,
   * then the account name in front of it. A WASB prefix's Blob host also brings the account's Data
   * Lake host, which Iceberg looks the token up by when the table's files are abfs paths.
   */
  private static List<String> azureAccounts(StorageCredentials minted) {
    String authority = authority(minted, ADLS_SCHEMES);
    int at = authority.indexOf('@');
    if (at < 0) {
      throw invalidPrefix(minted, null);
    }
    requireName(authority.substring(0, at), minted);
    String host = requireName(authority.substring(at + 1), minted);
    List<String> accounts = new ArrayList<>(List.of(host));
    String blob = StorageLocations.AZURE_BLOB_ENDPOINT;
    if (StorageLocations.WASB_SCHEMES.contains(scheme(minted))
        && host.toLowerCase(Locale.ROOT).endsWith(blob)) {
      String account = host.substring(0, host.length() - blob.length());
      accounts.add(account + StorageLocations.AZURE_DFS_ENDPOINT);
    }
    int dot = host.indexOf('.');
    if (dot >= 0) {
      accounts.add(host.substring(0, dot));
    }
    return accounts;
  }

  /**
   * Checks the bucket of a prefix in one of the provider's {@code schemes}. A prefix in no cloud's
   * scheme, such as {@code file:} or {@code hdfs:}, names no bucket and is passed through as is.
   */
  private static void requireBucket(StorageCredentials minted, Set<String> schemes) {
    String authority = authority(minted, schemes);
    if (schemes.contains(scheme(minted))) {
      requireName(authority, minted);
    }
  }

  /**
   * The text between {@code minted}'s prefix's {@code scheme://} and its first slash, empty for a
   * {@code scheme:/path} or bare-path prefix. A relative prefix, or one in a cloud scheme outside
   * {@code schemes}, matches no file the provider serves.
   */
  private static String authority(StorageCredentials minted, Set<String> schemes) {
    String prefix = minted.prefix();
    String scheme = scheme(minted);
    if (CLOUD_SCHEMES.contains(scheme) && !schemes.contains(scheme)) {
      throw invalidPrefix(minted, null);
    }
    int separator = prefix.indexOf("://");
    String rest = separator < 0 ? "" : prefix.substring(separator + 3);
    int slash = rest.indexOf('/');
    return slash < 0 ? rest : rest.substring(0, slash);
  }

  /**
   * The lowercase URI scheme of {@code minted}'s prefix, {@code file} for an absolute path with
   * none, as Hadoop reads it. A relative path matches no file.
   */
  private static String scheme(StorageCredentials minted) {
    Matcher scheme = SCHEME.matcher(minted.prefix());
    if (scheme.lookingAt()) {
      return scheme.group(1).toLowerCase(Locale.ROOT);
    }
    if (minted.prefix().startsWith("/")) {
      return "file";
    }
    throw invalidPrefix(minted, null);
  }

  /**
   * {@code name}, once it is a bucket, container or host name: dot-separated labels that are each
   * non-empty, so the config keys and endpoints built from it address a real account.
   */
  private static String requireName(String name, StorageCredentials minted) {
    if (!STORAGE_NAME.matcher(name).matches()) {
      throw invalidPrefix(minted, null);
    }
    return name;
  }

  private static CatalogException invalidPrefix(StorageCredentials minted, Throwable cause) {
    return new CatalogException(
        "the catalog returned " + minted.provider() + " credentials for an invalid prefix", cause);
  }

  /** Lists property names only; the values are live cloud secrets and must never be logged. */
  @Override
  public String toString() {
    return "IcebergStorageCredential[prefix="
        + prefix
        + ", config="
        + new TreeSet<>(config.keySet())
        + "]";
  }
}
