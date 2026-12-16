package io.opensharing.asset.table;

import io.opensharing.exception.CatalogException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Hadoop-style storage locations, such as {@code s3://bucket/key}, compared regardless of trailing
 * slashes and split without requiring them to be legal {@code java.net.URI}s.
 */
public final class StorageLocations {

  public static final Set<String> S3_SCHEMES = Set.of("s3", "s3a", "s3n");

  /** Azure file URLs are signed only for abfs:// and abfss://, so WASB tables are not read. */
  public static final Set<String> AZURE_SCHEMES = Set.of("abfs", "abfss");

  /** Azure Blob Storage through the WASB driver, which Iceberg reads through the Data Lake APIs. */
  public static final Set<String> WASB_SCHEMES = Set.of("wasb", "wasbs");

  /** The host suffix of an Azure storage account's Blob endpoint, which WASB paths name. */
  public static final String AZURE_BLOB_ENDPOINT = ".blob.core.windows.net";

  /** The host suffix of the same account's Data Lake endpoint, which abfs paths name. */
  public static final String AZURE_DFS_ENDPOINT = ".dfs.core.windows.net";

  public static final Set<String> GCS_SCHEMES = Set.of("gs");

  public static final Set<String> R2_SCHEMES = Set.of("r2");

  private StorageLocations() {}

  /** The lowercase scheme of {@code location}, which is a local file when it has none. */
  public static String scheme(String location) {
    int separator = location.indexOf("://");
    return separator < 0 ? "file" : location.substring(0, separator).toLowerCase(Locale.ROOT);
  }

  /** Whether {@code prefix} is {@code location} or a directory above it. */
  public static boolean covers(String prefix, String location) {
    if (prefix == null || prefix.isBlank()) {
      return false;
    }
    String directory = withoutTrailingSlash(prefix);
    String path = withoutTrailingSlash(location);
    return path.equals(directory) || path.startsWith(directory + "/");
  }

  /** Whether {@code location} and {@code other} name the same location. */
  public static boolean same(String location, String other) {
    return withoutTrailingSlash(location).equals(withoutTrailingSlash(other));
  }

  public static String[] bucketAndKey(String path) {
    String rest = afterScheme(path);
    int slash = rest.indexOf('/');
    if (slash <= 0 || slash == rest.length() - 1) {
      throw new IllegalStateException("'" + path + "' is not a bucket/object path");
    }
    return new String[] {rest.substring(0, slash), rest.substring(slash + 1)};
  }

  public static AzureBlob azureBlob(String path) {
    String rest = afterScheme(path);
    int at = rest.indexOf('@');
    int slash = rest.indexOf('/');
    if (at <= 0 || slash < 0 || at > slash) {
      throw new IllegalStateException(
          "'" + path + "' is not an Azure path of the form scheme://container@account.host/blob");
    }
    return new AzureBlob(
        rest.substring(0, at), rest.substring(at + 1, slash), rest.substring(slash + 1));
  }

  /**
   * An R2 path, {@code r2://bucket@account.r2.cloudflarestorage.com/key}, whose host is the
   * account's S3 endpoint. The key is empty at the bucket root.
   */
  public static R2Object r2Object(String path) {
    String rest = afterScheme(path);
    int slash = rest.indexOf('/');
    String authority = slash < 0 ? rest : rest.substring(0, slash);
    int at = authority.indexOf('@');
    if (at <= 0 || at == authority.length() - 1) {
      throw new IllegalStateException(
          "'" + path + "' is not an R2 path of the form r2://bucket@account.host/key");
    }
    return new R2Object(
        authority.substring(0, at),
        authority.substring(at + 1),
        slash < 0 ? "" : rest.substring(slash + 1));
  }

  /**
   * {@code location} as Iceberg locations are compared: the S3 aliases (s3a, s3n) as s3, abfs as
   * abfss, which differs only in using TLS, WASB locations at an account's Blob host as the abfss
   * ones at its Data Lake host, through which Iceberg reads them, and R2 objects, which Iceberg
   * reads through S3FileIO, as s3 paths. A malformed R2 location comes from the catalog, so it is a
   * catalog failure.
   */
  public static String icebergPath(String location) {
    String scheme = scheme(location);
    if (S3_SCHEMES.contains(scheme)) {
      return "s3" + location.substring(scheme.length());
    }
    if ("abfs".equals(scheme)) {
      return "abfss" + location.substring(scheme.length());
    }
    if (WASB_SCHEMES.contains(scheme)) {
      return wasbAsDataLake(location, scheme);
    }
    if ("r2".equals(scheme)) {
      R2Object object;
      try {
        object = r2Object(location);
      } catch (IllegalStateException malformed) {
        throw new CatalogException("malformed R2 location '" + location + "'", malformed);
      }
      return "s3://" + object.bucket() + "/" + object.key();
    }
    if ("file".equals(scheme)) {
      return localUri(location);
    }
    return location;
  }

  /**
   * A WASB location as the abfss one at its account's Data Lake host, or, at another host, as its
   * wasbs form.
   */
  private static String wasbAsDataLake(String location, String scheme) {
    String rest = location.substring(scheme.length() + "://".length());
    int at = rest.indexOf('@');
    int slash = rest.indexOf('/');
    int end = slash < 0 ? rest.length() : slash;
    String host = at < 0 || at > end ? "" : rest.substring(at + 1, end);
    if (!host.toLowerCase(Locale.ROOT).endsWith(AZURE_BLOB_ENDPOINT)) {
      return "wasbs" + location.substring(scheme.length());
    }
    String account = host.substring(0, host.length() - AZURE_BLOB_ENDPOINT.length());
    return "abfss://"
        + rest.substring(0, at + 1)
        + account
        + AZURE_DFS_ENDPOINT
        + rest.substring(end);
  }

  /**
   * A local location as a normalized {@code file:///} URI, so that {@code file:/x}, {@code
   * file:///x} and the bare path {@code /x} compare equal.
   */
  private static String localUri(String location) {
    try {
      Path path =
          location.regionMatches(true, 0, "file:", 0, 5)
              ? Path.of(URI.create(location))
              : Path.of(location);
      return path.toAbsolutePath().normalize().toUri().toString();
    } catch (IllegalArgumentException | FileSystemNotFoundException malformed) {
      throw new CatalogException("malformed local location '" + location + "'", malformed);
    }
  }

  /** Normalizes a catalog credential prefix for Iceberg path comparisons. */
  public static String icebergCredentialPath(String prefix) {
    if (prefix == null || prefix.isBlank()) {
      throw new CatalogException("the catalog returned credentials without a storage prefix");
    }
    try {
      return icebergPath(prefix);
    } catch (IllegalStateException invalid) {
      throw new CatalogException("the catalog returned credentials for an invalid prefix", invalid);
    }
  }

  /**
   * Whether the catalog credential {@code prefix} covers the catalog location {@code location},
   * compared as Iceberg paths. Iceberg addresses R2 by bucket alone, so an {@code s3://} prefix
   * covers an R2 location by bucket and key; but an R2 prefix covers only its own account's
   * locations, not an S3 location or another account's bucket of the same name. Likewise a WASB
   * prefix covers its account's abfss locations, but only a WASB prefix covers a WASB location:
   * Iceberg looks a path's token up by its host, and an abfss credential has none for the Blob
   * host.
   */
  public static boolean credentialCovers(String prefix, String location) {
    if (!covers(icebergCredentialPath(prefix), icebergPath(location))) {
      return false;
    }
    if (isWasb(location) && !isWasb(prefix)) {
      return false;
    }
    String prefixAccount = r2Account(prefix);
    return prefixAccount == null || prefixAccount.equalsIgnoreCase(r2Account(location));
  }

  /**
   * Whether {@code path} is {@code location} or under it, compared as Iceberg paths. Iceberg writes
   * an R2 table's paths as {@code s3://} ones, so such a path is under an R2 location by bucket and
   * key, but an R2 path is under only an R2 location of its own account. Likewise a WASB table's
   * paths can be abfss ones, but a WASB path is under only a WASB location.
   */
  public static boolean icebergCovers(String location, String path) {
    if (!covers(icebergPath(location), icebergPath(path))) {
      return false;
    }
    if (isWasb(path) && !isWasb(location)) {
      return false;
    }
    String pathAccount = r2Account(path);
    return pathAccount == null || pathAccount.equalsIgnoreCase(r2Account(location));
  }

  /**
   * Which of the catalog's credential {@code prefixes} is for the table at {@code root}: the most
   * specific that covers it, or -1 if none does. With {@code rootMayBeStale}, for a location the
   * share recorded, also -1 when that credential covers a more specific prefix that doesn't cover
   * {@code root}: the catalog then vends credentials for another location under it, where the table
   * seems to have moved, so the broader credential is not the table's.
   */
  public static int rootCredential(List<String> prefixes, String root, boolean rootMayBeStale) {
    int covering = -1;
    int longest = -1;
    for (int i = 0; i < prefixes.size(); i++) {
      int length = icebergCredentialPath(prefixes.get(i)).length();
      if (credentialCovers(prefixes.get(i), root) && length > longest) {
        covering = i;
        longest = length;
      }
    }
    if (covering < 0 || !rootMayBeStale) {
      return covering;
    }
    String coveringPrefix = prefixes.get(covering);
    for (String other : prefixes) {
      if (icebergCredentialPath(other).length() > longest
          && prefixCovers(coveringPrefix, other)
          && !credentialCovers(other, root)) {
        return -1;
      }
    }
    return covering;
  }

  /**
   * Whether the credential {@code prefix} covers the credential prefix {@code other}. Either may
   * name R2 storage in {@code s3://} form, so R2 accounts are compared only when both name one.
   */
  private static boolean prefixCovers(String prefix, String other) {
    if (!covers(icebergCredentialPath(prefix), icebergCredentialPath(other))) {
      return false;
    }
    String prefixAccount = r2Account(prefix);
    String otherAccount = r2Account(other);
    return prefixAccount == null
        || otherAccount == null
        || prefixAccount.equalsIgnoreCase(otherAccount);
  }

  private static boolean isWasb(String location) {
    return WASB_SCHEMES.contains(scheme(location));
  }

  /** The account host of an R2 location, or null for any other location. */
  private static String r2Account(String location) {
    return R2_SCHEMES.contains(scheme(location)) ? r2Object(location).host() : null;
  }

  public static String encodePath(String key) {
    StringBuilder path = new StringBuilder();
    for (String segment : key.split("/", -1)) {
      path.append('/').append(percentEncode(segment));
    }
    return path.toString();
  }

  private static String withoutTrailingSlash(String location) {
    int end = location.length();
    while (end > 0 && location.charAt(end - 1) == '/') {
      end--;
    }
    return location.substring(0, end);
  }

  private static String afterScheme(String path) {
    int separator = path.indexOf("://");
    if (separator < 0) {
      throw new IllegalStateException("'" + path + "' has no storage scheme");
    }
    return path.substring(separator + 3);
  }

  private static String percentEncode(String value) {
    StringBuilder encoded = new StringBuilder(value.length());
    for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
      char c = (char) (b & 0xFF);
      if ((c >= 'A' && c <= 'Z')
          || (c >= 'a' && c <= 'z')
          || (c >= '0' && c <= '9')
          || c == '-'
          || c == '.'
          || c == '_'
          || c == '~') {
        encoded.append(c);
      } else {
        encoded.append('%').append(String.format(Locale.ROOT, "%02X", b & 0xFF));
      }
    }
    return encoded.toString();
  }

  public record AzureBlob(String container, String host, String blob) {}

  public record R2Object(String bucket, String host, String key) {}
}
