package io.opensharing.catalog.polaris;

import io.opensharing.auth.AuthContext;
import io.opensharing.auth.Privilege;
import io.opensharing.auth.UserContext;
import io.opensharing.catalog.Asset;
import io.opensharing.catalog.AssetLocation;
import io.opensharing.catalog.AssetType;
import io.opensharing.catalog.CatalogConnector;
import io.opensharing.catalog.CredentialRequest;
import io.opensharing.catalog.DataSourceFormat;
import io.opensharing.catalog.ResolveOptions;
import io.opensharing.catalog.ResolvedAsset;
import io.opensharing.catalog.StorageCredentials;
import io.opensharing.catalog.TableProperties;
import io.opensharing.catalog.polaris.PolarisClient.LoadedTable;
import io.opensharing.exception.AssetAccessDeniedException;
import io.opensharing.exception.AssetNotFoundException;
import io.opensharing.exception.CatalogException;
import io.opensharing.exception.UnsupportedAssetTypeException;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Shares the Iceberg tables of an Apache Polaris server. A table's full name is {@code
 * catalog.namespace.table}: the Polaris catalog, the levels of its namespace, then the table.
 *
 * <p>Every call runs as the server's own principal, whose token comes from client credentials:
 * Polaris has no way for one principal to act as another, so every call made for a recipient, which
 * names the share's owner and no token, runs as the server. The credentials recipients get can
 * only read because the server's role can only read: Polaris vends credentials that can write to
 * a token whose roles may write, and the connector can't see the role's grants, so the role must
 * hold neither {@code TABLE_WRITE_DATA} nor {@code CATALOG_MANAGE_CONTENT}.
 */
public final class PolarisCatalogConnector implements CatalogConnector {

  public static final String NAME = "polaris";

  private static final Logger log = LoggerFactory.getLogger(PolarisCatalogConnector.class);

  private final PolarisClient polaris;
  private final PolarisAccessToken serverToken;

  PolarisCatalogConnector(PolarisClient polaris, PolarisAccessToken serverToken) {
    this.polaris = polaris;
    this.serverToken = serverToken;
  }

  @Override
  public String name() {
    return NAME;
  }

  /** The table, as Polaris's loadTable returns it to the server's principal. */
  @Override
  public ResolvedAsset resolveAsset(Asset asset, ResolveOptions options, AuthContext auth) {
    PolarisTableName table = requireTable(asset);
    LoadedTable loaded =
        asServer(
            asset,
            auth,
            token ->
                polaris.loadTable(
                    table, token, options.readCredentials(), options.referencedSnapshotsOnly()));
    String uuid = requireUuid(asset, loaded);
    String location = requireLocation(asset, loaded);
    String metadataLocation = requireMetadataLocation(asset, loaded);
    List<StorageCredentials> readCredentials =
        options.readCredentials()
            ? PolarisStorageCredentials.from(loaded.storageCredentials(), loaded.config(), location)
            : List.of();
    return ResolvedAsset.builder(AssetType.TABLE, asset.fullName())
        .catalogAssetId(uuid)
        .location(new AssetLocation(location, List.of()))
        .additionalProperties(
            new TableProperties(
                DataSourceFormat.ICEBERG,
                metadataLocation,
                loaded.metadataJson(),
                readCredentials,
                Map.of()))
        .build();
  }

  /** Not implemented yet; nothing calls it until the server builds this connector. */
  @Override
  public List<StorageCredentials> getStorageCredentials(
      CredentialRequest request, AuthContext auth) {
    throw new UnsupportedOperationException(
        "the " + NAME + " catalog does not vend credentials yet");
  }

  /** Not implemented yet; nothing calls it until the server builds this connector. */
  @Override
  public UserContext authorize(AuthContext auth, Privilege privilege) {
    throw new UnsupportedOperationException(
        "the " + NAME + " catalog does not authorize providers yet");
  }

  /** The table {@code asset} names; a name other than {@code catalog.namespace.table} has none. */
  private static PolarisTableName requireTable(Asset asset) {
    if (asset.type() != AssetType.TABLE) {
      throw new UnsupportedAssetTypeException(
          "the " + NAME + " catalog has tables only, not a " + asset.type());
    }
    return PolarisTableName.parse(asset.fullName())
        .orElseThrow(() -> new AssetNotFoundException(asset));
  }

  /** The table's location, under which the credentials Polaris vends are scoped. */
  private static String requireLocation(Asset asset, LoadedTable loaded) {
    String location = loaded.location();
    if (location == null || location.isBlank()) {
      throw new CatalogException(
          "Polaris returned table '" + asset.fullName() + "' without a location");
    }
    return location;
  }

  private static String requireMetadataLocation(Asset asset, LoadedTable loaded) {
    String metadataLocation = loaded.metadataLocation();
    if (metadataLocation == null || metadataLocation.isBlank()) {
      throw new CatalogException(
          "Polaris returned table '" + asset.fullName() + "' without a metadata-location");
    }
    return metadataLocation;
  }

  private static String requireUuid(Asset asset, LoadedTable loaded) {
    String uuid = loaded.uuid();
    if (uuid == null || uuid.isBlank()) {
      throw new CatalogException(
          "Polaris returned table '" + asset.fullName() + "' without a table-uuid");
    }
    return uuid;
  }

  /**
   * Runs {@code call} with the server's token, which is fetched outside the mapping of the call's
   * failures: a token Polaris won't issue is the catalog's failure, never the table's.
   */
  private <T> T asServer(Asset asset, AuthContext auth, Function<String, T> call) {
    String token = serverToken.get();
    try {
      return call.apply(token);
    } catch (PolarisException failed) {
      throw serverFailure(asset, auth, failed);
    }
  }

  /**
   * A failure of a call the server made. A table the server's principal may not read is one that
   * may no longer be shared: recipients don't see it, and it can't be added.
   */
  private static CatalogException serverFailure(
      Asset asset, AuthContext auth, PolarisException failed) {
    if (failed.status() == 403) {
      log.warn(
          "Polaris doesn't let the OpenSharing server's principal read table '{}', so recipients"
              + " don't see it and it can't be added; to share it, grant the server's principal"
              + " role TABLE_READ_DATA on it: {}",
          asset.fullName(),
          failed.getMessage());
    }
    return mapped(asset, auth, failed);
  }

  /** A missing table is not found and a forbidden one may not be shared, by anyone. */
  private static CatalogException mapped(Asset asset, AuthContext auth, PolarisException failed) {
    return switch (failed.status()) {
      case 404 -> new AssetNotFoundException(asset);
      case 403 -> new AssetAccessDeniedException(asset, auth == null ? null : auth.user());
      default -> failed;
    };
  }
}
