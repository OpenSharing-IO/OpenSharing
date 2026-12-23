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
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PolarisAuthorizeTest {

  /** When the test tokens expire: 2100-01-01, after any test's clock. */
  static final long EXP = 4102444800L;

  private static final String TOKEN_CHECK =
      PolarisClient.MANAGEMENT_API + "/principal-roles/service_admin";
  private static final String ALICE = aliceAs("ALL");

  private static FakePolaris polaris;
  private final MovableClock clock = new MovableClock();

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
    serveAlice(Set.of());

    UserContext user = connector(Map.of()).authorize(as(ALICE), null);

    assertEquals("42", user.userId());
    assertEquals(ALICE, user.userAuthToken());
    assertEquals("alice", user.userName());
    assertEquals(ALICE, only(polaris.requests()).bearerToken());
    assertFalse(user.admin());
  }

  @Test
  void checksWhetherAProviderIsAnAdminOnlyWhenTheFlagIsRead() {
    serveAlice(Set.of("service_admin"));

    UserContext user = connector(Map.of()).authorize(as(ALICE), null);

    assertEquals(List.of(), polaris.requests("POST", PolarisClient.TOKEN_PATH));
    assertTrue(user.admin());
    assertTrue(user.admin());
    Request exchange = only(polaris.requests("POST", PolarisClient.TOKEN_PATH));
    assertEquals("PRINCIPAL_ROLE:service_admin", exchange.form().get("scope"));
  }

  @Test
  void grantsAnAdminOnlyThePrivilegesWhoseRolesTheyHold() {
    serveAlice(Set.of("service_admin", "share_creator"));
    PolarisCatalogConnector connector =
        connector(
            Map.of(Privilege.CREATE_SHARE, "share_creator", Privilege.USE_SHARE, "share_reader"));

    UserContext user = connector.authorize(as(ALICE), Privilege.CREATE_SHARE);
    assertTrue(user.admin());
    for (Privilege privilege : List.of(Privilege.USE_SHARE, Privilege.CREATE_RECIPIENT)) {
      assertThrows(
          CatalogAuthorizationException.class,
          () -> connector.authorize(as(ALICE), privilege),
          privilege.toString());
    }
    // The admin role is checked only when the flag is read, never in place of a privilege's role.
    assertEquals(
        List.of(
            "PRINCIPAL_ROLE:share_creator",
            "PRINCIPAL_ROLE:service_admin",
            "PRINCIPAL_ROLE:share_reader"),
        polaris.requests("POST", PolarisClient.TOKEN_PATH).stream()
            .map(request -> request.form().get("scope"))
            .toList());
  }

  @Test
  void rejectsATokenPolarisRejects() {
    polaris.on("GET", TOKEN_CHECK, Reply.error(401, "NotAuthorizedException"));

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
    String external = token("https://idp.example.com", 42, "alice", "openid");
    polaris.on("GET", TOKEN_CHECK, Reply.error(403, "ForbiddenException"));

    assertThrows(
        CatalogAuthenticationException.class,
        () -> connector(Map.of()).authorize(as(external), null));
    // Its claims show it isn't Polaris's, so Polaris isn't asked about it.
    assertEquals(List.of(), polaris.requests());
  }

  @Test
  void takesOnlyPolarisAuthorizersRefusalAsProofOfWhoTheCallerIs() {
    for (Reply reply :
        List.of(
            Reply.error(403, "NotAuthorizedException"),
            Reply.error(404, "NotFoundException"),
            Reply.error(500, "RuntimeException"),
            // As something other than Polaris at its address might answer any request.
            Reply.ok("{}"),
            Reply.ok("{\"name\": \"another_role\"}"))) {
      polaris.on("GET", TOKEN_CHECK, reply);

      CatalogException failed =
          assertThrows(
              CatalogException.class, () -> connector(Map.of()).authorize(as(ALICE), null));
      assertFalse(failed instanceof CatalogAuthenticationException, reply.toString());
    }
  }

  @Test
  void authenticatesAServiceAdminWhosePolarisAnswersWithTheRole() {
    serveAlice(Set.of());
    polaris.on("GET", TOKEN_CHECK, Reply.ok("{\"name\": \"service_admin\", \"properties\": {}}"));

    assertEquals("alice", connector(Map.of()).authorize(as(ALICE), null).userName());
  }

  @Test
  void grantsAPrivilegeToAHolderOfItsRole() {
    serveAlice(Set.of("share_creator"));

    UserContext user =
        connector(Map.of(Privilege.CREATE_SHARE, "share_creator"))
            .authorize(as(ALICE), Privilege.CREATE_SHARE);

    assertEquals("42", user.userId());
    Request exchange = only(polaris.requests("POST", PolarisClient.TOKEN_PATH));
    assertEquals("PRINCIPAL_ROLE:share_creator", exchange.form().get("scope"));
    assertEquals(ALICE, exchange.form().get("subject_token"));
    // The role Polaris confirmed proves the token too, so it isn't tried on its own.
    assertTrue(
        polaris.requests("GET", TOKEN_CHECK).stream()
            .noneMatch(request -> ALICE.equals(request.bearerToken())));
    assertFalse(user.admin());
  }

  @Test
  void refusesAPrivilegeToAPrincipalWithoutItsRole() {
    // Polaris scopes the token, but doesn't accept it: alice doesn't hold the role.
    serveAlice(Set.of());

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
    for (Reply refusal :
        List.of(Reply.oauthError(400, "invalid_scope"), Reply.error(403, "ForbiddenException"))) {
      serveAlice(Set.of("share_reader"));
      polaris.on("POST", PolarisClient.TOKEN_PATH, refusal);

      assertThrows(
          CatalogAuthorizationException.class,
          () ->
              connector(Map.of(Privilege.USE_SHARE, "share_reader"))
                  .authorize(as(ALICE), Privilege.USE_SHARE),
          refusal.toString());
    }
  }

  @Test
  void failsAuthenticationWhenPolarisWontExchangeTheTokenItself() {
    for (Reply refusal :
        List.of(
            // As Polaris answers a token that fails its checks, or of rotated credentials.
            Reply.oauthError(400, "invalid_client"),
            // As it answers a token minted without a credentials version.
            Reply.oauthError(400, "invalid_grant"),
            // As it answers a token of a principal it no longer has.
            Reply.oauthError(401, "unauthorized_client"),
            // As its authentication layer answers a bearer token it rejects.
            Reply.error(401, "NotAuthorizedException"))) {
      serveAlice(Set.of("share_reader"));
      polaris.on("POST", PolarisClient.TOKEN_PATH, refusal);

      assertThrows(
          CatalogAuthenticationException.class,
          () ->
              connector(Map.of(Privilege.USE_SHARE, "share_reader"))
                  .authorize(as(ALICE), Privilege.USE_SHARE),
          refusal.toString());
    }
  }

  @Test
  void refusesAPrivilegeWithoutARoleToEveryoneOnceTheTokenIsTried() {
    serveAlice(Set.of("service_admin", "share_creator"));

    assertThrows(
        CatalogAuthorizationException.class,
        () ->
            connector(Map.of(Privilege.CREATE_SHARE, "share_creator"))
                .authorize(as(ALICE), Privilege.CREATE_RECIPIENT));
    assertEquals(List.of(), polaris.requests("POST", PolarisClient.TOKEN_PATH));
    assertEquals(ALICE, only(polaris.requests("GET", TOKEN_CHECK)).bearerToken());
  }

  @Test
  void failsAuthenticationForAPrivilegeWithoutARoleWhenPolarisRejectsTheToken() {
    polaris.on("GET", TOKEN_CHECK, Reply.error(401, "NotAuthorizedException"));

    assertThrows(
        CatalogAuthenticationException.class,
        () -> connector(Map.of()).authorize(as(ALICE), Privilege.CREATE_RECIPIENT));
  }

  @Test
  void refusesARoleThatIsntOnePrincipalRole() {
    // A token scoped to PRINCIPAL_ROLE:ALL is accepted for any principal, so ALL can't be a role.
    for (String role : List.of("ALL", "", "share reader")) {
      assertThrows(
          IllegalArgumentException.class,
          () -> connector(Map.of(Privilege.USE_SHARE, role)),
          "'" + role + "'");
      assertThrows(
          IllegalArgumentException.class, () -> connector(Map.of(), role), "'" + role + "'");
      assertThrows(
          IllegalArgumentException.class,
          () -> connector(role, Map.of(), "service_admin"),
          "'" + role + "'");
    }
    assertThrows(IllegalArgumentException.class, () -> connector(Map.of(), null));
    assertEquals(List.of(), polaris.requests());
  }

  @Test
  void acceptsATokenThatNamesTheProviderRoleInsteadOfAllRoles() {
    PolarisCatalogConnector connector =
        connector("opensharing_provider", Map.of(), "service_admin");
    for (String named :
        List.of(
            aliceAs("opensharing_provider"),
            token(
                "polaris",
                42,
                "alice",
                "PRINCIPAL_ROLE:marketing PRINCIPAL_ROLE:opensharing_provider"))) {
      accept(named);

      assertEquals("42", connector.authorize(as(named), null).userId());
    }
  }

  @Test
  void refusesATokenNarrowedToOtherRoles() {
    // As alice might hand a job, which mustn't act as her in full.
    serveAlice(Set.of("marketing_analyst"));
    String narrow = aliceAs("marketing_analyst");

    CatalogAuthorizationException refused =
        assertThrows(
            CatalogAuthorizationException.class,
            () ->
                connector("opensharing_provider", Map.of(), "service_admin")
                    .authorize(as(narrow), null));
    assertEquals(
        "user 'alice' must use a token issued with scope PRINCIPAL_ROLE:ALL, or one that includes"
            + " PRINCIPAL_ROLE:opensharing_provider",
        refused.getMessage());
    CatalogAuthorizationException refusedWithoutProviderRole =
        assertThrows(
            CatalogAuthorizationException.class,
            () -> connector(Map.of()).authorize(as(narrow), null));
    assertEquals(
        "user 'alice' must use a token issued with scope PRINCIPAL_ROLE:ALL",
        refusedWithoutProviderRole.getMessage());
    // Polaris is asked first, so a token it rejects is rejected as invalid instead.
    assertEquals(2, polaris.requests("GET", TOKEN_CHECK).size());
  }

  @Test
  void refusesATokenWithoutAScope() {
    String unscoped = token("polaris", 42, "alice", "");
    accept(unscoped);

    assertThrows(
        CatalogAuthorizationException.class,
        () ->
            connector("opensharing_provider", Map.of(), "service_admin")
                .authorize(as(unscoped), null));
  }

  @Test
  void rejectsATokenNamingAProviderRoleItsPrincipalDoesNotHold() {
    // Polaris accepts a token naming a role only when its principal holds the role.
    serveAlice(Set.of());

    assertThrows(
        CatalogAuthenticationException.class,
        () ->
            connector("opensharing_provider", Map.of(), "service_admin")
                .authorize(as(aliceAs("opensharing_provider")), null));
  }

  @Test
  void refusesANarrowTokenThePrivilegesRoleWouldGrant() {
    // The token covers the privilege's role but not the provider role, so it may not be used.
    serveAlice(Set.of("share_creator"));

    CatalogAuthorizationException refused =
        assertThrows(
            CatalogAuthorizationException.class,
            () ->
                connector(
                        "opensharing_provider",
                        Map.of(Privilege.CREATE_SHARE, "share_creator"),
                        "service_admin")
                    .authorize(as(aliceAs("share_creator")), Privilege.CREATE_SHARE));
    assertTrue(
        refused.getMessage().startsWith("user 'alice' must use a token issued with scope"),
        refused.getMessage());
  }

  @Test
  void grantsAPrivilegeToATokenNamingTheProviderRoleWhenItIsThePrivilegesRole() {
    serveAlice(Set.of("opensharing_provider"));
    PolarisCatalogConnector connector =
        connector(
            "opensharing_provider",
            Map.of(Privilege.CREATE_SHARE, "opensharing_provider"),
            "service_admin");
    String named = aliceAs("opensharing_provider");

    assertEquals("42", connector.authorize(as(named), null).userId());
    assertEquals("42", connector.authorize(as(named), Privilege.CREATE_SHARE).userId());
  }

  @Test
  void takesARoleAsNotHeldWhenPolarisScopesTheTokenOtherwise() {
    serveAlice(Set.of());
    // An exchange answered with a token of every role, which Polaris would accept for anyone.
    polaris.on("POST", PolarisClient.TOKEN_PATH, Reply.ok(PolarisResponses.token(ALICE, 60)));

    assertThrows(
        CatalogAuthorizationException.class,
        () ->
            connector(Map.of(Privilege.CREATE_SHARE, "share_creator"))
                .authorize(as(ALICE), Privilege.CREATE_SHARE));
  }

  @Test
  void takesARoleAsNotHeldWhenPolarisHandsBackAnotherPrincipalsToken() {
    serveAlice(Set.of("share_creator"));
    String bobs = token("polaris", 7, "bob", "PRINCIPAL_ROLE:share_creator");
    polaris.on("POST", PolarisClient.TOKEN_PATH, Reply.ok(PolarisResponses.token(bobs, 60)));
    polaris.on("GET", TOKEN_CHECK, Reply.error(403, "ForbiddenException"));

    assertThrows(
        CatalogAuthorizationException.class,
        () ->
            connector(Map.of(Privilege.CREATE_SHARE, "share_creator"))
                .authorize(as(ALICE), Privilege.CREATE_SHARE));
    assertEquals(List.of(), polaris.requests("GET", TOKEN_CHECK));
  }

  @Test
  void reportsAPolarisThatFailsAnExchangeAsFailingNotAsARefusal() {
    PolarisCatalogConnector connector = connector(Map.of(Privilege.CREATE_SHARE, "share_creator"));
    // Even a failure whose body names a refusal of the token is Polaris failing.
    for (Reply failure :
        List.of(
            Reply.error(503, "ServiceUnavailableException"),
            Reply.oauthError(500, "invalid_client"),
            // As a Polaris answers that doesn't allow token exchange.
            Reply.oauthError(400, "unsupported_grant_type"),
            Reply.oauthError(400, "invalid_request"),
            // As a proxy in front of Polaris might answer.
            new Reply(400, "Bad Request"),
            new Reply(403, "Forbidden"))) {
      serveAlice(Set.of("share_creator"));
      polaris.on("POST", PolarisClient.TOKEN_PATH, failure);

      CatalogException failed =
          assertThrows(
              CatalogException.class,
              () -> connector.authorize(as(ALICE), Privilege.CREATE_SHARE),
              failure.toString());
      assertFalse(failed instanceof CatalogAuthorizationException, failure.toString());
      assertFalse(failed instanceof CatalogAuthenticationException, failure.toString());
    }
    UserContext user = connector.authorize(as(ALICE), null);
    CatalogException adminCheckFailed = assertThrows(CatalogException.class, user::admin);
    assertFalse(adminCheckFailed instanceof CatalogAuthorizationException);
  }

  @Test
  void refusesAProviderPolarisStopsAcceptingOnTheirNextCall() {
    serveAlice(Set.of("share_creator"));
    PolarisCatalogConnector connector = connector(Map.of(Privilege.CREATE_SHARE, "share_creator"));
    connector.authorize(as(ALICE), null);
    connector.authorize(as(ALICE), Privilege.CREATE_SHARE);

    // As Polaris answers once alice's principal is deleted.
    polaris.on("GET", TOKEN_CHECK, Reply.error(401, "NotAuthorizedException"));
    polaris.on("POST", PolarisClient.TOKEN_PATH, Reply.oauthError(401, "unauthorized_client"));

    assertThrows(CatalogAuthenticationException.class, () -> connector.authorize(as(ALICE), null));
    assertThrows(
        CatalogAuthenticationException.class,
        () -> connector.authorize(as(ALICE), Privilege.CREATE_SHARE));
  }

  @Test
  void refusesAPrivilegeOnTheCallAfterItsRoleIsRevoked() {
    serveAlice(Set.of("share_creator"));
    PolarisCatalogConnector connector = connector(Map.of(Privilege.CREATE_SHARE, "share_creator"));
    connector.authorize(as(ALICE), Privilege.CREATE_SHARE);

    serveAlice(Set.of());

    assertThrows(
        CatalogAuthorizationException.class,
        () -> connector.authorize(as(ALICE), Privilege.CREATE_SHARE));
  }

  /**
   * Answers as Polaris would for alice, whose token covers every scope: an exchange for any role
   * succeeds, but only a token of a role in {@code held}, or of every role, is accepted.
   */
  private static void serveAlice(Set<String> held) {
    polaris.on(
        "POST",
        PolarisClient.TOKEN_PATH,
        request ->
            Reply.ok(
                PolarisResponses.token(
                    aliceAs(request.form().get("scope").substring("PRINCIPAL_ROLE:".length())),
                    60)));
    polaris.on(
        "GET",
        TOKEN_CHECK,
        request ->
            ALICE.equals(request.bearerToken())
                    || held.stream().anyMatch(role -> aliceAs(role).equals(request.bearerToken()))
                ? Reply.error(403, "ForbiddenException")
                : Reply.error(401, "NotAuthorizedException"));
  }

  private PolarisCatalogConnector connector(Map<Privilege, String> roles) {
    return connector(roles, "service_admin");
  }

  private PolarisCatalogConnector connector(Map<Privilege, String> roles, String adminRole) {
    return connector(null, roles, adminRole);
  }

  private PolarisCatalogConnector connector(
      String providerRole, Map<Privilege, String> roles, String adminRole) {
    PolarisClient client = new PolarisClient(polaris.uri(), null);
    return new PolarisCatalogConnector(
        client,
        new PolarisAccessToken(
            client, "client-id", "client-secret", "PRINCIPAL_ROLE:reader", clock),
        providerRole,
        roles,
        adminRole);
  }

  /**
   * Answers the token check as Polaris would if it accepted {@code accepted} and no other token.
   */
  private static void accept(String accepted) {
    polaris.on(
        "GET",
        TOKEN_CHECK,
        request ->
            accepted.equals(request.bearerToken())
                ? Reply.error(403, "ForbiddenException")
                : Reply.error(401, "NotAuthorizedException"));
  }

  /** A provider's own request with {@code token}, as the provider API authorizes it. */
  private static AuthContext as(String token) {
    return new AuthContext("opensharing-server", new UserContext(null, token, null));
  }

  /** Alice's token scoped to {@code role}, or to every role with {@code ALL}. */
  private static String aliceAs(String role) {
    return token("polaris", 42, "alice", "PRINCIPAL_ROLE:" + role, EXP);
  }

  /** An unsigned JWT with Polaris's claims, which expires in 2100; the fake checks no signature. */
  static String token(String issuer, long principalId, String subject, String scope) {
    return token(issuer, principalId, subject, scope, EXP);
  }

  private static String token(
      String issuer, long principalId, String subject, String scope, long expiresAt) {
    Base64.Encoder base64 = Base64.getUrlEncoder().withoutPadding();
    String header = "{\"alg\": \"HS256\", \"typ\": \"JWT\"}";
    String claims =
        "{\"iss\": \"%s\", \"sub\": \"%s\", \"principalId\": %d, \"scope\": \"%s\", \"exp\": %d}"
            .formatted(issuer, subject, principalId, scope, expiresAt);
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
