package io.opensharing.catalog.polaris;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.opensharing.catalog.polaris.FakePolaris.Reply;
import io.opensharing.catalog.polaris.FakePolaris.Request;
import io.opensharing.exception.CatalogException;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PolarisClientTest {

  private static FakePolaris polaris;
  private final PolarisClient client = new PolarisClient(polaris.uri(), "acme");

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
  void requestsATokenWithClientCredentialsInTheRealm() {
    polaris.on("POST", PolarisClient.TOKEN_PATH, Reply.ok(PolarisResponses.token("t1", 3600)));

    PolarisClient.AccessToken token =
        client.clientCredentials("client-id", "client-secret", "PRINCIPAL_ROLE:reader");

    assertEquals("t1", token.value());
    assertEquals(Duration.ofHours(1), token.expiresIn());
    Request request = polaris.requests().get(0);
    assertEquals("application/x-www-form-urlencoded", request.header("content-type"));
    assertEquals("acme", request.header("polaris-realm"));
    assertNull(request.header("authorization"));
    assertEquals("client_credentials", request.form().get("grant_type"));
    assertEquals("client-id", request.form().get("client_id"));
    assertEquals("client-secret", request.form().get("client_secret"));
    assertEquals("PRINCIPAL_ROLE:reader", request.form().get("scope"));
  }

  @Test
  void leavesALifetimeUnsetUnlessItIsAPositiveWholeNumberOfSeconds() {
    for (String expiresIn : List.of("0", "-60", "3600.5", "\"3600\"", "null")) {
      polaris.on(
          "POST",
          PolarisClient.TOKEN_PATH,
          Reply.ok("{\"access_token\": \"t1\", \"expires_in\": " + expiresIn + "}"));

      assertNull(
          client.clientCredentials("id", "secret", "PRINCIPAL_ROLE:r").expiresIn(), expiresIn);
    }
  }

  @Test
  void reportsRefusedClientCredentialsWithoutTheSecret() {
    polaris.on("POST", PolarisClient.TOKEN_PATH, Reply.oauthError(401, "unauthorized_client"));

    PolarisException refused =
        assertThrows(
            PolarisException.class,
            () -> client.clientCredentials("client-id", "client-secret", "PRINCIPAL_ROLE:reader"));

    assertEquals(401, refused.status());
    assertEquals("unauthorized_client", refused.errorType());
    assertFalse(refused.getMessage().contains("client-secret"), refused.getMessage());
  }

  @Test
  void sendsNoRealmWithoutOne() {
    polaris.on("POST", PolarisClient.TOKEN_PATH, Reply.ok(PolarisResponses.token("t1", 3600)));

    new PolarisClient(polaris.uri(), null).clientCredentials("id", "secret", "PRINCIPAL_ROLE:r");

    assertNull(polaris.requests().get(0).header("polaris-realm"));
  }

  @Test
  void reportsAPolarisItCannotReachAsACatalogFailure() {
    PolarisClient unreachable = new PolarisClient(URI.create("http://127.0.0.1:1"), null);

    CatalogException failed =
        assertThrows(
            CatalogException.class,
            () -> unreachable.clientCredentials("id", "s", "PRINCIPAL_ROLE:r"));
    assertInstanceOf(IOException.class, failed.getCause());
  }

  @Test
  void refusesAUriOrRealmItCouldNotSendWithoutEchoingTheUri() {
    for (String uri : List.of("https://polaris.example.com?secret=s", "https://p.example.com/#s")) {
      IllegalArgumentException refused =
          assertThrows(
              IllegalArgumentException.class, () -> new PolarisClient(URI.create(uri), null));
      assertEquals("Polaris's URI must not have a query or fragment", refused.getMessage());
    }
    for (String uri :
        List.of(
            "polaris.example.com",
            "ftp://polaris.example.com",
            "https:///no-host",
            "https://user:secret@polaris.example.com")) {
      IllegalArgumentException refused =
          assertThrows(
              IllegalArgumentException.class, () -> new PolarisClient(URI.create(uri), null));
      assertEquals(
          "Polaris's URI must be an absolute http or https URL with a host and no user info",
          refused.getMessage(),
          uri);
    }
    for (String realm : List.of("acme\r\nX-Injected: 1", "my realm", "réalm")) {
      IllegalArgumentException refused =
          assertThrows(
              IllegalArgumentException.class, () -> new PolarisClient(polaris.uri(), realm));
      assertEquals("Polaris's realm must be printable ASCII without spaces", refused.getMessage());
    }
  }

  @Test
  void printsATokenWithoutItsValue() {
    assertEquals(
        "AccessToken[redacted, expiresIn=PT1M]",
        new PolarisClient.AccessToken("live-token", Duration.ofMinutes(1)).toString());
  }
}
