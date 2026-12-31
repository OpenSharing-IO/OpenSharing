package io.opensharing.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.opensharing.TestServer;
import io.opensharing.TestServer.Response;
import io.opensharing.catalog.Asset;
import io.opensharing.catalog.AssetPage;
import io.opensharing.catalog.CatalogConnector;
import io.opensharing.catalog.CredentialRequest;
import io.opensharing.catalog.ResolveOptions;
import io.opensharing.catalog.ResolvedAsset;
import io.opensharing.catalog.StorageCredentials;
import io.opensharing.exception.CatalogException;
import io.opensharing.http.ErrorCodes;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Ownership transfers through a catalog whose admin check fails, as a remote catalog's can. Only a
 * transfer reads the admin flag, so only a transfer runs the check, and it fails with the catalog's
 * error and changes nothing, while every other request is served.
 */
class FailingAdminCheckTest {

  private static final String SHARES = "/api/1.0/opensharing/provider/shares";
  private static final String RECIPIENTS = "/api/1.0/opensharing/provider/recipients";
  private static final AtomicInteger checks = new AtomicInteger();

  private static TestServer server;

  @BeforeAll
  static void startServer() {
    // The shipped catalog config, in which alice is the admin, behind a failing admin check.
    server = TestServer.start(new Properties(), FailingAdminCheck::new);
  }

  @AfterAll
  static void stopServer() {
    server.close();
  }

  @Test
  void failsATransferWithTheCatalogsErrorAndServesEverythingElse() {
    assertEquals(201, server.post(SHARES, "bob-token", "{\"name\":\"kept\"}").status());
    Response recipient =
        server.post(
            RECIPIENTS,
            "bob-token",
            "{\"name\":\"kept\",\"authenticationType\":\"TOKEN\",\"tokenExpirationDays\":30}");
    assertEquals(201, recipient.status(), () -> recipient.body().toString());
    assertEquals(200, server.patch(SHARES + "/kept", "bob-token", "{\"comment\":\"v2\"}").status());
    assertEquals(200, server.get(SHARES, "alice-token").status());
    assertEquals(200, server.get(RECIPIENTS + "/kept", "bob-token").status());
    assertEquals(0, checks.get());

    for (String path : List.of(SHARES + "/kept", RECIPIENTS + "/kept")) {
      Response transfer = server.patch(path, "alice-token", "{\"ownerId\":\"catalog-carol-id\"}");
      assertEquals(502, transfer.status(), path);
      assertEquals(ErrorCodes.CATALOG_ERROR, transfer.errorCode(), path);
      Response kept = server.get(path, "bob-token");
      assertEquals(200, kept.status(), path);
      assertEquals("catalog-bob-id", kept.body().path("ownerId").asText(), path);
    }
    assertEquals(2, checks.get());
  }

  /** The configured catalog, with an admin check that fails each time it runs. */
  private static final class FailingAdminCheck implements CatalogConnector {

    private final CatalogConnector catalog;

    FailingAdminCheck(CatalogConnector catalog) {
      this.catalog = catalog;
    }

    @Override
    public String name() {
      return catalog.name();
    }

    @Override
    public ResolvedAsset resolveAsset(Asset asset, ResolveOptions options, AuthContext auth) {
      return catalog.resolveAsset(asset, options, auth);
    }

    @Override
    public AssetPage listChildren(
        Asset parent, int maxResults, String pageToken, AuthContext auth) {
      return catalog.listChildren(parent, maxResults, pageToken, auth);
    }

    @Override
    public List<StorageCredentials> getStorageCredentials(
        CredentialRequest request, AuthContext auth) {
      return catalog.getStorageCredentials(request, auth);
    }

    @Override
    public UserContext authorize(AuthContext auth, Privilege privilege) {
      UserContext user = catalog.authorize(auth, privilege);
      return UserContext.withAdminCheck(
          user.userId(),
          user.userAuthToken(),
          user.userName(),
          () -> {
            checks.incrementAndGet();
            throw new CatalogException("the catalog failed to check for an admin");
          });
    }
  }
}
