package io.opensharing.client;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public record Share(
    String name, String id, String displayName, String comment, Map<String, String> properties) {
  public Share {
    if (properties != null) {
      properties = Collections.unmodifiableMap(new LinkedHashMap<>(properties));
    }
  }
}
