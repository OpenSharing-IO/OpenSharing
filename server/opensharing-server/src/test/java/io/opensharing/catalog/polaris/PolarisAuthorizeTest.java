package io.opensharing.catalog.polaris;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.opensharing.auth.AuthContext;
import io.opensharing.auth.Privilege;
import io.opensharing.auth.UserContext;
import io.opensharing.catalog.polaris.FakePolaris.Reply;
import io.opensharing.catalog.polaris.FakePolaris.Request;
import io.opensharing.exception.CatalogAuthenticationException;
import io.opensharing.exception.CatalogAuthorizationException;
import io.opensharing.exception.CatalogException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PolarisAuthorizeTest {

  private static final String SERVICE_ADMIN_ROLE =
      PolarisClient.MANAGEMENT_API + "/principal-roles/service_admin";
  private static final String ALICE = token("polaris", 42, "alice");
  private static final String ALICE_AS_SHARE_CREATOR = token("polaris", 42, "alice-scoped");

  private static FakePolaris polaris;

  @BeforeAll
  static void startPolaris() {
    polaris = new FakePolaris();
  }

  @AfterAll
  static void stopPolaris() {
    polaris.close();
  }

  @BeforeEach
  void resetPolaris() {
    polaris.reset();
  }

  @Test
  void authenticatesAProviderAsThePrincipalTheirTokenNames() {
    answerServiceAdminRole(Set.of(), Set.of(ALICE));

    UserContext user = connector(Map.of()).authorize(as(ALICE), null);

    assertEquals(new UserContext("42", ALICE, "alice", false), user);
    assertEquals(ALICE, only(polaris.requests("GET", SERVICE_ADMIN_ROLE)).bearerToken());
  }

  @Test
  void makesAPolarisServiceAdminAnAdminWhoHoldsEveryPrivilege() {
    answerServiceAdminRole(Set.of(ALICE), Set.of());

    PolarisCatalogConnector connector = connector(Map.of());
    for (Privilege privilege : Privilege.values()) {
      assertTrue(connector.authorize(as(ALICE), privilege).admin(), privilege.toString());
    }
    assertEquals(List.of(), polaris.requests("POST", PolarisClient.TOKEN_PATH));
  }

  @Test
  void rejectsATokenPolarisRejects() {
    answerServiceAdminRole(Set.of(), Set.of());

    assertThrows(
        CatalogAuthenticationException.class, () -> connector(Map.of()).authorize(as(ALICE), null));
  }

  @Test
  void rejectsARequestWithoutAToken() {
    for (String token : new String[] {null, " "}) {
      assertThrows(
          CatalogAuthenticationException.class,
          () -> connector(Map.of()).authorize(as(token), null));
    }
    assertEquals(List.of(), polaris.requests());
  }

  @Test
  void rejectsATokenPolarisAcceptsButDidNotIssue() {
    String external = token("https://idp.example.com", 42, "alice");
    answerServiceAdminRole(Set.of(), Set.of(external));

    assertThrows(
        CatalogAuthenticationException.class,
        () -> connector(Map.of()).authorize(as(external), null));
  }

  @Test
  void takesOnlyPolarisAuthorizersRefusalAsProofOfWhoTheCallerIs() {
    for (Reply reply :
        List.of(
            Reply.error(403, "NotAuthorizedException"),
            Reply.error(404, "NotFoundException"),
            Reply.error(500, "RuntimeException"))) {
      polaris.on("GET", SERVICE_ADMIN_ROLE, reply);

      CatalogException failed =
          assertThrows(
              CatalogException.class, () -> connector(Map.of()).authorize(as(ALICE), null));
      assertFalse(failed instanceof CatalogAuthenticationException, reply.toString());
    }
  }

  @Test
  void grantsAPrivilegeToAHolderOfItsRole() {
    answerServiceAdminRole(Set.of(), Set.of(ALICE, ALICE_AS_SHARE_CREATOR));
    polaris.on(
        "POST",
        PolarisClient.TOKEN_PATH,
        Reply.ok(PolarisResponses.token(ALICE_AS_SHARE_CREATOR, 60)));

    UserContext user =
        connector(Map.of(Privilege.CREATE_SHARE, "share_creator"))
            .authorize(as(ALICE), Privilege.CREATE_SHARE);

    assertEquals("42", user.userId());
    Request exchange = only(polaris.requests("POST", PolarisClient.TOKEN_PATH));
    assertEquals(ALICE, exchange.form().get("subject_token"));
    assertEquals("PRINCIPAL_ROLE:share_creator", exchange.form().get("scope"));
    assertEquals(
        List.of(ALICE, ALICE_AS_SHARE_CREATOR),
        polaris.requests("GET", SERVICE_ADMIN_ROLE).stream().map(Request::bearerToken).toList());
  }

  @Test
  void refusesAPrivilegeToAPrincipalWithoutItsRole() {
    // Polaris scopes the token, but doesn't authenticate it: alice doesn't hold the role.
    answerServiceAdminRole(Set.of(), Set.of(ALICE));
    polaris.on(
        "POST",
        PolarisClient.TOKEN_PATH,
        Reply.ok(PolarisResponses.token(ALICE_AS_SHARE_CREATOR, 60)));

    CatalogAuthorizationException refused =
        assertThrows(
            CatalogAuthorizationException.class,
            () ->
                connector(Map.of(Privilege.CREATE_SHARE, "share_creator"))
                    .authorize(as(ALICE), Privilege.CREATE_SHARE));
    assertEquals("user 'alice' does not hold CREATE_SHARE", refused.getMessage());
  }

  @Test
  void refusesAPrivilegeWhenPolarisWontScopeTheToken() {
    answerServiceAdminRole(Set.of(), Set.of(ALICE));
    polaris.on("POST", PolarisClient.TOKEN_PATH, Reply.oauthError(400, "invalid_scope"));

    assertThrows(
        CatalogAuthorizationException.class,
        () ->
            connector(Map.of(Privilege.USE_SHARE, "share_reader"))
                .authorize(as(ALICE), Privilege.USE_SHARE));
  }

  @Test
  void refusesAPrivilegeWithoutARoleToEveryoneButAdmins() {
    answerServiceAdminRole(Set.of(), Set.of(ALICE));

    assertThrows(
        CatalogAuthorizationException.class,
        () ->
            connector(Map.of(Privilege.CREATE_SHARE, "share_creator"))
                .authorize(as(ALICE), Privilege.CREATE_RECIPIENT));
    assertEquals(List.of(), polaris.requests("POST", PolarisClient.TOKEN_PATH));
  }

  /** Answers reading the service admin role: 200 to {@code admins}, 403 to {@code others}. */
  private static void answerServiceAdminRole(Set<String> admins, Set<String> others) {
    polaris.on(
        "GET",
        SERVICE_ADMIN_ROLE,
        request ->
            admins.contains(request.bearerToken())
                ? Reply.ok("{\"name\": \"service_admin\"}")
                : others.contains(request.bearerToken())
                    ? Reply.error(403, "ForbiddenException")
                    : Reply.error(401, "NotAuthorizedException"));
  }

  private static PolarisCatalogConnector connector(Map<Privilege, String> roles) {
    PolarisClient client = new PolarisClient(polaris.uri(), null);
    return new PolarisCatalogConnector(
        client,
        new PolarisAccessToken(
            client, "client-id", "client-secret", "PRINCIPAL_ROLE:reader", Clock.systemUTC()),
        roles);
  }

  /** A provider's own request with {@code token}, as the provider API authorizes it. */
  private static AuthContext as(String token) {
    return new AuthContext("opensharing-server", new UserContext(null, token, null));
  }

  /** An unsigned JWT with Polaris's claims; the fake checks no signature. */
  static String token(String issuer, long principalId, String subject) {
    Base64.Encoder base64 = Base64.getUrlEncoder().withoutPadding();
    String header = "{\"alg\": \"HS256\", \"typ\": \"JWT\"}";
    String claims =
        "{\"iss\": \"%s\", \"sub\": \"%s\", \"principalId\": %d, \"scope\": \"PRINCIPAL_ROLE:ALL\"}"
            .formatted(issuer, subject, principalId);
    return base64.encodeToString(header.getBytes(StandardCharsets.UTF_8))
        + "."
        + base64.encodeToString(claims.getBytes(StandardCharsets.UTF_8))
        + ".signature";
  }

  private static <T> T only(List<T> items) {
    assertEquals(1, items.size(), items.toString());
    return items.get(0);
  }
}
