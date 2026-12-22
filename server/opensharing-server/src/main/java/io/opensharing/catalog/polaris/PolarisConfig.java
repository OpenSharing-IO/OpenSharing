package io.opensharing.catalog.polaris;

import io.opensharing.auth.Privilege;
import io.opensharing.config.ServerProperties;
import io.opensharing.config.ServerProperties.Property;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.EnumMap;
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
 * @param roles the Polaris principal role that grants each sharing privilege; Polaris service
 *     admins hold every privilege, and nobody else holds one without a role
 */
public record PolarisConfig(
    URI uri,
    String realm,
    String clientId,
    String clientSecret,
    String scope,
    Map<Privilege, String> roles) {

  /** A principal role's name, which can't hold the space that separates roles in a scope. */
  private static final Pattern ROLE_NAME = Pattern.compile("\\S+");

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
        roles);
  }

  /** Polaris's address: http or https, with no query, credentials or trailing slash. */
  private static URI uri(ServerProperties properties) {
    String value = require(properties, Property.POLARIS_URI);
    URI uri;
    try {
      uri = new URI(value.replaceAll("/+$", ""));
    } catch (URISyntaxException e) {
      uri = null;
    }
    if (uri == null
        || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
        || uri.getHost() == null
        || uri.getRawUserInfo() != null
        || uri.getRawQuery() != null
        || uri.getRawFragment() != null) {
      throw new IllegalArgumentException(
          "invalid value '"
              + value
              + "' for "
              + Property.POLARIS_URI.key()
              + "; expected an http or https URL");
    }
    return uri;
  }

  private static void putRole(
      Map<Privilege, String> roles,
      Privilege privilege,
      ServerProperties properties,
      Property property) {
    String role = properties.get(property);
    if (role == null) {
      return;
    }
    if (!ROLE_NAME.matcher(role.trim()).matches()) {
      throw new IllegalArgumentException(
          "invalid value '" + role + "' for " + property.key() + "; expected a principal role");
    }
    roles.put(privilege, role.trim());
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
        + ", roles="
        + roles
        + "]";
  }
}
