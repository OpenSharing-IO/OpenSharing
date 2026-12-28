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
import java.time.Duration;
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

    assertEquals(new UserContext("42", ALICE, "alice", false), user);
    assertEquals(ALICE, polaris.requests("GET", TOKEN_CHECK).get(0).bearerToken());
  }

  @Test
  void makesAMemberOfTheAdminRoleAnAdminWhoHoldsEveryPrivilege() {
    serveAlice(Set.of("service_admin"));

    PolarisCatalogConnector connector = connector(Map.of());
    for (Privilege privilege : Privilege.values()) {
      assertTrue(connector.authorize(as(ALICE), privilege).admin(), privilege.toString());
    }
    Request exchange = only(polaris.requests("POST", PolarisClient.TOKEN_PATH));
    assertEquals("PRINCIPAL_ROLE:service_admin", exchange.form().get("scope"));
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
            Reply.error(500, "RuntimeException"))) {
      polaris.on("GET", TOKEN_CHECK, reply);

      CatalogException failed =
          assertThrows(
              CatalogException.class, () -> connector(Map.of()).authorize(as(ALICE), null));
      assertFalse(failed instanceof CatalogAuthenticationException, reply.toString());
    }
  }

  @Test
  void grantsAPrivilegeToAHolderOfItsRole() {
    serveAlice(Set.of("share_creator"));

    UserContext user =
        connector(Map.of(Privilege.CREATE_SHARE, "share_creator"))
            .authorize(as(ALICE), Privilege.CREATE_SHARE);

    assertEquals("42", user.userId());
    assertFalse(user.admin());
    Request exchange =
        polaris.requests("POST", PolarisClient.TOKEN_PATH).stream()
            .filter(request -> "PRINCIPAL_ROLE:share_creator".equals(request.form().get("scope")))
            .findFirst()
            .orElseThrow();
    assertEquals(ALICE, exchange.form().get("subject_token"));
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
        List.of(
            Reply.oauthError(400, "invalid_scope"),
            Reply.oauthError(401, "unauthorized_client"),
            Reply.error(403, "ForbiddenException"))) {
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
  void refusesAPrivilegeWithoutARoleToEveryoneButAdmins() {
    serveAlice(Set.of("share_creator"));

    assertThrows(
        CatalogAuthorizationException.class,
        () ->
            connector(Map.of(Privilege.CREATE_SHARE, "share_creator"))
                .authorize(as(ALICE), Privilege.CREATE_RECIPIENT));
    assertEquals(
        List.of("PRINCIPAL_ROLE:service_admin"),
        polaris.requests("POST", PolarisClient.TOKEN_PATH).stream()
            .map(request -> request.form().get("scope"))
            .toList());
  }

  @Test
  void neverGrantsAPrivilegeThroughTheAllRole() {
    // A token scoped to PRINCIPAL_ROLE:ALL is accepted for any principal, so ALL can't be a role.
    serveAlice(Set.of("ALL"));

    assertThrows(
        CatalogAuthorizationException.class,
        () ->
            connector(Map.of(Privilege.USE_SHARE, "ALL"))
                .authorize(as(ALICE), Privilege.USE_SHARE));
    assertTrue(
        polaris.requests("POST", PolarisClient.TOKEN_PATH).stream()
            .noneMatch(request -> "PRINCIPAL_ROLE:ALL".equals(request.form().get("scope"))));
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
  void remembersWhatPolarisSaidAboutATokenForThirtySeconds() {
    serveAlice(Set.of("share_creator"));
    PolarisCatalogConnector connector = connector(Map.of(Privilege.CREATE_SHARE, "share_creator"));

    connector.authorize(as(ALICE), Privilege.CREATE_SHARE);
    int asked = polaris.requests().size();
    clock.advance(PolarisCatalogConnector.CALLER_TTL.minusSeconds(1));
    connector.authorize(as(ALICE), null);
    connector.authorize(as(ALICE), Privilege.CREATE_SHARE);
    assertEquals(asked, polaris.requests().size());

    clock.advance(Duration.ofSeconds(1));
    connector.authorize(as(ALICE), Privilege.CREATE_SHARE);
    assertEquals(2 * asked, polaris.requests().size());
  }

  @Test
  void remembersATokenNoLongerThanItLasts() {
    long expiresInTen = clock.instant().plusSeconds(10).getEpochSecond();
    String shortLived = token("polaris", 42, "alice", "PRINCIPAL_ROLE:ALL", expiresInTen);
    polaris.on("GET", TOKEN_CHECK, Reply.error(403, "ForbiddenException"));
    polaris.on("POST", PolarisClient.TOKEN_PATH, Reply.oauthError(400, "invalid_scope"));
    PolarisCatalogConnector connector = connector(Map.of());

    connector.authorize(as(shortLived), null);
    clock.advance(Duration.ofSeconds(10));
    connector.authorize(as(shortLived), null);

    assertEquals(2, polaris.requests("GET", TOKEN_CHECK).size());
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
    PolarisClient client = new PolarisClient(polaris.uri(), null);
    return new PolarisCatalogConnector(
        client,
        new PolarisAccessToken(
            client, "client-id", "client-secret", "PRINCIPAL_ROLE:reader", clock),
        roles,
        "service_admin",
        clock);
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
