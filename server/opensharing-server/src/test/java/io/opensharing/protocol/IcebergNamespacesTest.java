package io.opensharing.protocol;

import static io.opensharing.protocol.IcebergConfigTest.ICEBERG;
import static io.opensharing.protocol.IcebergConfigTest.assertAdvertised;
import static io.opensharing.protocol.IcebergConfigTest.assertIcebergError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.opensharing.TestServer.Response;
import org.junit.jupiter.api.Test;

class IcebergNamespacesTest extends LocalIcebergTableSupport {

  @Test
  void listsTheSharesSchemasAsNamespaces() {
    // Share tables under two schemas, sales and hr.
    createShare("iceberg-ns");
    addObject("iceberg-ns", "TABLE", "main.sales.orders", "sales.orders");
    addObject("iceberg-ns", "TABLE", "main.sales.customers", "sales.customers");
    addObject("iceberg-ns", "TABLE", "main.hr.employees", "hr.employees");
    String bearer = createAndActivateRecipient("iceberg-ns-partner");
    grant("iceberg-ns", "iceberg-ns-partner");
    String namespaces = ICEBERG + "/v1/shares/ICEBERG-NS/namespaces";

    // All the share's schemas come back as one-level namespaces, by name.
    Response all = server.get(namespaces, bearer);
    assertEquals(200, all.status());
    JsonNode listed = all.body().path("namespaces");
    assertEquals(2, listed.size());
    assertEquals("hr", listed.path(0).path(0).asText());
    assertEquals(1, listed.path(0).size());
    assertEquals("sales", listed.path(1).path(0).asText());
    assertTrue(all.body().path("next-page-token").isNull());

    // With pageSize=1 and an empty pageToken, the first page has hr and a token for the next.
    Response first = server.get(namespaces + "?pageSize=1&pageToken=", bearer);
    assertEquals("hr", first.body().path("namespaces").path(0).path(0).asText());
    String token = first.body().path("next-page-token").asText();
    // The token's page has sales, and no further token.
    Response second = server.get(namespaces + "?pageSize=1&pageToken=" + token, bearer);
    assertEquals("sales", second.body().path("namespaces").path(0).path(0).asText());
    assertTrue(second.body().path("next-page-token").isNull());
  }

  /** A share's namespaces are one level deep, so none has namespaces under it. */
  @Test
  void listsNoNamespacesUnderAParent() {
    // Share a table under the schema sales.
    createShare("iceberg-ns-parent");
    addObject("iceberg-ns-parent", "TABLE", "main.sales.orders", "sales.orders");
    String bearer = createAndActivateRecipient("iceberg-ns-parent-partner");
    grant("iceberg-ns-parent", "iceberg-ns-parent-partner");
    String namespaces = ICEBERG + "/v1/shares/iceberg-ns-parent/namespaces";

    // Under a schema of the share, matched case-insensitively, there are no namespaces.
    Response under = server.get(namespaces + "?parent=SALES", bearer);
    assertEquals(200, under.status());
    assertTrue(under.body().path("namespaces").isArray());
    assertEquals(0, under.body().path("namespaces").size());
    assertTrue(under.body().path("next-page-token").isNull());

    // A parent the share has no schema for does not exist.
    assertIcebergError(
        server.get(namespaces + "?parent=hr", bearer), 404, "NoSuchNamespaceException");
    // Nor does a parent of two levels, which Iceberg joins with the unit separator.
    assertIcebergError(
        server.get(namespaces + "?parent=sales%1Forders", bearer),
        404,
        "NoSuchNamespaceException");
  }

  /** Without a pageToken a request gets every namespace, whatever its pageSize. */
  @Test
  void returnsEveryNamespaceWhenNoPageTokenIsGiven() {
    // Share tables under two schemas, so a pageSize of 1 would split them.
    createShare("iceberg-ns-all");
    addObject("iceberg-ns-all", "TABLE", "main.sales.orders", "sales.orders");
    addObject("iceberg-ns-all", "TABLE", "main.hr.employees", "hr.employees");
    // Activate a recipient for the share.
    String bearer = createAndActivateRecipient("iceberg-ns-all-partner");
    // Grant access to the share.
    grant("iceberg-ns-all", "iceberg-ns-all-partner");

    // Ask for a page of one namespace without a pageToken.
    Response response =
        server.get(ICEBERG + "/v1/shares/iceberg-ns-all/namespaces?pageSize=1", bearer);

    // Both namespaces come back at once.
    assertEquals(200, response.status());
    assertEquals(2, response.body().path("namespaces").size());
    // The response is the last, so its next-page-token is null rather than missing.
    assertTrue(response.body().path("next-page-token").isNull());
  }

  /** A share the recipient holds no SELECT on has no namespaces it can see. */
  @Test
  void reportsAnUngrantedShareAsNoSuchNamespace() {
    // A share the recipient is not granted.
    createShare("iceberg-ns-hidden");
    addObject("iceberg-ns-hidden", "TABLE", "main.sales.orders", "sales.orders");
    String bearer = createAndActivateRecipient("iceberg-ns-stranger");

    // Listing its namespaces finds none.
    assertIcebergError(
        server.get(ICEBERG + "/v1/shares/iceberg-ns-hidden/namespaces", bearer),
        404,
        "NoSuchNamespaceException");
    // Nor does listing under one of its schemas.
    assertIcebergError(
        server.get(ICEBERG + "/v1/shares/iceberg-ns-hidden/namespaces?parent=sales", bearer),
        404,
        "NoSuchNamespaceException");
  }

  @Test
  void loadsANamespaceAndReportsMissingOnesAsNoSuchNamespace() {
    // Share one schema, sales, with a recipient, and another share it is not granted.
    createShare("iceberg-ns-load");
    addObject("iceberg-ns-load", "TABLE", "main.sales.orders", "sales.orders");
    createShare("iceberg-ns-load-hidden");
    addObject("iceberg-ns-load-hidden", "TABLE", "main.sales.orders", "sales.orders");
    String bearer = createAndActivateRecipient("iceberg-ns-load-partner");
    grant("iceberg-ns-load", "iceberg-ns-load-partner");
    String namespaces = ICEBERG + "/v1/shares/iceberg-ns-load/namespaces/";

    // The schema loads, looked up case-insensitively, as a one-level namespace.
    Response loaded = server.get(namespaces + "SALES", bearer);
    assertEquals(200, loaded.status());
    assertEquals("sales", loaded.body().path("namespace").path(0).asText());
    assertTrue(loaded.body().path("properties").isObject());

    // A schema the share doesn't have is a missing namespace.
    assertIcebergError(server.get(namespaces + "missing", bearer), 404, "NoSuchNamespaceException");
    // Iceberg joins a nested namespace's levels with the unit separator; none exists.
    assertIcebergError(
        server.get(namespaces + "sales%1Forders", bearer), 404, "NoSuchNamespaceException");
    // A share the recipient holds no SELECT on has no namespaces it can see.
    assertIcebergError(
        server.get(ICEBERG + "/v1/shares/iceberg-ns-load-hidden/namespaces/sales", bearer),
        404,
        "NoSuchNamespaceException");
  }

  @Test
  void configListsTheNamespaceEndpoints() {
    // Grant a recipient SELECT on a share.
    createShare("iceberg-ns-config");
    String bearer = createAndActivateRecipient("iceberg-ns-config-partner");
    grant("iceberg-ns-config", "iceberg-ns-config-partner");

    // getConfig lists listNamespaces and loadNamespaceMetadata.
    JsonNode endpoints =
        server.get(ICEBERG + "/v1/config?warehouse=iceberg-ns-config", bearer)
            .body()
            .path("endpoints");
    assertAdvertised(endpoints, "GET /v1/{prefix}/namespaces");
    assertAdvertised(endpoints, "GET /v1/{prefix}/namespaces/{namespace}");
  }

  @Test
  void rejectsNonPositivePageSizes() {
    // Create a share whose namespaces the recipient may list.
    createShare("iceberg-ns-page-size");
    // Activate its recipient.
    String bearer = createAndActivateRecipient("iceberg-ns-page-size-partner");
    // Grant access to the share.
    grant("iceberg-ns-page-size", "iceberg-ns-page-size-partner");
    // Address the namespace listing endpoint.
    String namespaces = ICEBERG + "/v1/shares/iceberg-ns-page-size/namespaces";

    // A zero-sized page cannot advance the client's pagination.
    assertIcebergError(
        server.get(namespaces + "?pageSize=0", bearer), 400, "BadRequestException");
    // Negative sizes are invalid as well.
    assertIcebergError(
        server.get(namespaces + "?pageSize=-1", bearer), 400, "BadRequestException");
  }
}
