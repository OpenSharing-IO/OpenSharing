package io.opensharing.catalog.polaris;

import io.opensharing.auth.Privilege;
import io.opensharing.config.ServerProperties;
import io.opensharing.config.ServerProperties.Property;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The {@code catalog.polaris.*} settings of a server whose {@code catalog.type} is {@code polaris}.
 *
 * @param uri Polaris's address, such as {@code https://polaris.example.com}
 * @param realm the realm, sent in the {@code Polaris-Realm} header; null for Polaris's default
 * @param clientId the client id of the server's own Polaris principal
 * @param clientSecret that principal's client secret
 * @param scope the one principal role the server's tokens carry, such as {@code
 *     PRINCIPAL_ROLE:opensharing_reader}
 * @param providerRole the Polaris principal role a provider's token may carry instead of all of its
 *     principal's roles; null to accept only tokens of all of them
 * @param roles the Polaris principal role that grants each sharing privilege; a privilege without
 *     one is held by no one
 * @param adminRole the Polaris principal role whose members are admins of the catalog, who may
 *     transfer ownership, {@code service_admin} by default
 */
public record PolarisConfig(
    URI uri,
    String realm,
    String clientId,
    String clientSecret,
    String scope,
    String providerRole,
    Map<Privilege, String> roles,
    String adminRole) {

  /** A principal role's name, which can't hold the space that separates roles in a scope. */
  private static final Pattern ROLE_NAME = Pattern.compile("\\S+");

  private static final String SCOPE_PREFIX = "PRINCIPAL_ROLE:";

  /** An IPv4 loopback address; a host name that merely starts with 127. can be anywhere. */
  private static final Pattern LOOPBACK_IPV4 = Pattern.compile("127(\\.\\d{1,3}){3}");

  public PolarisConfig {
    roles = Map.copyOf(roles);
  }

  /** The settings in {@code properties}, which must name Polaris and the server's principal. */
  public static PolarisConfig from(ServerProperties properties) {
    String scope = require(properties, Property.POLARIS_SCOPE);
    if (!PolarisAccessToken.isOneRole(scope)) {
      throw new IllegalArgumentException(
          "invalid value '"
              + scope
              + "' for "
              + Property.POLARIS_SCOPE.key()
              + "; expected one principal role, such as PRINCIPAL_ROLE:opensharing_reader, other"
              + " than PRINCIPAL_ROLE:ALL");
    }
    Map<Privilege, String> roles = new EnumMap<>(Privilege.class);
    putRole(roles, Privilege.CREATE_SHARE, properties, Property.POLARIS_CREATE_SHARE_ROLE);
    putRole(roles, Privilege.CREATE_RECIPIENT, properties, Property.POLARIS_CREATE_RECIPIENT_ROLE);
    putRole(roles, Privilege.USE_SHARE, properties, Property.POLARIS_USE_SHARE_ROLE);
    putRole(roles, Privilege.USE_RECIPIENT, properties, Property.POLARIS_USE_RECIPIENT_ROLE);
    String realm = properties.get(Property.POLARIS_REALM);
    return new PolarisConfig(
        uri(properties),
        realm == null ? null : realm.trim(),
        require(properties, Property.POLARIS_CLIENT_ID),
        require(properties, Property.POLARIS_CLIENT_SECRET),
        scope,
        properties.get(Property.POLARIS_PROVIDER_ROLE) == null
            ? null
            : role(properties, Property.POLARIS_PROVIDER_ROLE),
        roles,
        role(properties, Property.POLARIS_ADMIN_ROLE));
  }

  /**
   * Polaris's address, without a query or trailing slash. The server sends Polaris its client
   * secret and providers' tokens, so the address must be https, unless it is a loopback address,
   * which never leaves the machine.
   */
  private static URI uri(ServerProperties properties) {
    String value = require(properties, Property.POLARIS_URI);
    URI uri;
    try {
      uri = new URI(value.replaceAll("/+$", ""));
    } catch (URISyntaxException e) {
      uri = null;
    }
    // Read from the raw authority: one that isn't a valid host, say with an underscore, parses
    // without user info.
    String authority = uri == null ? null : uri.getRawAuthority();
    if ((authority != null && authority.contains("@")) || (uri == null && value.contains("@"))) {
      throw new IllegalArgumentException(
          Property.POLARIS_URI.key() + " must be a URL without credentials");
    }
    boolean https = uri != null && "https".equalsIgnoreCase(uri.getScheme());
    boolean loopbackHttp =
        uri != null && "http".equalsIgnoreCase(uri.getScheme()) && isLoopback(uri.getHost());
    if (uri == null
        || !(https || loopbackHttp)
        || uri.getHost() == null
        || uri.getRawQuery() != null
        || uri.getRawFragment() != null) {
      // Not echoed: a query, or a part that isn't a URL, can hold a secret.
      throw new IllegalArgumentException(
          "invalid value for "
              + Property.POLARIS_URI.key()
              + "; expected an https URL without a query, or an http one for a loopback address"
              + " such as http://127.0.0.1:8181");
    }
    return uri;
  }

  private static boolean isLoopback(String host) {
    if (host == null) {
      return false;
    }
    String name = host.toLowerCase(Locale.ROOT);
    return name.equals("localhost")
        || name.equals("[::1]")
        || LOOPBACK_IPV4.matcher(name).matches();
  }

  private static void putRole(
      Map<Privilege, String> roles,
      Privilege privilege,
      ServerProperties properties,
      Property property) {
    if (properties.get(property) != null) {
      roles.put(privilege, role(properties, property));
    }
  }

  /**
   * The principal role {@code property} names, by its name alone. {@code ALL} is refused: {@code
   * PRINCIPAL_ROLE:ALL} means all of a principal's roles, so it would be held by everyone.
   */
  private static String role(ServerProperties properties, Property property) {
    String role = require(properties, property);
    if (role.regionMatches(true, 0, SCOPE_PREFIX, 0, SCOPE_PREFIX.length())) {
      throw new IllegalArgumentException(
          "invalid value '"
              + role
              + "' for "
              + property.key()
              + "; name the principal role alone, without "
              + SCOPE_PREFIX);
    }
    if (role.equals("ALL") || !ROLE_NAME.matcher(role).matches()) {
      throw new IllegalArgumentException(
          "invalid value '"
              + role
              + "' for "
              + property.key()
              + "; expected the name of one principal role, other than ALL");
    }
    return role;
  }

  private static String require(ServerProperties properties, Property property) {
    String value = properties.get(property);
    if (value == null) {
      throw new IllegalArgumentException(
          property.key() + " is required when catalog.type is " + PolarisCatalogConnector.NAME);
    }
    return value.trim();
  }

  /** Leaves out the client secret, which is a live credential and must never be logged. */
  @Override
  public String toString() {
    return "PolarisConfig[uri="
        + uri
        + ", realm="
        + realm
        + ", clientId="
        + clientId
        + ", clientSecret=***, scope="
        + scope
        + ", providerRole="
        + providerRole
        + ", roles="
        + roles
        + ", adminRole="
        + adminRole
        + "]";
  }
}
