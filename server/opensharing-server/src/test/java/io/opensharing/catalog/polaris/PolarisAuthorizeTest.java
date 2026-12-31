package io.opensharing.catalog.polaris;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.opensharing.auth.AuthContext;
import io.opensharing.auth.Privilege;
import io.opensharing.auth.UserContext;
import io.opensharing.catalog.polaris.FakePolaris.Reply;
import io.opensharing.exception.CatalogAuthenticationException;
import io.opensharing.exception.CatalogAuthorizationException;
import io.opensharing.exception.CatalogException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PolarisAuthorizeTest {

  /** When the test tokens expire: 2100-01-01, after any test's clock. */
  static final long EXP = 4102444800L;

  private static final String TOKEN_CHECK =
      PolarisClient.MANAGEMENT_API + "/principal-roles/service_admin";
  private static final String ALICE = token("polaris", 42, "alice", "PRINCIPAL_ROLE:ALL");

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
    serveAlice();

    UserContext user = connector().authorize(as(ALICE), null);

    assertEquals(new UserContext("42", ALICE, "alice", false), user);
    assertEquals(ALICE, polaris.requests("GET", TOKEN_CHECK).get(0).bearerToken());
  }

  @Test
  void rejectsATokenPolarisRejects() {
    polaris.on("GET", TOKEN_CHECK, Reply.error(401, "NotAuthorizedException"));

    assertThrows(
        CatalogAuthenticationException.class, () -> connector().authorize(as(ALICE), null));
  }

  @Test
  void rejectsARequestWithoutAToken() {
    for (String token : new String[] {null, " "}) {
      assertThrows(
          CatalogAuthenticationException.class, () -> connector().authorize(as(token), null));
    }
    assertEquals(List.of(), polaris.requests());
  }

  @Test
  void rejectsATokenPolarisAcceptsButDidNotIssue() {
    String external = token("https://idp.example.com", 42, "alice", "openid");
    polaris.on("GET", TOKEN_CHECK, Reply.error(403, "ForbiddenException"));

    assertThrows(
        CatalogAuthenticationException.class, () -> connector().authorize(as(external), null));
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
          assertThrows(CatalogException.class, () -> connector().authorize(as(ALICE), null));
      assertFalse(failed instanceof CatalogAuthenticationException, reply.toString());
    }
  }

  @Test
  void authenticatesAServiceAdminWhosePolarisAnswersWithTheRole() {
    polaris.on("GET", TOKEN_CHECK, Reply.ok("{\"name\": \"service_admin\", \"properties\": {}}"));

    assertEquals("alice", connector().authorize(as(ALICE), null).userName());
  }

  @Test
  void acceptsATokenThatNamesTheProviderRoleInsteadOfAllRoles() {
    for (String scope :
        List.of(
            "PRINCIPAL_ROLE:opensharing_provider",
            "PRINCIPAL_ROLE:marketing PRINCIPAL_ROLE:opensharing_provider")) {
      String named = token("polaris", 42, "alice", scope);
      serve(named);

      UserContext user = connector("opensharing_provider").authorize(as(named), null);

      assertEquals("42", user.userId(), scope);
    }
  }

  @Test
  void refusesATokenNarrowedToOtherRoles() {
    // As alice might hand a job, which mustn't act as her in full.
    String narrow = token("polaris", 42, "alice", "PRINCIPAL_ROLE:marketing_analyst");
    serve(narrow);

    CatalogAuthorizationException refused =
        assertThrows(
            CatalogAuthorizationException.class,
            () -> connector("opensharing_provider").authorize(as(narrow), null));
    assertEquals(
        "user 'alice' must use a token issued with scope PRINCIPAL_ROLE:ALL, or one that includes"
            + " PRINCIPAL_ROLE:opensharing_provider",
        refused.getMessage());
    CatalogAuthorizationException refusedWithoutProviderRole =
        assertThrows(
            CatalogAuthorizationException.class, () -> connector().authorize(as(narrow), null));
    assertEquals(
        "user 'alice' must use a token issued with scope PRINCIPAL_ROLE:ALL",
        refusedWithoutProviderRole.getMessage());
    // Polaris is asked first, so a token it rejects is rejected as invalid instead.
    assertEquals(2, polaris.requests("GET", TOKEN_CHECK).size());
  }

  @Test
  void refusesATokenWithoutAScope() {
    String unscoped = token("polaris", 42, "alice", "");
    serve(unscoped);

    assertThrows(
        CatalogAuthorizationException.class,
        () -> connector("opensharing_provider").authorize(as(unscoped), null));
  }

  @Test
  void rejectsATokenNamingTheProviderRoleThatPolarisRejects() {
    // As Polaris answers a token naming a role its principal doesn't hold.
    String named = token("polaris", 42, "alice", "PRINCIPAL_ROLE:opensharing_provider");
    polaris.on("GET", TOKEN_CHECK, Reply.error(401, "NotAuthorizedException"));

    assertThrows(
        CatalogAuthenticationException.class,
        () -> connector("opensharing_provider").authorize(as(named), null));
  }

  @Test
  void refusesAProviderRoleThatIsntOnePrincipalRole() {
    for (String role : List.of("ALL", "", "opensharing provider")) {
      assertThrows(IllegalArgumentException.class, () -> connector(role), "'" + role + "'");
    }
  }

  @Test
  void refusesEveryPrivilegeUntilRolesGrantThem() {
    serveAlice();

    PolarisCatalogConnector connector = connector();
    for (Privilege privilege : Privilege.values()) {
      CatalogAuthorizationException refused =
          assertThrows(
              CatalogAuthorizationException.class, () -> connector.authorize(as(ALICE), privilege));
      assertEquals("user 'alice' does not hold " + privilege, refused.getMessage());
    }
  }

  /** Answers as Polaris would for alice: it accepts alice's token, and no other. */
  private static void serveAlice() {
    serve(ALICE);
  }

  /** Answers as Polaris would for {@code accepted}, which it accepts, and no other token. */
  private static void serve(String accepted) {
    polaris.on(
        "GET",
        TOKEN_CHECK,
        request ->
            accepted.equals(request.bearerToken())
                ? Reply.error(403, "ForbiddenException")
                : Reply.error(401, "NotAuthorizedException"));
  }

  private static PolarisCatalogConnector connector() {
    return connector(null);
  }

  private static PolarisCatalogConnector connector(String providerRole) {
    PolarisClient client = new PolarisClient(polaris.uri(), null);
    return new PolarisCatalogConnector(
        client,
        new PolarisAccessToken(
            client, "client-id", "client-secret", "PRINCIPAL_ROLE:reader", Clock.systemUTC()),
        providerRole);
  }

  /** A provider's own request with {@code token}, as the provider API authorizes it. */
  private static AuthContext as(String token) {
    return new AuthContext("opensharing-server", new UserContext(null, token, null));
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
}
