package io.opensharing.catalog.polaris;

import io.opensharing.asset.table.StorageLocations;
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
import io.opensharing.catalog.StorageOperation;
import io.opensharing.catalog.TableProperties;
import io.opensharing.catalog.polaris.PolarisClient.LoadedTable;
import io.opensharing.exception.AssetAccessDeniedException;
import io.opensharing.exception.AssetNotFoundException;
import io.opensharing.exception.CatalogAuthenticationException;
import io.opensharing.exception.CatalogException;
import io.opensharing.exception.UnsupportedAssetTypeException;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Shares the Iceberg tables of an Apache Polaris server. A table's full name is {@code
 * catalog.namespace.table}: the Polaris catalog, the levels of its namespace, then the table.
 *
 * <p>A call that carries the caller's Polaris token, as a provider's own request does, runs as the
 * caller. Any other runs as the server's own principal, whose token comes from client credentials:
 * Polaris has no way for one principal to act as another, so every call made for a recipient, which
 * names the share's owner and no token, runs as the server. Recipients' credentials are only ever
 * vended to the server's token, never to a provider's. They can only read because the server's
 * role can only read: Polaris vends credentials that can write to a token whose roles may write,
 * and the connector can't see the role's grants, so the role must hold neither {@code
 * TABLE_WRITE_DATA} nor {@code CATALOG_MANAGE_CONTENT}.
 */
public final class PolarisCatalogConnector implements CatalogConnector {

  public static final String NAME = "polaris";

  private static final Logger log = LoggerFactory.getLogger(PolarisCatalogConnector.class);

  /**
   * Table properties that put an Iceberg table's data files somewhere other than its location. Each
   * is checked, not only the one Iceberg writes to now: files written before a property was changed
   * stay where it put them.
   */
  private static final List<String> DATA_PATH_PROPERTIES =
      List.of("write.data.path", "write.object-storage.path", "write.folder-storage.path");

  /** The table property that puts an Iceberg table's metadata somewhere other than its location. */
  private static final String METADATA_PATH_PROPERTY = "write.metadata.path";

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

  /**
   * The table, as Polaris's loadTable returns it to the server's principal.
   *
   * <p>A provider adding the table carries their own token, so Polaris first loads it as the
   * provider, with vended credentials, which it allows only to a caller with {@code
   * TABLE_READ_DATA}, its counterpart of SELECT. Those credentials are dropped, since they may
   * allow writes. Both loads must find the same table, so one replaced in between isn't added on
   * the provider's word.
   *
   * <p>A call without the caller's token is one the core makes for a user who isn't present, and
   * isn't checked. A host that adds a provider's table without their token must check their access
   * itself.
   */
  @Override
  public ResolvedAsset resolveAsset(Asset asset, ResolveOptions options, AuthContext auth) {
    PolarisTableName table = requireTable(asset);
    String callerToken = callerToken(auth);
    String providersTable =
        callerToken == null
            ? null
            : requireUuid(
                asset,
                asCaller(asset, auth, () -> polaris.loadTable(table, callerToken, true, true)));
    LoadedTable loaded =
        asServer(
            asset,
            auth,
            token ->
                polaris.loadTable(
                    table, token, options.readCredentials(), options.referencedSnapshotsOnly()));
    String uuid = requireUuid(asset, loaded);
    if (callerToken != null && !uuid.equals(providersTable)) {
      throw new CatalogException(
          "Polaris table '" + asset.fullName() + "' was replaced while it was being added");
    }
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

  /**
   * Read credentials for the table's location, as Polaris vends them to the server's principal,
   * whoever the call is for. Polaris sets how long they last, so the request's {@code ttl} is not
   * used. Polaris has no way to ask for read-only credentials, so any other access is refused.
   */
  @Override
  public List<StorageCredentials> getStorageCredentials(
      CredentialRequest request, AuthContext auth) {
    if (request.operation() != StorageOperation.READ) {
      throw new UnsupportedOperationException(
          "the " + NAME + " catalog vends read credentials only, not " + request.operation());
    }
    Asset asset = new Asset(request.assetType(), request.assetFullName());
    PolarisTableName table = requireTable(asset);
    // Polaris's credentials endpoint would be cheaper, but it doesn't return the table's uuid.
    LoadedTable loaded =
        asServer(asset, auth, token -> polaris.loadTable(table, token, true, true));
    if (request.catalogAssetId() != null && !request.catalogAssetId().equals(loaded.uuid())) {
      // The name now belongs to another table than the one shared.
      throw new AssetNotFoundException(asset);
    }
    String location = requireLocation(asset, loaded);
    String requested = request.storageLocation();
    if (requested != null && !requested.isBlank() && !StorageLocations.same(requested, location)) {
      throw new CatalogException(
          "storage location '" + requested + "' is not part of table '" + asset.fullName() + "'");
    }
    return PolarisStorageCredentials.from(loaded.storageCredentials(), loaded.config(), location);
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

  /**
   * The table's location, under which the credentials Polaris vends are scoped. A table that keeps
   * files elsewhere can't be read with them, so it can't be shared.
   */
  private static String requireLocation(Asset asset, LoadedTable loaded) {
    String location = loaded.location();
    if (location == null || location.isBlank()) {
      throw new CatalogException(
          "Polaris returned table '" + asset.fullName() + "' without a location");
    }
    Map<String, String> properties = loaded.properties();
    for (String property : DATA_PATH_PROPERTIES) {
      requireUnder(asset, location, property, properties.get(property));
    }
    requireUnder(asset, location, METADATA_PATH_PROPERTY, properties.get(METADATA_PATH_PROPERTY));
    // The current metadata stays where it was written, even once write.metadata.path is unset.
    requireUnder(asset, location, "metadata-location", loaded.metadataLocation());
    return location;
  }

  private static void requireUnder(Asset asset, String location, String property, String path) {
    if (path != null && !path.isBlank() && !StorageLocations.icebergCovers(location, path)) {
      throw new UnsupportedAssetTypeException(
          "table '"
              + asset.fullName()
              + "' keeps files outside its location '"
              + location
              + "', at its "
              + property
              + " '"
              + path
              + "', so the "
              + NAME
              + " catalog can't share it");
    }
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

  /** The caller's own Polaris token, which only a provider's own request carries; else null. */
  private static String callerToken(AuthContext auth) {
    String token = auth == null || auth.user() == null ? null : auth.user().userAuthToken();
    return token == null || token.isBlank() ? null : token;
  }

  /** Runs {@code call} with the caller's token, whose rejection is the caller's. */
  private static <T> T asCaller(Asset asset, AuthContext auth, Supplier<T> call) {
    try {
      return call.get();
    } catch (PolarisException failed) {
      if (failed.status() == 401) {
        throw new CatalogAuthenticationException("Polaris rejected the bearer token", failed);
      }
      throw mapped(asset, auth, failed);
    }
  }

  /**
   * Runs {@code call} with the server's token, and once more with a new one when Polaris rejects
   * it, as it does a token that expired early or whose principal's credentials were rotated. A
   * token Polaris won't issue is the catalog's failure, never the table's, so tokens are fetched
   * outside the mapping of the call's failures.
   */
  private <T> T asServer(Asset asset, AuthContext auth, Function<String, T> call) {
    String token = serverToken.get();
    try {
      return call.apply(token);
    } catch (PolarisException rejected) {
      if (rejected.status() != 401) {
        throw serverFailure(asset, auth, rejected);
      }
      serverToken.invalidate(token);
    }
    String renewed = serverToken.get();
    try {
      return call.apply(renewed);
    } catch (PolarisException failed) {
      if (failed.status() == 401) {
        throw new CatalogException("Polaris rejected the OpenSharing server's token", failed);
      }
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
