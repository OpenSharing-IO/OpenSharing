package io.opensharing.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ModelsTest {
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void collectionsAreOrderedImmutableSnapshots(boolean emptyProperties) {
    var properties = new LinkedHashMap<String, String>();
    if (!emptyProperties) {
      properties.put("z", "last alphabetically");
      properties.put("a", "first alphabetically");
      properties.put("m", "middle");
    }
    var expected = new LinkedHashMap<>(properties);
    Share share = new Share("first", null, null, null, properties);
    var items = new ArrayList<>(List.of(share));
    Page<Share> page = new Page<>(items, null);
    properties.put("z", "changed");
    properties.put("new", "value");
    items.add(new Share("second", null, null, null, null));

    assertEquals(List.of(share), page.items());
    assertEquals(expected, share.properties());
    assertEquals(new ArrayList<>(expected.keySet()), new ArrayList<>(share.properties().keySet()));
    assertThrows(
        UnsupportedOperationException.class, () -> share.properties().put("z", "changed"));
    assertThrows(UnsupportedOperationException.class, () -> page.items().clear());
  }
}
