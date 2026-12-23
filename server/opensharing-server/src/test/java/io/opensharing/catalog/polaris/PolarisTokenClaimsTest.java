package io.opensharing.catalog.polaris;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class PolarisTokenClaimsTest {

  @Test
  void readsThePrincipalScopeAndExpiryOfATokenPolarisIssued() {
    assertEquals(
        Optional.of(
            new PolarisTokenClaims(
                42,
                "alice",
                "PRINCIPAL_ROLE:ALL",
                Instant.ofEpochSecond(PolarisAuthorizeTest.EXP))),
        PolarisTokenClaims.of(
            PolarisAuthorizeTest.token("polaris", 42, "alice", "PRINCIPAL_ROLE:ALL")));
  }

  @Test
  void readsATokenWithoutAScopeOrExpiry() {
    assertEquals(
        Optional.of(new PolarisTokenClaims(42, "alice", null, null)),
        PolarisTokenClaims.of(
            jwt("{\"iss\": \"polaris\", \"sub\": \"alice\", \"principalId\": 42}")));
  }

  @Test
  void readsNoPrincipalFromATokenAnotherIssuerIssued() {
    assertTrue(
        PolarisTokenClaims.of(
                PolarisAuthorizeTest.token("https://idp.example.com", 42, "alice", "openid"))
            .isEmpty());
  }

  @Test
  void readsNoPrincipalWithoutItsIdOrName() {
    for (String claims :
        List.of(
            "{\"iss\": \"polaris\", \"sub\": \"alice\"}",
            "{\"iss\": \"polaris\", \"sub\": \"alice\", \"principalId\": \"42\"}",
            "{\"iss\": \"polaris\", \"sub\": \"alice\", \"principalId\": 0}",
            "{\"iss\": \"polaris\", \"principalId\": 42}",
            "{\"iss\": \"polaris\", \"sub\": \" \", \"principalId\": 42}")) {
      assertTrue(PolarisTokenClaims.of(jwt(claims)).isEmpty(), claims);
    }
  }

  @Test
  void readsNoPrincipalFromWhatIsNotAJwt() {
    for (String token : List.of("opaque-token", "a.b", "a.%%%.c", jwt("not json"), jwt("[42]"))) {
      assertTrue(PolarisTokenClaims.of(token).isEmpty(), token);
    }
  }

  private static String jwt(String claims) {
    Base64.Encoder base64 = Base64.getUrlEncoder().withoutPadding();
    return "e30." + base64.encodeToString(claims.getBytes(StandardCharsets.UTF_8)) + ".signature";
  }
}
