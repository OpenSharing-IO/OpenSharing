package io.opensharing.catalog.polaris;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.opensharing.auth.Privilege;
import io.opensharing.catalog.polaris.FakePolaris.Reply;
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
                "catalog.polaris.roles.create-share", "share_creator",
                "catalog.polaris.roles.use-recipient", "recipient_reader"));

    assertEquals(URI.create("https://polaris.example.com"), config.uri());
    assertEquals("acme", config.realm());
    assertEquals("client-id", config.clientId());
    assertEquals("client-secret", config.clientSecret());
    assertEquals("PRINCIPAL_ROLE:opensharing_reader", config.scope());
    assertEquals(
        Map.of(
            Privilege.CREATE_SHARE, "share_creator",
            Privilege.USE_RECIPIENT, "recipient_reader"),
        config.roles());
  }

  @Test
  void leavesTheRealmAndRolesUnsetByDefault() {
    PolarisConfig config = PolarisConfig.from(properties());

    assertNull(config.realm());
    assertEquals(Map.of(), config.roles());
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
  void acceptsOnlyAnHttpAddressForPolaris() {
    assertEquals(
        URI.create("https://polaris.example.com/base"),
        PolarisConfig.from(properties("catalog.polaris.uri", "https://polaris.example.com/base/"))
            .uri());
    for (String uri :
        List.of(
            "polaris.example.com",
            "ftp://polaris.example.com",
            "https://user:pass@polaris.example.com",
            "https://polaris.example.com?realm=acme")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> PolarisConfig.from(properties("catalog.polaris.uri", uri)),
          uri);
    }
  }

  @Test
  void refusesARoleNameWithASpace() {
    assertThrows(
        IllegalArgumentException.class,
        () -> PolarisConfig.from(properties("catalog.polaris.roles.use-share", "share reader")));
  }

  @Test
  void printsTheSettingsWithoutTheSecret() {
    String printed = PolarisConfig.from(properties()).toString();

    assertFalse(printed.contains("client-secret"), printed);
  }

  @Test
  void startsAConnectorWithTheServersTokenFetched() {
    try (FakePolaris polaris = new FakePolaris()) {
      polaris.on("POST", PolarisClient.TOKEN_PATH, Reply.ok(PolarisResponses.token("t1", 3600)));

      PolarisCatalogConnector connector =
          PolarisCatalogConnector.create(
              PolarisConfig.from(properties("catalog.polaris.uri", polaris.uri().toString())));

      assertEquals("polaris", connector.name());
      assertEquals(
          "client-id",
          polaris.requests("POST", PolarisClient.TOKEN_PATH).get(0).form().get("client_id"));
    }
  }

  @Test
  void failsToStartWhenPolarisRefusesTheServersCredentials() {
    try (FakePolaris polaris = new FakePolaris()) {
      polaris.on("POST", PolarisClient.TOKEN_PATH, Reply.oauthError(401, "unauthorized_client"));

      PolarisConfig config =
          PolarisConfig.from(properties("catalog.polaris.uri", polaris.uri().toString()));
      assertEquals(
          401,
          assertThrows(PolarisException.class, () -> PolarisCatalogConnector.create(config))
              .status());
    }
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
    return new ServerProperties(props);
  }
}
