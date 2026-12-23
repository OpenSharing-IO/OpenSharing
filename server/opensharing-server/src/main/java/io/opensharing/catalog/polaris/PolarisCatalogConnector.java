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
import io.opensharing.exception.CatalogAuthorizationException;
import io.opensharing.exception.CatalogException;
import io.opensharing.exception.UnsupportedAssetTypeException;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Shares the Iceberg tables of an Apache Polaris server. A table's full name is {@code
 * catalog.namespace.table}: the Polaris catalog, the levels of its namespace, then the table.
 *
 * <p>A provider adding a table, whose request carries their Polaris token, has their access to it
 * checked with that token. Every other call, and the load whose result is used, runs as the
 * server's own principal, whose token comes from client credentials: Polaris has no way for one
 * principal to act as another, so every call made for a recipient, which names the share's owner
 * and no token, runs as the server. Recipients' credentials are only ever
 * vended to the server's token, never to a provider's. They can only read because the server's
 * role can only read: Polaris vends credentials that can write to a token whose roles may write,
 * and the connector can't see the role's grants, so the role must hold neither {@code
 * TABLE_WRITE_DATA} nor {@code CATALOG_MANAGE_CONTENT}.
 *
 * <p>Polaris has no sharing privileges, so each maps to membership in the principal role
 * configured for it, and a privilege with no role is held by no one. An admin of the catalog is a
 * member of the configured admin role, who may transfer ownership but holds no privilege through
 * it: an admin who needs one can grant themselves its role in Polaris.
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

  /** The principal role that may manage Polaris. */
  private static final String SERVICE_ADMIN = "service_admin";

  /**
   * What a token is tried on to see whether Polaris accepts it: Polaris answers reading the service
   * admin role with that role, or a 403 from its authorizer, for any principal it accepts.
   */
  private static final String TOKEN_CHECK =
      PolarisClient.MANAGEMENT_API + "/principal-roles/" + SERVICE_ADMIN;

  /** The scope of a token of Polaris's service admin role, which only its members may use. */
  private static final String SERVICE_ADMIN_SCOPE = "PRINCIPAL_ROLE:" + SERVICE_ADMIN;

  /** How Polaris's authorizer names its refusal of a principal it authenticated. */
  private static final String FORBIDDEN = "ForbiddenException";

  /** The scope of a token of all of its principal's roles. */
  private static final String ALL_ROLES = "PRINCIPAL_ROLE:ALL";

  /**
   * How Polaris's token endpoint refuses to exchange a token for what the token is, not for the
   * scope asked for, with a 400 or 401: one that fails its checks or whose credentials were rotated
   * ({@code invalid_client}), one minted without the credentials version an exchange needs ({@code
   * invalid_grant}), or one whose principal is gone ({@code unauthorized_client}). None says
   * anything about the role, so each fails authentication, as any 401 does.
   */
  private static final Set<String> TOKEN_NOT_ACCEPTED =
      Set.of("invalid_client", "invalid_grant", "unauthorized_client");

  /** How Polaris's token endpoint refuses a scope the token doesn't cover. */
  private static final String INVALID_SCOPE = "invalid_scope";

  private final PolarisClient polaris;
  private final PolarisAccessToken serverToken;
  private final String providerRole;
  private final Map<Privilege, String> roles;
  private final String adminRole;

  /**
   * @param providerRole the principal role a provider's token may name instead of all of its
   *     principal's roles, or null to accept only a token of all of them
   * @param roles the principal role that grants each sharing privilege; a privilege without one is
   *     held by no one
   * @param adminRole the principal role whose members are admins of the catalog
   */
  PolarisCatalogConnector(
      PolarisClient polaris,
      PolarisAccessToken serverToken,
      String providerRole,
      Map<Privilege, String> roles,
      String adminRole) {
    if (providerRole != null) {
      requireOneRole(providerRole, "the Polaris provider role");
    }
    roles.forEach((privilege, role) -> requireOneRole(role, "the Polaris role for " + privilege));
    requireOneRole(adminRole, "the Polaris admin role");
    this.polaris = polaris;
    this.serverToken = serverToken;
    this.providerRole = providerRole;
    this.roles = Map.copyOf(roles);
    this.adminRole = adminRole;
  }

  /**
   * Fails unless {@code role} names one principal role other than {@code ALL}, which means all of a
   * principal's roles: a token scoped to it would be accepted for anyone.
   */
  private static void requireOneRole(String role, String what) {
    if (role == null || !PolarisAccessToken.isOneRole(scopeOf(role))) {
      throw new IllegalArgumentException(
          what + " must name one principal role, other than ALL; got '" + role + "'");
    }
  }

  /** The scope of a token of {@code role} alone. */
  private static String scopeOf(String role) {
    return "PRINCIPAL_ROLE:" + role;
  }

  /**
   * A connector to the Polaris {@code config} names, once Polaris has shown it can be used as one,
   * so a server it can't serve fails to start rather than on its first request:
   *
   * <ul>
   *   <li>Polaris accepts the server's token. It issues a token for a scope whose role the
   *       principal doesn't hold, and rejects it only when it's used.
   *   <li>The server's role can't manage Polaris, which reading the service admin role shows.
   *       Polaris vends credentials that can write to a token that may, and those reach recipients.
   *   <li>Polaris rejects a token of the server's principal scoped to the service admin role, which
   *       the principal mustn't hold. Checking a provider's roles relies on that: a Polaris that
   *       narrowed such a token to the roles held would accept it for anyone, and every provider
   *       would hold every role.
   * </ul>
   */
  public static PolarisCatalogConnector create(PolarisConfig config) {
    PolarisClient polaris = new PolarisClient(config.uri(), config.realm());
    Clock clock = Clock.systemUTC();
    PolarisAccessToken token =
        new PolarisAccessToken(
            polaris, config.clientId(), config.clientSecret(), config.scope(), clock);
    PolarisCatalogConnector connector =
        new PolarisCatalogConnector(
            polaris, token, config.providerRole(), config.roles(), config.adminRole());
    PolarisClient.Answer check = polaris.get(TOKEN_CHECK, token.get());
    if (check.status() == 200 && SERVICE_ADMIN.equals(check.name())) {
      throw new CatalogException(
          "the principal role in catalog.polaris.scope can manage Polaris; the OpenSharing"
              + " server's role must only read the tables it shares");
    }
    if (!accepts(check)) {
      throw new CatalogException(
          "Polaris rejected the OpenSharing server's token: its principal must hold the principal"
              + " role in catalog.polaris.scope");
    }
    String serviceAdmin;
    try {
      serviceAdmin =
          polaris
              .clientCredentials(config.clientId(), config.clientSecret(), SERVICE_ADMIN_SCOPE)
              .value();
    } catch (PolarisException refused) {
      if (refused.status() != 400 && refused.status() != 401 && refused.status() != 403) {
        throw refused;
      }
      // Polaris won't even issue a token for a role its principal doesn't hold.
      return connector;
    }
    if (connector.accepts(serviceAdmin)) {
      throw new CatalogException(
          "Polaris accepted the OpenSharing server's token scoped to "
              + SERVICE_ADMIN_SCOPE
              + ": either the server's principal is a service admin, which it mustn't be, or"
              + " Polaris accepts a token of a role its principal doesn't hold, which the polaris"
              + " catalog can't check providers' roles with");
    }
    return connector;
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

  /**
   * The provider whose Polaris token {@code auth} carries, as Polaris knows them: their principal's
   * id and name, and whether they're an admin of the catalog, a member of the admin role. Polaris
   * must accept the token, which must carry all of its principal's roles or name the provider role:
   * what a provider does to what they own checks no role, so a token narrowed to other roles, such
   * as one handed to a job, would otherwise act as its owner in full.
   *
   * <p>A {@code privilege} maps to the principal role configured for it. A principal can't list its
   * own roles in Polaris, but Polaris accepts a token scoped to a role only when its principal
   * holds the role. So membership is checked by exchanging the provider's token for one scoped to
   * the role, and trying it. Polaris exchanges a token only for a scope it already covers, so the
   * provider's token must be issued with {@code PRINCIPAL_ROLE:ALL} or a scope that includes the
   * role.
   *
   * <p>Polaris is asked on every call and nothing it says is reused, so a principal it no longer
   * accepts, or a role revoked in it, is refused on the provider's next request. With no
   * privilege, the token itself is tried. With one, the role checks stand in for that: Polaris
   * exchanges only a token it accepts, of a principal it still has, and says when it won't, which
   * fails authentication as it would without a privilege. A privilege with no role is refused
   * once the token itself is tried. Whether the provider is an admin is asked only when something
   * reads it, such as a transfer of ownership.
   */
  @Override
  public UserContext authorize(AuthContext auth, Privilege privilege) {
    String token = callerToken(auth);
    if (token == null) {
      throw new CatalogAuthenticationException("missing bearer token");
    }
    // Read before Polaris is asked, so a token it didn't issue costs no call; trusted only once
    // Polaris accepts the token.
    PolarisTokenClaims claims =
        PolarisTokenClaims.of(token)
            .orElseThrow(
                () ->
                    new CatalogAuthenticationException(
                        "the bearer token is not one Polaris issued, which names its principal"));
    String role = privilege == null ? null : roles.get(privilege);
    // Checking a role tries the token too; with no role to check, it is tried on its own.
    if (role == null && !accepts(token)) {
      throw new CatalogAuthenticationException("invalid bearer token");
    }
    if (privilege != null && (role == null || !holds(token, claims, role))) {
      throw new CatalogAuthorizationException(
          "user '" + claims.principalName() + "' does not hold " + privilege);
    }
    requireProviderScope(claims);
    String userId = Long.toString(claims.principalId());
    return UserContext.withAdminCheck(
        userId, token, claims.principalName(), () -> holds(token, claims, adminRole));
  }

  /**
   * Whether the principal {@code claims} names, whose token is {@code token}, holds {@code role}:
   * whether Polaris accepts {@code token} exchanged for one scoped to the role, of that same
   * principal. The exchanged token must be scoped to that role alone, since a token scoped to all
   * of a principal's roles would be accepted for anyone, which is why the constructor refuses
   * {@code ALL} as a role.
   */
  private boolean holds(String token, PolarisTokenClaims claims, String role) {
    String scope = scopeOf(role);
    String scoped;
    try {
      scoped = polaris.exchange(token, scope);
    } catch (PolarisException refused) {
      int status = refused.status();
      String error = refused.errorType();
      if (status == 401 || (status == 400 && error != null && TOKEN_NOT_ACCEPTED.contains(error))) {
        throw new CatalogAuthenticationException("invalid bearer token");
      }
      // Only these say the token can't be scoped to the role, each named by Polaris itself. Any
      // other refusal is a failure, as of a Polaris that doesn't allow token exchange or a proxy
      // blocking the endpoint, which taking it as the role not held would hide.
      if ((status == 403 && FORBIDDEN.equals(error))
          || (status == 400 && INVALID_SCOPE.equals(error))) {
        log.debug("Polaris refused to exchange a provider's token for {}: {}", scope, error);
        return false;
      }
      throw refused;
    }
    boolean asAsked =
        PolarisTokenClaims.of(scoped)
            .map(
                exchanged ->
                    scope.equals(exchanged.scope())
                        && exchanged.principalId() == claims.principalId())
            .orElse(false);
    if (!asAsked) {
      log.warn(
          "Polaris answered an exchange for {} with a token of another scope or principal; the"
              + " role is taken as not held",
          scope);
      return false;
    }
    return accepts(scoped);
  }

  /**
   * Fails unless the token whose {@code claims} Polaris has just accepted carries all of its
   * principal's roles, or the provider role among others. Polaris accepts a token naming a role
   * only when its principal holds the role, so naming the provider role proves that they hold it.
   */
  private void requireProviderScope(PolarisTokenClaims claims) {
    List<String> scopes =
        claims.scope() == null ? List.of() : List.of(claims.scope().trim().split("\\s+"));
    if (scopes.contains(ALL_ROLES)
        || (providerRole != null && scopes.contains(scopeOf(providerRole)))) {
      return;
    }
    throw new CatalogAuthorizationException(
        "user '"
            + claims.principalName()
            + "' must use a token issued with scope "
            + ALL_ROLES
            + (providerRole == null ? "" : ", or one that includes " + scopeOf(providerRole)));
  }

  /**
   * Whether Polaris accepts {@code token}. Only Polaris's answers are taken as proof that it did:
   * the service admin role itself, or a 403 from its authorizer, which names itself. A 200 with
   * anything else, as something other than Polaris at its address might answer, proves nothing.
   */
  private boolean accepts(String token) {
    return accepts(polaris.get(TOKEN_CHECK, token));
  }

  private static boolean accepts(PolarisClient.Answer answer) {
    if ((answer.status() == 200 && SERVICE_ADMIN.equals(answer.name()))
        || (answer.status() == 403 && FORBIDDEN.equals(answer.errorType()))) {
      return true;
    }
    if (answer.status() == 401) {
      return false;
    }
    throw new CatalogException(
        "Polaris answered GET "
            + TOKEN_CHECK
            + " with "
            + answer.status()
            + (answer.errorType() == null ? "" : " " + answer.errorType()));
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
