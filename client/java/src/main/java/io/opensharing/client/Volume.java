package io.opensharing.client;

public record Volume(
    String name, String share, String schema, String storageLocation, String shareId, String id)
    implements Asset {}
