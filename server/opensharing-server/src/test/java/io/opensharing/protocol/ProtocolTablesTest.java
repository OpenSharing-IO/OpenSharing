package io.opensharing.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.linecorp.armeria.common.MediaType;
import io.opensharing.TestServer.Response;
import io.opensharing.http.ErrorCodes;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ProtocolTablesTest extends ProtocolApiSupport {

  @Test
  void listsGrantedTablesInASchema() {
    createShare("table-share");
    addObject("table-share", "TABLE", "main.sales.orders", "sales.orders");
    addObject("table-share", "TABLE", "main.sales.customers", "sales.customers");
    addObject("table-share", "TABLE", "main.ops.people", "ops.people");
    String bearer = createAndActivateRecipient("table-partner");
    grant("table-share", "table-partner");

    // Share and schema lookups are case-insensitive.
    Response list = server.get(PROTOCOL + "/shares/TABLE-SHARE/schemas/SALES/tables", bearer);
    assertEquals(200, list.status());
    assertJsonUtf8(list);
    JsonNode items = list.body().path("items");
    assertEquals(2, items.size());
    JsonNode customers = items.path(0);
    assertEquals("customers", customers.path("name").asText());
    assertEquals("sales", customers.path("schema").asText());
    assertEquals("table-share", customers.path("share").asText());
    assertTrue(customers.has("shareId"));
    assertEquals("main.sales.customers", customers.path("id").asText());
    assertEquals("s3://test/main.sales.customers/", customers.path("location").asText());
    assertEquals("url", customers.path("accessModes").path(0).asText());
    assertEquals("dir", customers.path("accessModes").path(1).asText());
    // Each listed table says its format.
    assertEquals(1, customers.path("format").size());
    assertEquals("delta", customers.path("format").path(0).asText());
    assertEquals("orders", items.path(1).path("name").asText());
    assertTrue(list.body().path("nextPageToken").isMissingNode());

    Response missing = server.get(PROTOCOL + "/shares/table-share/schemas/missing/tables", bearer);
    assertEquals(404, missing.status());
    assertEquals(ErrorCodes.RESOURCE_DOES_NOT_EXIST, missing.errorCode());

    // An ungranted share is reported as missing.
    createShare("hidden-tables");
    addObject("hidden-tables", "TABLE", "main.sales.orders", "sales.orders");
    Response hidden = server.get(PROTOCOL + "/shares/hidden-tables/schemas/sales/tables", bearer);
    assertEquals(404, hidden.status());
    assertEquals(ErrorCodes.RESOURCE_DOES_NOT_EXIST, hidden.errorCode());
  }

  @Test
  void givesEveryDeltaTableUrlAndDirAccess() {
    createShare("subtype-tables");
    addObject("subtype-tables", "TABLE", "main.finance.ledger", "finance.ledger");
    String bearer = createAndActivateRecipient("subtype-tables-partner");
    grant("subtype-tables", "subtype-tables-partner");

    // The catalog reports no subtype for this table.
    Response list = server.get(PROTOCOL + "/shares/subtype-tables/schemas/finance/tables", bearer);
    assertEquals(200, list.status());
    JsonNode accessModes = list.body().path("items").path(0).path("accessModes");
    assertEquals(2, accessModes.size());
    assertEquals("url", accessModes.path(0).asText());
    assertEquals("dir", accessModes.path(1).asText());
  }

  /** Listing says which tables are Iceberg, so a client needs no Get Table call to tell. */
  @Test
  void listsEachTablesFormatAndIcebergTablesAsDirOnly() {
    // Share a Delta table and an Iceberg table under one schema.
    createShare("format-tables");
    addObject("format-tables", "TABLE", "main.sales.orders", "mixed.orders");
    addObject("format-tables", "TABLE", "main.lake.trips", "mixed.trips");
    String bearer = createAndActivateRecipient("format-tables-partner");
    grant("format-tables", "format-tables-partner");

    // List Tables and List All Tables give the same answer.
    String share = "/shares/format-tables";
    for (String listing : new String[] {share + "/schemas/mixed/tables", share + "/all-tables"}) {
      Response list = server.get(PROTOCOL + listing, bearer);
      assertEquals(200, list.status());
      JsonNode items = list.body().path("items");
      assertEquals(2, items.size());
      // The Delta table's format is delta.
      JsonNode orders = items.path(0);
      assertEquals("orders", orders.path("name").asText());
      assertEquals(1, orders.path("format").size());
      assertEquals("delta", orders.path("format").path(0).asText());
      // The Iceberg table's format is iceberg, with its location and dir access only.
      JsonNode trips = items.path(1);
      assertEquals("trips", trips.path("name").asText());
      assertEquals(1, trips.path("format").size());
      assertEquals("iceberg", trips.path("format").path(0).asText());
      assertEquals("s3://test/main.lake.trips/", trips.path("location").asText());
      assertEquals(1, trips.path("accessModes").size());
      assertEquals("dir", trips.path("accessModes").path(0).asText());
    }
  }

  @Test
  void paginatesTablesInASchema() {
    createShare("paged-tables");
    addObject("paged-tables", "TABLE", "main.sales.table1", "sales.a");
    addObject("paged-tables", "TABLE", "main.sales.orders", "sales.b");
    String bearer = createAndActivateRecipient("table-paged");
    grant("paged-tables", "table-paged");

    String tables = PROTOCOL + "/shares/paged-tables/schemas/sales/tables";
    Response first = server.get(page(tables, 1, null), bearer);
    assertEquals(200, first.status());
    assertEquals(1, first.body().path("items").size());
    assertEquals("a", first.body().path("items").path(0).path("name").asText());
    String pageToken = first.body().path("nextPageToken").asText();
    assertFalse(pageToken.isEmpty());
    Response second = server.get(page(tables, 1, pageToken), bearer);
    assertEquals(200, second.status());
    assertEquals(1, second.body().path("items").size());
    assertEquals("b", second.body().path("items").path(0).path("name").asText());
    assertTrue(second.body().path("nextPageToken").isMissingNode());

    // A page size of 0 returns no tables, but a token to resume from.
    Response zero = server.get(page(tables, 0, null), bearer);
    assertEquals(0, zero.body().path("items").size());
    assertFalse(zero.body().path("nextPageToken").isMissingNode());
  }

  @Test
  void listsAllTablesInAGrantedShare() {
    createShare("all-tables");
    addObject("all-tables", "TABLE", "main.sales.orders", "sales.orders");
    addObject("all-tables", "TABLE", "main.hr.salaries", "hr.salaries");
    addObject("all-tables", "TABLE", "main.hr.employees", "hr.employees");
    createShare("empty-tables");
    String bearer = createAndActivateRecipient("all-tables-partner");
    grant("all-tables", "all-tables-partner");
    grant("empty-tables", "all-tables-partner");

    // By schema and then name.
    String all = PROTOCOL + "/shares/all-tables/all-tables";
    Response list = server.get(PROTOCOL + "/shares/ALL-TABLES/all-tables", bearer);
    assertEquals(200, list.status());
    assertJsonUtf8(list);
    JsonNode items = list.body().path("items");
    assertEquals(3, items.size());
    assertEquals("hr", items.path(0).path("schema").asText());
    assertEquals("employees", items.path(0).path("name").asText());
    assertEquals("hr", items.path(1).path("schema").asText());
    assertEquals("salaries", items.path(1).path("name").asText());
    assertEquals("sales", items.path(2).path("schema").asText());
    assertEquals("orders", items.path(2).path("name").asText());
    assertTrue(list.body().path("nextPageToken").isMissingNode());

    Response first = server.get(page(all, 1, null), bearer);
    assertEquals(200, first.status());
    assertEquals(1, first.body().path("items").size());
    assertEquals("employees", first.body().path("items").path(0).path("name").asText());
    String pageToken = first.body().path("nextPageToken").asText();
    assertFalse(pageToken.isEmpty());
    Response second = server.get(page(all, 2, pageToken), bearer);
    assertEquals(200, second.status());
    JsonNode rest = second.body().path("items");
    assertEquals(2, rest.size());
    assertEquals("salaries", rest.path(0).path("name").asText());
    assertEquals("orders", rest.path(1).path("name").asText());
    assertTrue(second.body().path("nextPageToken").isMissingNode());

    Response empty = server.get(PROTOCOL + "/shares/empty-tables/all-tables", bearer);
    assertEquals(200, empty.status());
    assertEquals(0, empty.body().path("items").size());
    assertTrue(empty.body().path("nextPageToken").isMissingNode());
    Response missing = server.get(PROTOCOL + "/shares/missing/all-tables", bearer);
    assertEquals(404, missing.status());
    assertEquals(ErrorCodes.RESOURCE_DOES_NOT_EXIST, missing.errorCode());
  }

  @Test
  void keepsVolumesOutOfTheTableEndpoints() {
    createShare("mixed-share");
    addObject("mixed-share", "TABLE", "main.sales.orders", "sales.orders");
    addObject("mixed-share", "VOLUME", "main.sales.landing", "sales.orders");
    createShare("volume-share");
    addObject("volume-share", "VOLUME", "main.sales.landing", "raw.landing");
    String bearer = createAndActivateRecipient("mixed-partner");
    grant("mixed-share", "mixed-partner");
    grant("volume-share", "mixed-partner");

    JsonNode inSchema =
        server.get(PROTOCOL + "/shares/mixed-share/schemas/sales/tables", bearer).body();
    assertEquals(1, inSchema.path("items").size());
    assertEquals(
        "s3://test/main.sales.orders/", inSchema.path("items").path(0).path("location").asText());
    JsonNode all = server.get(PROTOCOL + "/shares/mixed-share/all-tables", bearer).body();
    assertEquals(1, all.path("items").size());
    assertEquals("orders", all.path("items").path(0).path("name").asText());
    Response table =
        server.get(PROTOCOL + "/shares/mixed-share/schemas/sales/tables/orders", bearer);
    assertEquals(200, table.status());
    assertEquals("main.sales.orders", table.body().path("id").asText());

    // A schema holding only volumes exists, but has no tables.
    JsonNode schemas = server.get(PROTOCOL + "/shares/volume-share/schemas", bearer).body();
    assertEquals("raw", schemas.path("items").path(0).path("name").asText());
    Response volumesOnly =
        server.get(PROTOCOL + "/shares/volume-share/schemas/raw/tables", bearer);
    assertEquals(200, volumesOnly.status());
    assertEquals(0, volumesOnly.body().path("items").size());
    JsonNode noTables = server.get(PROTOCOL + "/shares/volume-share/all-tables", bearer).body();
    assertEquals(0, noTables.path("items").size());
    Response volumeAsTable =
        server.get(PROTOCOL + "/shares/volume-share/schemas/raw/tables/landing", bearer);
    assertEquals(404, volumeAsTable.status());
    assertEquals(ErrorCodes.RESOURCE_DOES_NOT_EXIST, volumeAsTable.errorCode());
  }

  /** The protocol serves its bodies as {@code application/json} in UTF-8. */
  private static void assertJsonUtf8(Response response) {
    MediaType contentType = response.headers().contentType();
    assertTrue(contentType.is(MediaType.JSON), contentType.toString());
    assertEquals(StandardCharsets.UTF_8, contentType.charset());
  }
}
