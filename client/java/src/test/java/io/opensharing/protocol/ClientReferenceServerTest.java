package io.opensharing.protocol;

import static org.junit.jupiter.api.Assertions.*;

import io.opensharing.client.OpenSharingClient;
import io.opensharing.client.OpenSharingException;
import io.opensharing.client.PageRequest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClientReferenceServerTest extends ProtocolApiSupport {
  @TempDir Path directory;

  @Test
  void generatedProfileDiscoversGrantedSharesAndPaginates() throws Exception {
    for (String name : List.of("java-a", "java-b", "java-hidden")) {
      String body =
          """
          {"name":"%s","displayName":"Display %s","comment":"Shared data",
           "properties":{"team":"research","region":"EU"}}
          """
              .formatted(name, name);
      assertEquals(201, server.post(PROVIDER + "/shares", ALICE, body).status());
    }
    var profile = createAndActivateRecipientProfile("java-recipient");
    grant("java-a", "java-recipient");
    grant("java-b", "java-recipient");
    Path path = Files.writeString(directory.resolve("recipient.share"), profile.toString());
    try (OpenSharingClient client = OpenSharingClient.fromProfile(path)) {
      var empty = client.listShares(PageRequest.builder().maxResults(0).build());
      assertTrue(empty.items().isEmpty());
      assertNotNull(empty.nextPageToken());
      var first =
          client.listShares(
              PageRequest.builder().maxResults(1).pageToken(empty.nextPageToken()).build());
      var second =
          client.listShares(
              PageRequest.builder().maxResults(1).pageToken(first.nextPageToken()).build());
      assertEquals(
          List.of("java-a", "java-b"),
          List.of(first.items().get(0).name(), second.items().get(0).name()));
      assertNull(second.nextPageToken());
      assertNotNull(first.items().get(0).id());
      assertEquals("Display java-a", first.items().get(0).displayName());
      assertEquals("Shared data", first.items().get(0).comment());
      assertEquals(Map.of("team", "research", "region", "EU"), first.items().get(0).properties());
      OpenSharingException malformed =
          assertThrows(
              OpenSharingException.class,
              () -> client.listShares(PageRequest.builder().pageToken("not-a-token").build()));
      assertEquals("SERVER_ERROR", malformed.getCode());
      assertEquals(400, malformed.getHttpStatus());
      assertEquals("INVALID_PARAMETER_VALUE", malformed.getServerErrorCode());
    }
    ((com.fasterxml.jackson.databind.node.ObjectNode) profile)
        .put("bearerToken", "INVALID_TEST_TOKEN");
    Files.writeString(path, profile.toString());
    try (OpenSharingClient client = OpenSharingClient.fromProfile(path)) {
      OpenSharingException unauthorized =
          assertThrows(
              OpenSharingException.class, () -> client.listShares(PageRequest.builder().build()));
      assertEquals("SERVER_ERROR", unauthorized.getCode());
      assertEquals(401, unauthorized.getHttpStatus());
      assertEquals("UNAUTHENTICATED", unauthorized.getServerErrorCode());
    }
  }
}
