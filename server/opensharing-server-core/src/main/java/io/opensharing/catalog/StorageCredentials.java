package io.opensharing.catalog;

import io.opensharing.exception.CatalogException;
import java.time.Instant;
import java.util.Map;
import java.util.TreeSet;

/** Time-bounded credentials for one storage prefix. */
public record StorageCredentials(
    String prefix, CloudProvider provider, Map<String, String> credentials, Instant expiration) {

  // AWS / R2
  /** Access key id of the vended key pair. */
  public static final String ACCESS_KEY_ID = "accessKeyId";

  /** Secret paired with {@link #ACCESS_KEY_ID}. */
  public static final String SECRET_ACCESS_KEY = "secretAccessKey";

  /** Session token for temporary credentials; absent for long-lived keys. */
  public static final String SESSION_TOKEN = "sessionToken";

  /** Region of the bucket, used for S3 reads. */
  public static final String REGION = "region";

  /** Endpoint of an S3-compatible store; absent for AWS S3. */
  public static final String ENDPOINT = "endpoint";

  /** {@code "true"} when the store at {@link #ENDPOINT} takes the bucket in the path. */
  public static final String PATH_STYLE_ACCESS = "pathStyleAccess";

  // Azure
  /** Shared Access Signature token scoped to the storage prefix. */
  public static final String SAS_TOKEN = "sasToken";

  // GCP
  /** OAuth 2.0 access token for Google Cloud Storage. */
  public static final String OAUTH_TOKEN = "oauthToken";

  public StorageCredentials {
    credentials = credentials == null ? Map.of() : Map.copyOf(credentials);
  }

  public String require(String key) {
    String value = credentials.get(key);
    if (value == null || value.isBlank()) {
      throw new CatalogException(
          "catalog returned " + provider + " credentials without required field '" + key + "'");
    }
    return value;
  }

  /** The S3-compatible store's endpoint; null for AWS S3, which a blank value also means. */
  public String endpoint() {
    String endpoint = credentials.get(ENDPOINT);
    return endpoint == null || endpoint.isBlank() ? null : endpoint;
  }

  /** Whether the store at {@link #endpoint()} takes the bucket in the path; required with one. */
  public boolean pathStyleAccess() {
    String value = require(PATH_STYLE_ACCESS);
    if (!value.equals("true") && !value.equals("false")) {
      throw new CatalogException(
          "catalog returned "
              + provider
              + " credentials whose '"
              + PATH_STYLE_ACCESS
              + "' is neither true nor false");
    }
    return value.equals("true");
  }

  /** Lists credential keys only; the values are live cloud secrets and must never be logged. */
  @Override
  public String toString() {
    return "StorageCredentials[prefix="
        + prefix
        + ", provider="
        + provider
        + ", credentials="
        + new TreeSet<>(credentials.keySet())
        + ", expiration="
        + expiration
        + "]";
  }
}
