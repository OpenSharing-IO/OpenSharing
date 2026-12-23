package io.opensharing.client;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public record Share(
    String name, String id, String displayName, String comment, Map<String, String> properties) {
  public Share {
    if (properties != null) {
      var snapshot = new LinkedHashMap<>(properties);
      if (snapshot.entrySet().stream()
          .anyMatch(entry -> entry.getKey() == null || entry.getValue() == null)) {
        throw new OpenSharingException(
            "INVALID_ARGUMENT",
            "properties must not contain null keys or values.",
            "properties",
            null,
            null);
      }
      properties = Collections.unmodifiableMap(snapshot);
    }
  }
}
