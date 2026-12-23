package io.opensharing.client;

import java.util.List;
import java.util.Objects;

public record Page<T>(List<T> items, String nextPageToken) {
  public Page {
    if (items == null || items.stream().anyMatch(Objects::isNull)) {
      throw new OpenSharingException(
          "INVALID_ARGUMENT",
          "items must be non-null and contain no null elements.",
          "items",
          null,
          null);
    }
    items = List.copyOf(items);
  }
}
