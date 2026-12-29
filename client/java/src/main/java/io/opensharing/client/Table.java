package io.opensharing.client;

import java.util.List;

public record Table(
    String name,
    String share,
    String schema,
    String shareId,
    String id,
    String location,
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
