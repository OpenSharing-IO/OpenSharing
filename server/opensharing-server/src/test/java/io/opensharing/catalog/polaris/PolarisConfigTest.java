package io.opensharing.catalog.polaris;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.opensharing.auth.Privilege;
import io.opensharing.config.ServerProperties;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;

class PolarisConfigTest {

  @Test
  void readsTheSettings() {
    PolarisConfig config =
        PolarisConfig.from(
            properties(
                "catalog.polaris.realm", "acme",
                "catalog.polaris.roles.provider", "opensharing_provider",
                "catalog.polaris.roles.create-share", "share_creator",
                "catalog.polaris.roles.create-recipient", "recipient_creator",
                "catalog.polaris.roles.use-share", "share_reader",
                "catalog.polaris.roles.use-recipient", "recipient_reader",
                "catalog.polaris.roles.admin", "sharing_admin"));

    assertEquals(URI.create("https://polaris.example.com"), config.uri());
    assertEquals("acme", config.realm());
    assertEquals("client-id", config.clientId());
    assertEquals("client-secret", config.clientSecret());
    assertEquals("PRINCIPAL_ROLE:opensharing_reader", config.scope());
    assertEquals("opensharing_provider", config.providerRole());
    assertEquals(
        Map.of(
            Privilege.CREATE_SHARE, "share_creator",
            Privilege.CREATE_RECIPIENT, "recipient_creator",
            Privilege.USE_SHARE, "share_reader",
            Privilege.USE_RECIPIENT, "recipient_reader"),
        config.roles());
    assertEquals("sharing_admin", config.adminRole());
  }

  @Test
  void hasNoRealmOrRolesAndMakesServiceAdminsAdminsByDefault() {
    PolarisConfig config = PolarisConfig.from(properties());

    assertNull(config.realm());
    assertNull(config.providerRole());
    assertEquals(Map.of(), config.roles());
    assertEquals("service_admin", config.adminRole());
  }

  @Test
  void requiresPolarissAddressAndTheServersPrincipal() {
    for (String key :
        List.of(
            "catalog.polaris.uri",
            "catalog.polaris.client-id",
            "catalog.polaris.client-secret",
            "catalog.polaris.scope")) {
      IllegalArgumentException missing =
          assertThrows(
              IllegalArgumentException.class, () -> PolarisConfig.from(properties(key, " ")));
      assertEquals(key + " is required when catalog.type is polaris", missing.getMessage());
    }
  }

  @Test
  void acceptsOnlyOnePrincipalRoleAsTheScope() {
    for (String scope : List.of("PRINCIPAL_ROLE:ALL", "PRINCIPAL_ROLE:a PRINCIPAL_ROLE:b", "a")) {
      IllegalArgumentException invalid =
          assertThrows(
              IllegalArgumentException.class,
              () -> PolarisConfig.from(properties("catalog.polaris.scope", scope)));
      assertEquals(
          "invalid value '"
              + scope
              + "' for catalog.polaris.scope; expected one principal role, such as"
              + " PRINCIPAL_ROLE:opensharing_reader, other than PRINCIPAL_ROLE:ALL",
          invalid.getMessage());
    }
  }

  @Test
  void acceptsAnHttpsAddressOrALoopbackHttpOne() {
    for (String uri :
        List.of(
            "https://polaris.example.com/base",
            "http://localhost:8181",
            "http://127.0.0.1:8181",
            "http://[::1]:8181")) {
      assertEquals(
          URI.create(uri),
          PolarisConfig.from(properties("catalog.polaris.uri", uri + "/")).uri(),
          uri);
    }
    for (String uri :
        List.of(
            "polaris.example.com",
            "ftp://polaris.example.com",
            "http://polaris.example.com",
            "http://127.polaris.example.com",
            "https://polaris.example.com?realm=acme")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> PolarisConfig.from(properties("catalog.polaris.uri", uri)),
          uri);
    }
  }

  @Test
  void refusesAnAddressWithCredentialsWithoutRepeatingThem() {
    for (String uri :
        List.of(
            "https://user:pass@polaris.example.com",
            "https://user:pass@polaris example",
            // An authority that isn't a valid host parses without user info.
            "https://user:pass@polaris_host:8181")) {
      IllegalArgumentException invalid =
          assertThrows(
              IllegalArgumentException.class,
              () -> PolarisConfig.from(properties("catalog.polaris.uri", uri)));
      assertEquals("catalog.polaris.uri must be a URL without credentials", invalid.getMessage());
    }
  }

  @Test
  void neverRepeatsAnInvalidAddress() {
    // A query can carry a secret, and the address isn't checked for one.
    IllegalArgumentException invalid =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                PolarisConfig.from(
                    properties("catalog.polaris.uri", "https://polaris.example.com?token=abc")));
    assertFalse(invalid.getMessage().contains("abc"), invalid.getMessage());
  }

  @Test
  void refusesARoleThatIsNotOnePrincipalRoleByName() {
    for (String key :
        List.of(
            "catalog.polaris.roles.provider",
            "catalog.polaris.roles.use-share",
            "catalog.polaris.roles.admin")) {
      for (String role : List.of("share reader", "ALL", "PRINCIPAL_ROLE:share_reader")) {
        assertThrows(
            IllegalArgumentException.class,
            () -> PolarisConfig.from(properties(key, role)),
            key + "=" + role);
      }
    }
  }

  @Test
  void printsTheSettingsWithoutTheSecret() {
    String printed = PolarisConfig.from(properties()).toString();

    assertFalse(printed.contains("client-secret"), printed);
  }

  /** The required settings, with {@code overrides} on top. */
  private static ServerProperties properties(String... overrides) {
    Properties props = new Properties();
    props.setProperty("catalog.type", "polaris");
    props.setProperty("catalog.polaris.uri", "https://polaris.example.com");
    props.setProperty("catalog.polaris.client-id", "client-id");
    props.setProperty("catalog.polaris.client-secret", "client-secret");
    props.setProperty("catalog.polaris.scope", "PRINCIPAL_ROLE:opensharing_reader");
    for (int i = 0; i < overrides.length; i += 2) {
      props.setProperty(overrides[i], overrides[i + 1]);
    }
    // No environment, so a catalog.polaris setting exported where the test runs can't leak in.
    return new ServerProperties(props, Map.of());
  }
}
