package io.opensharing.client;

import java.util.List;

/**
 * Shared table metadata; omitted optional fields remain {@code null}.
 * Readers use Delta for missing {@code format} and URL access for missing {@code accessModes}.
 */
public record Table(
    String name,
    String share,
    String schema,
    String location,
    String shareId,
    String id,
    List<String> auxiliaryLocations,
    List<String> accessModes,
    List<String> format)
    implements Asset {
  public Table {
    auxiliaryLocations = auxiliaryLocations == null ? null : List.copyOf(auxiliaryLocations);
    accessModes = accessModes == null ? null : List.copyOf(accessModes);
    format = format == null ? null : List.copyOf(format);
  }
}
