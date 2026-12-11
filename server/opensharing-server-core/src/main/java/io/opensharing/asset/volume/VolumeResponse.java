package io.opensharing.asset.volume;

/**
 * Protocol volume, as listed under a share schema and as Get Volume returns it:
 *
 * <pre>{@code
 * {"name": "<volume name>", "schema": "<schema name>", "share": "<share name>",
 *  "shareId": "<share id>", "id": "<catalog volume id>", "storageLocation": "<storage location>"}
 * }</pre>
 */
public record VolumeResponse(
    String name, String schema, String share, String shareId, String id, String storageLocation) {}
