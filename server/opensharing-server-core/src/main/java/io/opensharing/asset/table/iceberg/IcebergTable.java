package io.opensharing.asset.table.iceberg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * What a recipient needs to read an Iceberg table: its current metadata, and read credentials for
 * its location when the recipient asked for them.
 *
 * @param metadataLocation where the table's current metadata JSON is
 * @param metadata that metadata JSON, as stored
 * @param credentials read credentials for the table's files, the most specific one covering its
 *     location first; empty when not asked for
 */
public record IcebergTable(
    String metadataLocation, ObjectNode metadata, List<IcebergStorageCredential> credentials) {

  /** The metadata fields whose entries each belong to the snapshot of their {@code snapshot-id}. */
  private static final List<String> PER_SNAPSHOT_FIELDS =
      List.of("snapshots", "statistics", "partition-statistics");

  /**
   * This table with metadata that lists only the snapshots a branch or tag refers to, for a client
   * that loads the others when it needs them. The other snapshots are left out as Iceberg's {@code
   * TableMetadata.Builder.suppressHistoricalSnapshots} leaves them out: with their statistics
   * files, and with the snapshot log and everything else kept as stored. Metadata whose {@code
   * refs} is not an object is malformed, and is kept whole.
   */
  public IcebergTable withReferencedSnapshotsOnly() {
    JsonNode refs = metadata.get("refs");
    if (refs != null && !refs.isObject()) {
      return this;
    }
    Set<Long> referenced = new HashSet<>();
    // The main branch is always at the current snapshot, whether or not refs names it: metadata
    // written before branches and tags has no refs.
    Long current = longOrNull(metadata.get("current-snapshot-id"));
    if (current != null && current != -1) {
      referenced.add(current);
    }
    if (refs != null) {
      for (JsonNode ref : refs) {
        Long snapshotId = longOrNull(ref.get("snapshot-id"));
        if (snapshotId != null) {
          referenced.add(snapshotId);
        }
      }
    }
    Set<Long> historical = new HashSet<>();
    if (metadata.get("snapshots") instanceof ArrayNode snapshots) {
      for (JsonNode snapshot : snapshots) {
        Long snapshotId = longOrNull(snapshot.get("snapshot-id"));
        if (snapshotId != null && !referenced.contains(snapshotId)) {
          historical.add(snapshotId);
        }
      }
    }
    if (historical.isEmpty()) {
      return this;
    }
    // The stored metadata is not changed: the copy shares its fields and replaces three of them.
    ObjectNode trimmed = metadata.objectNode();
    trimmed.setAll(metadata);
    for (String field : PER_SNAPSHOT_FIELDS) {
      if (metadata.get(field) instanceof ArrayNode entries) {
        ArrayNode kept = trimmed.putArray(field);
        for (JsonNode entry : entries) {
          Long snapshotId = longOrNull(entry.get("snapshot-id"));
          if (snapshotId == null || !historical.contains(snapshotId)) {
            kept.add(entry);
          }
        }
      }
    }
    return new IcebergTable(metadataLocation, trimmed, credentials);
  }

  /** {@code node} as a long, or null when it is absent or not a whole number that fits one. */
  private static Long longOrNull(JsonNode node) {
    return node != null && node.isIntegralNumber() && node.canConvertToLong()
        ? node.longValue()
        : null;
  }

  @Override
  public String toString() {
    return "IcebergTable[metadataLocation="
        + metadataLocation
        + ", credentials="
        + credentials
        + "]";
  }
}
