package io.opensharing.catalog.local;

import io.opensharing.auth.Privilege;
import io.opensharing.catalog.AssetType;
import io.opensharing.catalog.CloudProvider;
import io.opensharing.catalog.DataSourceFormat;
import java.util.List;
import java.util.Map;

/** YAML/JSON description of a local catalog. */
public record LocalCatalogFile(
    Credentials credentials,
    List<String> adminUserIds,
    List<Principal> principals,
    List<Asset> assets) {

  public LocalCatalogFile {
    assets = assets == null ? List.of() : List.copyOf(assets);
    principals = principals == null ? List.of() : List.copyOf(principals);
    adminUserIds = adminUserIds == null ? List.of() : List.copyOf(adminUserIds);
    credentials = credentials == null ? Credentials.defaults() : credentials;
  }

  public LocalCatalogFile(Credentials credentials, List<Asset> assets) {
    this(credentials, null, List.of(), assets);
  }

  public enum CredentialMode {
    FAKE,
    ENV,
    STS
  }

  /** Provider identity the local catalog accepts for admin APIs, holding only its privileges. */
  public record Principal(
      String bearerToken, String userId, String userName, List<Privilege> privileges) {

    public Principal {
      if (userId == null || userId.isBlank()) {
        throw new IllegalArgumentException("local catalog principal is missing 'userId'");
      }
      privileges = privileges == null ? List.of() : List.copyOf(privileges);
    }
  }

  /**
   * How the catalog vends credentials. In STS mode {@code endpoint} is the S3-compatible store that
   * serves both STS and S3, unset for AWS, where {@code roleArn} is the role to assume.
   * {@code ttlSeconds} must be within what STS grants: 15 minutes to 12 hours.
   */
  static final int MIN_STS_TTL_SECONDS = 900;
  static final int MAX_STS_TTL_SECONDS = 43_200;

  public record Credentials(
      CloudProvider provider,
      CredentialMode mode,
      Integer ttlSeconds,
      String endpoint,
      String region,
      String roleArn) {

    public Credentials {
      provider = provider == null ? CloudProvider.AWS : provider;
      mode = mode == null ? CredentialMode.FAKE : mode;
      if (mode == CredentialMode.STS) {
        if (endpoint == null && (roleArn == null || roleArn.isBlank())) {
          throw new IllegalArgumentException(
              "local catalog credentials.mode STS needs 'roleArn' unless 'endpoint' is set");
        }
        if (ttlSeconds != null
            && (ttlSeconds < MIN_STS_TTL_SECONDS || ttlSeconds > MAX_STS_TTL_SECONDS)) {
          throw new IllegalArgumentException(
              "local catalog credentials.ttlSeconds must be between "
                  + MIN_STS_TTL_SECONDS
                  + " and "
                  + MAX_STS_TTL_SECONDS
                  + " in STS mode");
        }
      }
    }

    public static Credentials defaults() {
      return new Credentials(CloudProvider.AWS, CredentialMode.FAKE, null, null, null, null);
    }
  }

  /**
   * @param metadataLocation the current metadata file of a table whose format is read from one,
   *     such as an Iceberg table's metadata JSON
   */
  public record Asset(
      String identifier,
      AssetType type,
      String storageLocation,
      String format,
      String metadataLocation,
      String catalogAssetId,
      List<String> auxiliaryLocations,
      List<String> shareableBy,
      Map<String, String> attributes) {

    public Asset {
      if (identifier == null || identifier.isBlank()) {
        throw new IllegalArgumentException("local catalog asset is missing 'identifier'");
      }
      type = type == null ? AssetType.TABLE : type;
      auxiliaryLocations = auxiliaryLocations == null ? List.of() : List.copyOf(auxiliaryLocations);
      shareableBy = shareableBy == null ? List.of() : List.copyOf(shareableBy);
      attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
      DataSourceFormat.fromWireName(format);
    }
  }
}
