package io.opensharing.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.opensharing.TestServer.Response;
import io.opensharing.http.ErrorCodes;
import org.junit.jupiter.api.Test;

class ProtocolVolumesTest extends ProtocolApiSupport {

  @Test
  void listsAndGetsGrantedVolumes() {
    createShare("volume-share");
    addObject("volume-share", "VOLUME", "main.sales.landing", "sales.landing");
    addObject("volume-share", "VOLUME", "main.hr.documents", "hr.documents");
    addObject("volume-share", "TABLE", "main.sales.orders", "sales.orders");
    addObject("volume-share", "TABLE", "main.hr.employees", "tables.employees");
    String bearer = createAndActivateRecipient("volume-partner");
    grant("volume-share", "volume-partner");

    // Share and schema lookups are case-insensitive, and tables are left out.
    Response list = server.get(PROTOCOL + "/shares/VOLUME-SHARE/schemas/SALES/volumes", bearer);
    assertEquals(200, list.status());
    JsonNode items = list.body().path("items");
    assertEquals(1, items.size());
    JsonNode landing = items.path(0);
    assertEquals("landing", landing.path("name").asText());
    assertEquals("sales", landing.path("schema").asText());
    assertEquals("volume-share", landing.path("share").asText());
    assertTrue(landing.has("shareId"));
    assertEquals("main.sales.landing", landing.path("id").asText());
    assertEquals("s3://test/main.sales.landing/", landing.path("storageLocation").asText());
    assertTrue(list.body().path("nextPageToken").isMissingNode());

    // By schema and then name.
    JsonNode all = server.get(PROTOCOL + "/shares/volume-share/all-volumes", bearer).body();
    assertEquals(2, all.path("items").size());
    assertEquals("documents", all.path("items").path(0).path("name").asText());
    assertEquals("landing", all.path("items").path(1).path("name").asText());

    Response volume =
        server.get(PROTOCOL + "/shares/volume-share/schemas/Sales/volumes/Landing", bearer);
    assertEquals(200, volume.status());
    assertEquals(landing, volume.body());

    // A schema holding only tables exists, but has no volumes.
    Response tablesOnly =
        server.get(PROTOCOL + "/shares/volume-share/schemas/tables/volumes", bearer);
    assertEquals(200, tablesOnly.status());
    assertEquals(0, tablesOnly.body().path("items").size());
    assertNotFound(server.get(PROTOCOL + "/shares/volume-share/schemas/missing/volumes", bearer));
    assertNotFound(
        server.get(PROTOCOL + "/shares/volume-share/schemas/sales/volumes/orders", bearer));
    assertNotFound(
        server.get(PROTOCOL + "/shares/volume-share/schemas/sales/volumes/missing", bearer));

    // An ungranted share is reported as missing.
    createShare("hidden-volumes");
    addObject("hidden-volumes", "VOLUME", "main.sales.landing", "sales.landing");
    assertNotFound(server.get(PROTOCOL + "/shares/hidden-volumes/all-volumes", bearer));
    assertNotFound(
        server.get(PROTOCOL + "/shares/hidden-volumes/schemas/sales/volumes/landing", bearer));
  }

  @Test
  void paginatesVolumes() {
    createShare("paged-volumes");
    addObject("paged-volumes", "VOLUME", "main.sales.landing", "raw.a");
    addObject("paged-volumes", "VOLUME", "main.hr.documents", "raw.b");
    String bearer = createAndActivateRecipient("volume-paged");
    grant("paged-volumes", "volume-paged");

    for (String volumes :
        new String[] {
          PROTOCOL + "/shares/paged-volumes/schemas/raw/volumes",
          PROTOCOL + "/shares/paged-volumes/all-volumes"
        }) {
      Response first = server.get(page(volumes, 1, null), bearer);
      assertEquals(200, first.status());
      assertEquals(1, first.body().path("items").size());
      assertEquals("a", first.body().path("items").path(0).path("name").asText());
      String pageToken = first.body().path("nextPageToken").asText();
      assertFalse(pageToken.isEmpty());
      Response second = server.get(page(volumes, 1, pageToken), bearer);
      assertEquals(1, second.body().path("items").size());
      assertEquals("b", second.body().path("items").path(0).path("name").asText());
      assertTrue(second.body().path("nextPageToken").isMissingNode());

      // A page size of 0 returns no volumes, but a token to resume from.
      Response zero = server.get(page(volumes, 0, null), bearer);
      assertEquals(0, zero.body().path("items").size());
      assertFalse(zero.body().path("nextPageToken").isMissingNode());
    }
  }

  @Test
  void vendsTemporaryCredentialsForAGrantedVolume() {
    createShare("volume-creds");
    addObject("volume-creds", "VOLUME", "main.sales.landing", "sales.landing");
    addObject("volume-creds", "TABLE", "main.sales.orders", "sales.orders");
    String bearer = createAndActivateRecipient("volume-creds-partner");
    grant("volume-creds", "volume-creds-partner");

    // Unwrapped, with the storage location the credentials are for, and any body is ignored.
    for (String body : new String[] {null, "{}", "{"}) {
      Response minted = server.post(credentials("VOLUME-CREDS", "SALES", "LANDING"), bearer, body);
      assertEquals(200, minted.status());
      JsonNode credentials = minted.body();
      assertTrue(credentials.path("credentials").isMissingNode());
      assertEquals("s3://test/main.sales.landing/", credentials.path("location").asText());
      JsonNode aws = credentials.path("awsTempCredentials");
      assertTrue(aws.path("accessKeyId").asText().startsWith("ASIA"));
      assertTrue(aws.has("secretAccessKey"));
      assertTrue(aws.has("sessionToken"));
      assertTrue(credentials.path("azureUserDelegationSas").isMissingNode());
      assertTrue(credentials.path("expirationTime").asLong() > 0);
    }

    // A table under the same schema is not a volume.
    assertNotFound(server.post(credentials("volume-creds", "sales", "orders"), bearer, null));
    createShare("hidden-volume-creds");
    addObject("hidden-volume-creds", "VOLUME", "main.sales.landing", "sales.landing");
    assertNotFound(
        server.post(credentials("hidden-volume-creds", "sales", "landing"), bearer, null));
  }

  @Test
  void listsSharedVolumesWithoutCallingTheCatalogButGetReportsThemMissing() {
    createShare("stale-volumes");
    addObject("stale-volumes", "VOLUME", "main.sales.landing", "sales.landing");
    addObject("stale-volumes", "VOLUME", "main.hr.documents", "sales.documents");
    String bearer = createAndActivateRecipient("stale-volumes-partner");
    grant("stale-volumes", "stale-volumes-partner");

    replaceInCatalog("stale-volumes", "main.sales.landing");
    dropFromCatalog("stale-volumes", "main.hr.documents");
    // Listing serves both from what the share recorded.
    JsonNode listed =
        server.get(PROTOCOL + "/shares/stale-volumes/schemas/sales/volumes", bearer).body();
    assertEquals(2, listed.path("items").size());
    assertEquals("replaced-id", listed.path("items").path(1).path("id").asText());

    // Get Volume and credentials resolve each in the catalog and report both as missing.
    String volumes = PROTOCOL + "/shares/stale-volumes/schemas/sales/volumes/";
    assertNotFound(
        server.get(volumes + "landing", bearer),
        "volume 'sales.landing' does not exist in share 'stale-volumes'");
    assertNotFound(
        server.get(volumes + "documents", bearer),
        "volume 'sales.documents' does not exist in share 'stale-volumes'");
    assertNotFound(
        server.post(credentials("stale-volumes", "sales", "landing"), bearer, null),
        "volume 'sales.landing' does not exist in share 'stale-volumes'");
  }

  private static String credentials(String share, String schema, String volume) {
    return PROTOCOL
        + "/shares/"
        + share
        + "/schemas/"
        + schema
        + "/volumes/"
        + volume
        + "/temporary-volume-credentials";
  }

  private static void assertNotFound(Response response) {
    assertEquals(404, response.status());
    assertEquals(ErrorCodes.RESOURCE_DOES_NOT_EXIST, response.errorCode());
  }

  private static void assertNotFound(Response response, String message) {
    assertNotFound(response);
    assertEquals(message, response.body().path("message").asText());
  }
}
