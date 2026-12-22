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
import io.opensharing.catalog.TableProperties;
import io.opensharing.catalog.polaris.PolarisClient.LoadedTable;
import io.opensharing.exception.AssetAccessDeniedException;
import io.opensharing.exception.AssetNotFoundException;
import io.opensharing.exception.CatalogAuthenticationException;
import io.opensharing.exception.CatalogAuthorizationException;
import io.opensharing.exception.CatalogException;
import io.opensharing.exception.UnsupportedAssetTypeException;
import java.time.Clock;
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
 * vended to the server's token, whose one role can't write, never to a provider's: Polaris vends
 * credentials that can write to a token that may write.
 *
 * <p>Polaris has no sharing privileges, so each maps to membership in the Polaris principal role
 * configured for it, and a Polaris service admin holds all of them.
 */
public final class PolarisCatalogConnector implements CatalogConnector {

  public static final String NAME = "polaris";

  private static final Logger log = LoggerFactory.getLogger(PolarisCatalogConnector.class);

  /** Table properties that put an Iceberg table's data files somewhere other than its location. */
  private static final List<String> DATA_PATH_PROPERTIES =
      List.of("write.data.path", "write.object-storage.path", "write.folder-storage.path");

  /** The table property that puts an Iceberg table's metadata somewhere other than its location. */
  private static final String METADATA_PATH_PROPERTY = "write.metadata.path";

  /** Read with a principal's own token: only a Polaris service admin may read this role. */
  private static final String SERVICE_ADMIN_ROLE =
      PolarisClient.MANAGEMENT_API + "/principal-roles/service_admin";

  /** How Polaris's authorizer names its refusal of a principal it authenticated. */
  private static final String FORBIDDEN = "ForbiddenException";

  private final PolarisClient polaris;
  private final PolarisAccessToken serverToken;
  private final Map<Privilege, String> roles;

  PolarisCatalogConnector(
      PolarisClient polaris, PolarisAccessToken serverToken, Map<Privilege, String> roles) {
    this.polaris = polaris;
    this.serverToken = serverToken;
    this.roles = Map.copyOf(roles);
  }

  /**
   * A connector to the Polaris {@code config} names. It fetches the server's token at once, so a
   * server whose credentials Polaris refuses fails to start rather than on its first request.
   */
  public static PolarisCatalogConnector create(PolarisConfig config) {
    PolarisClient polaris = new PolarisClient(config.uri(), config.realm());
    PolarisAccessToken token =
        new PolarisAccessToken(
            polaris, config.clientId(), config.clientSecret(), config.scope(), Clock.systemUTC());
    token.get();
    return new PolarisCatalogConnector(polaris, token, config.roles());
  }

  @Override
  public String name() {
    return NAME;
  }

  /**
   * The table, as Polaris's loadTable returns it to the server's principal. For a provider adding
   * the table, which the call's token shows, Polaris is first asked for the table's credentials as
   * the provider: it vends them only to a caller with {@code TABLE_READ_DATA}, its counterpart of
   * SELECT. Those credentials are dropped, since they may allow writes.
   */
  @Override
  public ResolvedAsset resolveAsset(Asset asset, ResolveOptions options, AuthContext auth) {
    PolarisTableName table = requireTable(asset);
    String callerToken = callerToken(auth);
    if (callerToken != null) {
      asCaller(asset, auth, () -> polaris.loadCredentials(table, callerToken));
    }
    LoadedTable loaded =
        asServer(
            asset,
            auth,
            token ->
                polaris.loadTable(
                    table, token, options.readCredentials(), options.referencedSnapshotsOnly()));
    String location = requireLocation(asset, loaded);
    List<StorageCredentials> readCredentials =
        options.readCredentials()
            ? PolarisStorageCredentials.from(loaded.storageCredentials(), loaded.config(), location)
            : List.of();
    return ResolvedAsset.builder(AssetType.TABLE, asset.fullName())
        .catalogAssetId(requireUuid(asset, loaded))
        .location(new AssetLocation(location, List.of()))
        .additionalProperties(
            new TableProperties(
                DataSourceFormat.ICEBERG,
                loaded.metadataLocation(),
                loaded.metadataJson(),
                readCredentials,
                Map.of()))
        .build();
  }

  /**
   * Read credentials for the table's location, as Polaris vends them to the server's principal,
   * whoever the call is for. Polaris sets how long they last, so the request's {@code ttl} is not
   * used.
   */
  @Override
  public List<StorageCredentials> getStorageCredentials(
      CredentialRequest request, AuthContext auth) {
    Asset asset = new Asset(request.assetType(), request.assetFullName());
    PolarisTableName table = requireTable(asset);
    // loadCredentials would be cheaper, but it doesn't return the table's uuid.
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

  /**
   * The provider whose Polaris token {@code auth} carries, as Polaris knows them: their principal's
   * id and name, and whether they're a Polaris service admin, who is an admin of the catalog.
   *
   * <p>A {@code privilege} maps to the principal role configured for it. Polaris has no call for a
   * principal's own roles, but it authenticates a token scoped to a role only when its principal
   * holds the role. So the token is exchanged for one scoped to the role, which is then tried.
   * Polaris exchanges a token only for a scope it already covers, so the provider's token must be
   * issued with {@code PRINCIPAL_ROLE:ALL} or a scope that includes the role.
   */
  @Override
  public UserContext authorize(AuthContext auth, Privilege privilege) {
    String token = callerToken(auth);
    if (token == null) {
      throw new CatalogAuthenticationException("missing bearer token");
    }
    boolean admin =
        switch (tryToken(token)) {
          case ADMIN -> true;
          case AUTHENTICATED -> false;
          case REJECTED -> throw new CatalogAuthenticationException("invalid bearer token");
        };
    // Polaris accepted the token just now, so its claims can be read without checking it again.
    PolarisTokenClaims claims =
        PolarisTokenClaims.of(token)
            .orElseThrow(
                () ->
                    new CatalogAuthenticationException(
                        "the bearer token is not one Polaris issued, which names its principal"));
    if (privilege != null && !admin && !holdsRole(token, roles.get(privilege))) {
      throw new CatalogAuthorizationException(
          "user '" + claims.principalName() + "' does not hold " + privilege);
    }
    return new UserContext(
        Long.toString(claims.principalId()), token, claims.principalName(), admin);
  }

  /** What reading the service admin role with {@code token} shows about its principal. */
  private TokenCheck tryToken(String token) {
    PolarisClient.Answer answer = polaris.get(SERVICE_ADMIN_ROLE, token);
    if (answer.status() == 200) {
      return TokenCheck.ADMIN;
    }
    // A 403 shows Polaris accepted the token only when its authorizer gave it, which names
    // itself; no other 403 is taken as proof of who the caller is.
    if (answer.status() == 403 && FORBIDDEN.equals(answer.errorType())) {
      return TokenCheck.AUTHENTICATED;
    }
    if (answer.status() == 401) {
      return TokenCheck.REJECTED;
    }
    throw new CatalogException(
        "Polaris answered GET "
            + SERVICE_ADMIN_ROLE
            + " with "
            + answer.status()
            + (answer.errorType() == null ? "" : " " + answer.errorType()));
  }

  private enum TokenCheck {
    /** A Polaris service admin's token. */
    ADMIN,
    /** Another principal's token, which Polaris accepted. */
    AUTHENTICATED,
    /** A token Polaris rejected. */
    REJECTED
  }

  /**
   * Whether {@code token}'s principal holds {@code role}, which no principal holds when it's null.
   * A token scoped to the role authenticates only if the principal holds it.
   */
  private boolean holdsRole(String token, String role) {
    if (role == null) {
      return false;
    }
    return polaris
        .exchange(token, "PRINCIPAL_ROLE:" + role)
        .map(scoped -> tryToken(scoped) != TokenCheck.REJECTED)
        .orElse(false);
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
   * it, as it does a token that expired early or whose principal's credentials were rotated.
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
    try {
      return call.apply(serverToken.get());
    } catch (PolarisException failed) {
      if (failed.status() == 401) {
        throw new CatalogException("Polaris rejected the OpenSharing server's token", failed);
      }
      throw serverFailure(asset, auth, failed);
    }
  }

  private static CatalogException serverFailure(
      Asset asset, AuthContext auth, PolarisException failed) {
    if (failed.status() == 403) {
      log.warn(
          "Polaris doesn't let the OpenSharing server's principal read table '{}'; grant its"
              + " principal role TABLE_READ_DATA on the tables that may be shared: {}",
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
