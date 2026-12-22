package io.opensharing.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ModelsTest {
  @Test
  void pageRequestRetainsZeroAndOpaqueToken() {
    PageRequest empty = PageRequest.builder().build();
    assertNull(empty.maxResults());
    assertNull(empty.pageToken());
    PageRequest request = PageRequest.builder().maxResults(0).pageToken("a+b /?&=").build();
    assertEquals(0, request.maxResults());
    assertEquals("a+b /?&=", request.pageToken());
  }

  @Test
  void builtPageRequestIsIndependentOfBuilderChanges() {
    PageRequest.Builder builder = PageRequest.builder().maxResults(0).pageToken("first");
    PageRequest first = builder.build();
    PageRequest second = builder.maxResults(100).pageToken("second").build();
    assertEquals(new PageRequest(0, "first"), first);
    assertEquals(new PageRequest(100, "second"), second);
  }

  @Test
  void shareRetainsMetadataAndDistinguishesAbsentFromEmptyProperties() {
    Share share =
        new Share("name", "opaque-id", "Display Δ", "comment", Map.of("team", "research"));
    assertEquals("name", share.name());
    assertEquals("opaque-id", share.id());
    assertEquals("Display Δ", share.displayName());
    assertEquals("comment", share.comment());
    assertEquals(Map.of("team", "research"), share.properties());
    Share minimal = new Share("minimal", null, null, null, null);
    assertNull(minimal.id());
    assertNull(minimal.displayName());
    assertNull(minimal.comment());
    assertNull(minimal.properties());
    Share empty = new Share("empty", null, null, null, Map.of());
    assertNotNull(empty.properties());
    assertTrue(empty.properties().isEmpty());
    assertThrows(UnsupportedOperationException.class, () -> empty.properties().put("key", "value"));
  }

  @Test
  void collectionsAreImmutableSnapshots() {
    Map<String, String> properties = new HashMap<>(Map.of("team", "research"));
    Share share = new Share("first", null, null, null, properties);
    List<Share> items = new ArrayList<>(List.of(share));
    Page<Share> page = new Page<>(items, "a+b /?&=");
    properties.put("team", "changed");
    properties.put("new", "value");
    items.add(new Share("second", null, null, null, null));

    assertEquals(List.of(share), page.items());
    assertEquals("a+b /?&=", page.nextPageToken());
    assertEquals(Map.of("team", "research"), share.properties());
    assertThrows(
        UnsupportedOperationException.class, () -> share.properties().put("team", "changed"));
    assertThrows(UnsupportedOperationException.class, () -> page.items().clear());
  }

  @Test
  void emptyPageRetainsContinuationToken() {
    Page<Share> page = new Page<>(List.of(), "next");
    assertEquals(List.of(), page.items());
    assertEquals("next", page.nextPageToken());
    assertNull(new Page<Share>(List.of(), null).nextPageToken());
  }
}
