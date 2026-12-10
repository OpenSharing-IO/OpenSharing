package io.opensharing.share;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.opensharing.TestServer;
import io.opensharing.TestServer.Response;
import io.opensharing.http.ErrorCodes;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ShareAdminServiceTest {

  private static final String SHARES = "/api/1.0/opensharing/provider/shares";

  private static TestServer server;

  @BeforeAll
  static void startServer() {
    server = TestServer.start();
  }

  @AfterAll
  static void stopServer() {
    server.close();
  }

  @Test
  void requiresACatalogAuthorizedPrincipal() {
    // Missing bearer token is unauthenticated.
    Response missing = server.get(SHARES, null);
    assertEquals(401, missing.status());
    assertEquals(ErrorCodes.UNAUTHENTICATED, missing.errorCode());

    // A token the catalog does not know is unauthenticated, and names the Bearer scheme.
    Response unknown = server.get(SHARES, "nobody-token");
    assertEquals(401, unknown.status());
    assertEquals("Bearer", unknown.headers().get("WWW-Authenticate"));
    assertEquals(ErrorCodes.UNAUTHENTICATED, unknown.errorCode());
  }

  @Test
  void rejectsADuplicateShareNameInAnyCase() {
    // Owner creates a share.
    assertEquals(201, create("alice-token", "{\"name\":\"taxes\"}").status());

    // The same name in another case already exists, even for another caller.
    Response duplicate = create("bob-token", "{\"name\":\"TAXES\"}");
    assertEquals(409, duplicate.status());
    assertEquals(ErrorCodes.RESOURCE_ALREADY_EXISTS, duplicate.errorCode());
  }

  @Test
  void rejectsInvalidShareNames() {
    // Blank names fail request validation.
    assertInvalid(create("alice-token", "{\"name\":\"\"}"));

    // Names with a space or a forward slash are rejected.
    assertInvalid(create("alice-token", "{\"name\":\"bad name\"}"));
    assertInvalid(create("alice-token", "{\"name\":\"bad/name\"}"));
  }

  @Test
  void rejectsNullPropertyValues() {
    // Creating with a null property value is rejected.
    assertInvalid(create("alice-token", "{\"name\":\"nulls\",\"properties\":{\"team\":null}}"));

    // Updating with a null property value is rejected too.
    assertEquals(201, create("alice-token", "{\"name\":\"nulls\"}").status());
    assertInvalid(
        server.patch(SHARES + "/nulls", "alice-token", "{\"properties\":{\"team\":null}}"));
  }

  @Test
  void rejectsFieldsLongerThanTheirColumns() {
    // Every field at its column's length is stored.
    Response full =
        create(
            "alice-token",
            ("{\"name\":\"long\",\"displayName\":\"%s\",\"comment\":\"%s\","
                    + "\"properties\":{\"%s\":\"%s\"}}")
                .formatted("d".repeat(255), "c".repeat(65536), "k".repeat(255), "v".repeat(1000)));
    assertEquals(201, full.status());
    assertEquals(65536, full.body().path("comment").asText().length());

    // One character more is rejected on create.
    assertTooLong(
        create("alice-token", "{\"name\":\"longer\",\"displayName\":\"" + "d".repeat(256) + "\"}"),
        "displayName must not exceed 255 characters");
    assertTooLong(
        create("alice-token", "{\"name\":\"longer\",\"comment\":\"" + "c".repeat(65537) + "\"}"),
        "comment must not exceed 65536 characters");
    assertTooLong(
        create(
            "alice-token",
            "{\"name\":\"longer\",\"properties\":{\"" + "k".repeat(256) + "\":\"v\"}}"),
        "property key must not exceed 255 characters");
    assertTooLong(
        create(
            "alice-token",
            "{\"name\":\"longer\",\"properties\":{\"team\":\"" + "v".repeat(1001) + "\"}}"),
        "property 'team' must not exceed 1000 characters");

    // And on update, which leaves the share as it was.
    assertTooLong(
        patch("long", "{\"displayName\":\"" + "d".repeat(256) + "\"}"),
        "displayName must not exceed 255 characters");
    assertTooLong(
        patch("long", "{\"comment\":\"" + "c".repeat(65537) + "\"}"),
        "comment must not exceed 65536 characters");
    assertTooLong(
        patch("long", "{\"properties\":{\"team\":\"" + "v".repeat(1001) + "\"}}"),
        "property 'team' must not exceed 1000 characters");
    Response unchanged = server.get(SHARES + "/long", "alice-token");
    assertEquals(200, unchanged.status());
    assertEquals(255, unchanged.body().path("displayName").asText().length());
    assertEquals(65536, unchanged.body().path("comment").asText().length());
  }

  @Test
  void rejectsMoreThanFiftyProperties() {
    assertEquals(
        201,
        create("alice-token", "{\"name\":\"many\",\"properties\":" + properties(50) + "}")
            .status());

    assertTooLong(
        create("alice-token", "{\"name\":\"more\",\"properties\":" + properties(51) + "}"),
        "properties must not exceed 50 entries");
    assertTooLong(
        patch("many", "{\"properties\":" + properties(51) + "}"),
        "properties must not exceed 50 entries");
    Response unchanged = server.get(SHARES + "/many", "alice-token");
    assertEquals(200, unchanged.status());
    assertEquals(50, unchanged.body().path("properties").size());
  }

  @Test
  void updatesOnlyTheFieldsInTheBody() {
    // Owner creates a share with every field set.
    Response created =
        create(
            "alice-token",
            "{\"name\":\"travel\",\"displayName\":\"Travel\",\"comment\":\"v1\","
                + "\"properties\":{\"team\":\"finance\"}}");
    assertEquals(201, created.status());

    // Owner updates only the comment; the other fields are kept.
    Response updated = server.patch(SHARES + "/travel", "alice-token", "{\"comment\":\"v2\"}");
    assertEquals(200, updated.status());
    assertEquals("v2", updated.body().path("comment").asText());
    assertEquals("Travel", updated.body().path("displayName").asText());
    assertEquals("finance", updated.body().path("properties").path("team").asText());
  }

  @Test
  void onlyTheOwnerDeletesAShare() {
    // Owner creates a share.
    assertEquals(201, create("alice-token", "{\"name\":\"vendors\"}").status());

    // Non-owner cannot delete.
    Response denied = server.delete(SHARES + "/vendors", "bob-token");
    assertEquals(403, denied.status());
    assertEquals(ErrorCodes.PERMISSION_DENIED, denied.errorCode());

    // The share is still there.
    assertEquals(200, server.get(SHARES + "/vendors", "bob-token").status());
  }

  @Test
  void answersMissingSharesWithNotFound() {
    // Updating a missing share is 404.
    Response update = server.patch(SHARES + "/missing", "alice-token", "{\"comment\":\"x\"}");
    assertEquals(404, update.status());
    assertEquals(ErrorCodes.RESOURCE_DOES_NOT_EXIST, update.errorCode());

    // Deleting a missing share is 404.
    Response delete = server.delete(SHARES + "/missing", "alice-token");
    assertEquals(404, delete.status());
    assertEquals(ErrorCodes.RESOURCE_DOES_NOT_EXIST, delete.errorCode());
  }

  @Test
  void createsListsUpdatesAndDeletesAShare() {
    // Owner creates a share; name is persisted lowercase.
    Response created = create("alice-token", "{\"name\":\"Sales\",\"comment\":\"orders\"}");
    assertEquals(201, created.status());
    assertEquals("sales", created.body().path("name").asText());
    // Ids serialize as the lowercase UUID string recipients and hosts already parse.
    assertFalse(created.body().path("id").isMissingNode());
    assertUuid(created.body().path("id").asText());

    // Owner lists shares.
    Response list = server.get(SHARES, "alice-token");
    assertEquals(200, list.status());
    assertEquals(
        1,
        list.body().path("items").findValuesAsText("name").stream()
            .filter("sales"::equals)
            .count());

    // Get by name is case-insensitive and allowed for any catalog principal.
    Response fetched = server.get(SHARES + "/SALES", "bob-token");
    assertEquals(200, fetched.status());
    assertEquals("sales", fetched.body().path("name").asText());
    assertEquals("orders", fetched.body().path("comment").asText());
    assertTrue(fetched.body().path("objects").isMissingNode());

    // include_shared_data returns objects; none are shared yet.
    assertEquals(0, objects("sales").size());

    // Non-owner cannot update.
    Response stolen = server.patch(SHARES + "/sales", "bob-token", "{\"comment\":\"stolen\"}");
    assertEquals(403, stolen.status());
    assertEquals(ErrorCodes.PERMISSION_DENIED, stolen.errorCode());

    // Owner updates the comment and adds a table.
    Response updated =
        patch(
            "sales",
            """
            {
              "comment": "updated",
              "updates": [{
                "action": "ADD",
                "dataObject": {"name": "Main.Sales.Orders", "type": "TABLE"}
              }]
            }
            """);
    assertEquals(200, updated.status());
    assertEquals("updated", updated.body().path("comment").asText());

    // Default GET omits objects even after they are shared.
    assertTrue(server.get(SHARES + "/sales", "bob-token").body().path("objects").isMissingNode());

    // include_shared_data returns the added table under its default alias.
    JsonNode objects = objects("sales");
    assertEquals(1, objects.size());
    assertEquals("Main.Sales.Orders", objects.get(0).path("name").asText());
    assertEquals("TABLE", objects.get(0).path("type").asText());
    assertEquals("sales.orders", objects.get(0).path("sharedAs").asText());

    // Owner removes the table by sharedAs, in any case.
    assertOk(update("sales", "REMOVE", "{\"type\":\"TABLE\",\"sharedAs\":\"SALES.ORDERS\"}"));
    assertEquals(0, objects("sales").size());

    // Owner adds a table under an explicit alias, which is lowercased.
    assertOk(
        update(
            "sales",
            "ADD",
            "{\"name\":\"main.sales.orders\",\"type\":\"TABLE\",\"sharedAs\":\"Sales.Orders\"}"));
    assertEquals("sales.orders", objects("sales").get(0).path("sharedAs").asText());

    // Owner deletes the share and the objects in it.
    assertEquals(204, server.delete(SHARES + "/sales", "alice-token").status());

    // Deleted share is 404.
    Response deleted = server.get(SHARES + "/sales", "alice-token");
    assertEquals(404, deleted.status());
    assertEquals(ErrorCodes.RESOURCE_DOES_NOT_EXIST, deleted.errorCode());
  }

  @Test
  void rejectsUnsupportedAssetTypes() {
    createShare("edge-volume");
    Response unknown =
        update("edge-volume", "ADD", "{\"name\":\"main.sales.orders\",\"type\":\"MODEL\"}");
    assertInvalid(unknown);
    assertEquals(
        "updates[0].dataObject.type must be one of [TABLE, SCHEMA, VOLUME]",
        unknown.body().path("message").asText());

    // A share holds tables and volumes, not whole schemas.
    Response schema = update("edge-volume", "ADD", "{\"name\":\"main.sales\",\"type\":\"SCHEMA\"}");
    assertInvalid(schema);
    assertEquals(
        "dataObject.type must be TABLE or VOLUME", schema.body().path("message").asText());
  }

  @Test
  void rejectsTableNamesWithoutASchema() {
    // A TABLE name must include a schema segment.
    createShare("edge-nodot");
    assertInvalid(update("edge-nodot", "ADD", "{\"name\":\"Orders\",\"type\":\"TABLE\"}"));
  }

  @Test
  void rejectsDuplicateAliasAndSource() {
    // First ADD of the catalog table succeeds.
    createShare("edge-dup");
    String orders = "{\"name\":\"Main.Sales.Orders\",\"type\":\"TABLE\"}";
    assertOk(update("edge-dup", "ADD", orders));

    // The same catalog table cannot be added twice.
    assertConflict(update("edge-dup", "ADD", orders), ErrorCodes.RESOURCE_ALREADY_EXISTS);

    // The same catalog table under a different alias is still a duplicate source.
    assertConflict(
        update(
            "edge-dup",
            "ADD",
            "{\"name\":\"Main.Sales.Orders\",\"type\":\"TABLE\",\"sharedAs\":\"other.orders\"}"),
        ErrorCodes.RESOURCE_ALREADY_EXISTS);
  }

  @Test
  void sharesAVolumeAndATableUnderOneAlias() {
    createShare("edge-mixed");
    String table = "{\"name\":\"main.sales.orders\",\"type\":\"TABLE\"}";
    String volume =
        "{\"name\":\"main.sales.landing\",\"type\":\"VOLUME\","
            + "\"sharedAs\":\"sales.orders\"}";
    assertOk(update("edge-mixed", "ADD", table));
    assertOk(update("edge-mixed", "ADD", volume));
    assertConflict(update("edge-mixed", "ADD", volume), ErrorCodes.RESOURCE_ALREADY_EXISTS);

    JsonNode objects = objects("edge-mixed");
    assertEquals(2, objects.size());
    assertEquals(
        Set.of("TABLE", "VOLUME"),
        Set.of(objects.path(0).path("type").asText(), objects.path(1).path("type").asText()));

    // Removing by alias removes only the object of the given type.
    assertOk(
        update("edge-mixed", "REMOVE", "{\"type\":\"VOLUME\",\"sharedAs\":\"sales.orders\"}"));
    objects = objects("edge-mixed");
    assertEquals(1, objects.size());
    assertEquals("TABLE", objects.path(0).path("type").asText());
  }

  @Test
  void sharesATableAndAVolumeOfOneName() {
    createShare("edge-same-name");
    String table = "{\"name\":\"main.sales.orders\",\"type\":\"TABLE\"}";
    String volume =
        "{\"name\":\"main.sales.orders\",\"type\":\"VOLUME\","
            + "\"sharedAs\":\"raw.orders\"}";
    assertOk(update("edge-same-name", "ADD", table));
    assertOk(update("edge-same-name", "ADD", volume));
    assertConflict(
        update("edge-same-name", "ADD", volume.replace("raw.orders", "raw.exports")),
        ErrorCodes.RESOURCE_ALREADY_EXISTS);

    // Removing by name removes only the object of the given type.
    assertOk(
        update(
            "edge-same-name",
            "REMOVE",
            "{\"name\":\"main.sales.orders\",\"type\":\"VOLUME\"}"));
    JsonNode objects = objects("edge-same-name");
    assertEquals(1, objects.size());
    assertEquals("TABLE", objects.path(0).path("type").asText());
  }

  @Test
  void removeRequiresTypeAndAnExistingObject() {
    // ADD a table to remove later.
    createShare("edge-remove");
    String orders = "{\"name\":\"Main.Sales.Orders\",\"type\":\"TABLE\"}";
    assertOk(update("edge-remove", "ADD", orders));

    // REMOVE without a type is invalid.
    assertInvalid(update("edge-remove", "REMOVE", "{\"sharedAs\":\"sales.orders\"}"));

    // REMOVE of a missing alias is 404.
    Response missing =
        update("edge-remove", "REMOVE", "{\"type\":\"TABLE\",\"sharedAs\":\"missing.table\"}");
    assertEquals(404, missing.status());
    assertEquals(ErrorCodes.RESOURCE_DOES_NOT_EXIST, missing.errorCode());

    // REMOVE by catalog name succeeds.
    assertOk(update("edge-remove", "REMOVE", orders));
  }

  @Test
  void rejectsNullUpdates() {
    createShare("edge-null");
    Response response = patch("edge-null", "{\"updates\":[null]}");
    assertInvalid(response);
    assertEquals("updates must not contain null", response.body().path("message").asText());
  }

  private static Response create(String token, String body) {
    return server.post(SHARES, token, body);
  }

  private static String properties(int count) {
    return IntStream.range(0, count)
        .mapToObj(i -> "\"key" + i + "\":\"value\"")
        .collect(Collectors.joining(",", "{", "}"));
  }

  private static void createShare(String name) {
    assertEquals(201, create("alice-token", "{\"name\":\"" + name + "\"}").status());
  }

  private static Response patch(String share, String body) {
    return server.patch(SHARES + "/" + share, "alice-token", body);
  }

  // Applies a single object update as the owner.
  private static Response update(String share, String action, String dataObject) {
    return patch(
        share,
        "{\"updates\":[{\"action\":\"" + action + "\",\"dataObject\":" + dataObject + "}]}");
  }

  private static JsonNode objects(String share) {
    Response response = server.get(SHARES + "/" + share + "?include_shared_data=true", "bob-token");
    assertEquals(200, response.status());
    return response.body().path("objects");
  }

  private static void assertOk(Response response) {
    assertEquals(200, response.status(), () -> response.body().toString());
  }

  private static void assertConflict(Response response, String errorCode) {
    assertEquals(409, response.status());
    assertEquals(errorCode, response.errorCode());
  }

  private static void assertInvalid(Response response) {
    assertEquals(400, response.status());
    assertEquals(ErrorCodes.INVALID_PARAMETER_VALUE, response.errorCode());
  }

  private static void assertTooLong(Response response, String message) {
    assertInvalid(response);
    assertEquals(message, response.body().path("message").asText());
  }

  // toString of a parsed UUID is lowercase, so a round trip checks both format and case.
  private static void assertUuid(String id) {
    assertEquals(id, UUID.fromString(id).toString());
  }
}
