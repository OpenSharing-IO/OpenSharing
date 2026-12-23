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
          assertThrows(CatalogException.class, () -> connector().authorize(as(ALICE), null));
      assertFalse(failed instanceof CatalogAuthenticationException, reply.toString());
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
    polaris.on(
        "GET",
        TOKEN_CHECK,
        request ->
            ALICE.equals(request.bearerToken())
                ? Reply.error(403, "ForbiddenException")
                : Reply.error(401, "NotAuthorizedException"));
  }

  private static PolarisCatalogConnector connector() {
    PolarisClient client = new PolarisClient(polaris.uri(), null);
    return new PolarisCatalogConnector(
        client,
        new PolarisAccessToken(
            client, "client-id", "client-secret", "PRINCIPAL_ROLE:reader", Clock.systemUTC()));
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
