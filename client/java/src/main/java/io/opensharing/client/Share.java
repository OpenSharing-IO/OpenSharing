package io.opensharing.client;

import java.util.Map;

public record Share(
    String name, String id, String displayName, String comment, Map<String, String> properties) {
  public Share {
    properties = properties == null ? null : Map.copyOf(properties);
  }
}
