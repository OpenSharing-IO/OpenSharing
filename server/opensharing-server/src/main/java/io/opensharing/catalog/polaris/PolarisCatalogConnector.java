package io.opensharing.catalog.polaris;

import io.opensharing.asset.table.StorageLocations;
import io.opensharing.auth.AuthContext;
import io.opensharing.auth.Privilege;
import io.opensharing.auth.TokenHashes;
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
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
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
 *
 * <p>Polaris has no sharing privileges, so each maps to membership in the principal role
 * configured for it. An admin of the catalog is a member of the configured admin role, and holds
 * every privilege.
 */
public final class PolarisCatalogConnector implements CatalogConnector {

  public static final String NAME = "polaris";

  /** How long what Polaris says about a provider's token is reused. */
  static final Duration CALLER_TTL = Duration.ofSeconds(30);

  private static final Logger log = LoggerFactory.getLogger(PolarisCatalogConnector.class);

  /** Table properties that put an Iceberg table's data files somewhere other than its location. */
  private static final List<String> DATA_PATH_PROPERTIES =
      List.of("write.data.path", "write.object-storage.path", "write.folder-storage.path");

  /** The table property that puts an Iceberg table's metadata somewhere other than its location. */
  private static final String METADATA_PATH_PROPERTY = "write.metadata.path";

  /**
   * What a token is tried on to see whether Polaris accepts it: Polaris answers reading the service
   * admin role with a 200, or a 403 from its authorizer, for any principal it accepts.
   */
  private static final String TOKEN_CHECK =
      PolarisClient.MANAGEMENT_API + "/principal-roles/service_admin";

  /** The scope of a token of Polaris's service admin role, which only its members may use. */
  private static final String SERVICE_ADMIN_SCOPE = "PRINCIPAL_ROLE:service_admin";

  /** How Polaris's authorizer names its refusal of a principal it authenticated. */
  private static final String FORBIDDEN = "ForbiddenException";

  /** The most providers' tokens remembered at once. */
  private static final int MAX_CALLERS = 1000;

  private final PolarisClient polaris;
  private final PolarisAccessToken serverToken;
  private final Map<Privilege, String> roles;
  private final String adminRole;
  private final Clock clock;

  /** Providers' tokens Polaris accepted, by the token's hash, least recently used first. */
  private final Map<String, Caller> callers =
      new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Caller> eldest) {
          return size() > MAX_CALLERS;
        }
      };

  PolarisCatalogConnector(
      PolarisClient polaris,
      PolarisAccessToken serverToken,
      Map<Privilege, String> roles,
      String adminRole,
      Clock clock) {
    this.polaris = polaris;
    this.serverToken = serverToken;
    this.roles = Map.copyOf(roles);
    this.adminRole = adminRole;
    this.clock = clock;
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
        new PolarisCatalogConnector(polaris, token, config.roles(), config.adminRole(), clock);
    PolarisClient.Answer check = polaris.get(TOKEN_CHECK, token.get());
    if (check.status() == 200) {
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
   * used.
   */
  @Override
  public List<StorageCredentials> getStorageCredentials(
      CredentialRequest request, AuthContext auth) {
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
   * id and name, and whether they're an admin of the catalog, a member of the admin role.
   *
   * <p>A {@code privilege} maps to the principal role configured for it. A principal can't list its
   * own roles in Polaris, but Polaris accepts a token scoped to a role only when its principal
   * holds the role. So membership is checked by exchanging the provider's token for one scoped to
   * the role, and trying it. Polaris exchanges a token only for a scope it already covers, so the
   * provider's token must be issued with {@code PRINCIPAL_ROLE:ALL} or a scope that includes the
   * role.
   *
   * <p>What Polaris says about a token is reused for {@link #CALLER_TTL}, so a role revoked in
   * Polaris takes effect within that long.
   */
  @Override
  public UserContext authorize(AuthContext auth, Privilege privilege) {
    String token = callerToken(auth);
    if (token == null) {
      throw new CatalogAuthenticationException("missing bearer token");
    }
    Caller caller = caller(token);
    boolean admin = holds(caller, token, adminRole);
    if (privilege != null && !admin && !holds(caller, token, roles.get(privilege))) {
      throw new CatalogAuthorizationException(
          "user '" + caller.claims().principalName() + "' does not hold " + privilege);
    }
    return new UserContext(
        Long.toString(caller.claims().principalId()),
        token,
        caller.claims().principalName(),
        admin);
  }

  /** The provider {@code token} names, once Polaris accepts it, as remembered or asked now. */
  private Caller caller(String token) {
    String key = TokenHashes.sha256(token);
    Instant now = clock.instant();
    synchronized (callers) {
      Caller remembered = callers.get(key);
      if (remembered != null && now.isBefore(remembered.until())) {
        return remembered;
      }
    }
    // Read before Polaris is asked, so a token it didn't issue costs no call; trusted only once
    // Polaris accepts the token.
    PolarisTokenClaims claims =
        PolarisTokenClaims.of(token)
            .orElseThrow(
                () ->
                    new CatalogAuthenticationException(
                        "the bearer token is not one Polaris issued, which names its principal"));
    if (!accepts(token)) {
      throw new CatalogAuthenticationException("invalid bearer token");
    }
    Instant until = now.plus(CALLER_TTL);
    if (claims.expiresAt() != null && claims.expiresAt().isBefore(until)) {
      until = claims.expiresAt();
    }
    Caller caller = new Caller(claims, until, new ConcurrentHashMap<>());
    synchronized (callers) {
      callers.put(key, caller);
    }
    return caller;
  }

  /**
   * A provider's token Polaris accepted, until when that's reused, and whether it was found to hold
   * each role it was checked for.
   */
  private record Caller(PolarisTokenClaims claims, Instant until, Map<String, Boolean> roles) {}

  /**
   * Whether {@code caller}, whose token is {@code token}, holds {@code role}, as found before or
   * asked now. No one holds a role that isn't configured.
   */
  private boolean holds(Caller caller, String token, String role) {
    if (role == null) {
      return false;
    }
    Boolean known = caller.roles().get(role);
    if (known == null) {
      known = holdsRole(token, role);
      caller.roles().put(role, known);
    }
    return known;
  }

  /**
   * Whether {@code token}'s principal holds {@code role}: whether Polaris accepts {@code token}
   * exchanged for one scoped to the role. The exchanged token must be scoped to that role alone,
   * since a token scoped to all of a principal's roles would be accepted for anyone.
   */
  private boolean holdsRole(String token, String role) {
    String scope = "PRINCIPAL_ROLE:" + role;
    if (!PolarisAccessToken.isOneRole(scope)) {
      return false;
    }
    String scoped;
    try {
      scoped = polaris.exchange(token, scope);
    } catch (PolarisException refused) {
      if (refused.status() != 400 && refused.status() != 401 && refused.status() != 403) {
        throw refused;
      }
      log.debug(
          "Polaris refused to exchange a provider's token for {}: {}", scope, refused.errorType());
      return false;
    }
    if (!PolarisTokenClaims.of(scoped).map(claims -> scope.equals(claims.scope())).orElse(false)) {
      log.warn(
          "Polaris answered an exchange for {} with a token of another scope; the role is taken as"
              + " not held",
          scope);
      return false;
    }
    return accepts(scoped);
  }

  /**
   * Whether Polaris accepts {@code token}. Only a 403 from Polaris's authorizer, which names
   * itself, is taken as proof that Polaris accepted it.
   */
  private boolean accepts(String token) {
    return accepts(polaris.get(TOKEN_CHECK, token));
  }

  private static boolean accepts(PolarisClient.Answer answer) {
    if (answer.status() == 200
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
