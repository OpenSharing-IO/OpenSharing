package io.opensharing.asset.table.iceberg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class IcebergTableTest {

  /** A snapshot id as Iceberg assigns them, beyond what an int or a double holds exactly. */
  private static final long MAIN = 6900345678912345678L;

  @Test
  void keepsOnlyTheSnapshotsABranchOrTagRefersTo() throws Exception {
    // The main branch is at the last snapshot and a tag at the first; nothing refers to snapshot 2.
    ObjectNode metadata =
        metadata(
            """
            {"location": "s3://bucket/t/", "current-snapshot-id": %d,
             "refs": {"main": {"snapshot-id": %d, "type": "branch"},
                      "audited": {"snapshot-id": 1, "type": "tag"}},
             "snapshots": [{"snapshot-id": 1}, {"snapshot-id": 2}, {"snapshot-id": %d}],
             "statistics": [{"snapshot-id": 1, "statistics-path": "s3://bucket/t/1.stats"},
                            {"snapshot-id": 2, "statistics-path": "s3://bucket/t/2.stats"}],
             "partition-statistics": [{"snapshot-id": 2}, {"snapshot-id": %d}],
             "snapshot-log": [{"snapshot-id": 1}, {"snapshot-id": 2}, {"snapshot-id": %d}]}
            """
                .formatted(MAIN, MAIN, MAIN, MAIN, MAIN));
    List<IcebergStorageCredential> credentials =
        List.of(new IcebergStorageCredential("s3://bucket/t/", Map.of()));
    IcebergTable table = new IcebergTable("s3://bucket/t/v3.json", metadata, credentials);

    IcebergTable trimmed = table.withReferencedSnapshotsOnly();

    // Snapshot 2 is left out, with its statistics files.
    assertEquals(List.of(1L, MAIN), snapshotIds(trimmed.metadata(), "snapshots"));
    assertEquals(List.of(1L), snapshotIds(trimmed.metadata(), "statistics"));
    assertEquals(List.of(MAIN), snapshotIds(trimmed.metadata(), "partition-statistics"));
    // The snapshot log still names it, and everything else is as stored, in the stored order.
    assertEquals(List.of(1L, 2L, MAIN), snapshotIds(trimmed.metadata(), "snapshot-log"));
    assertEquals(metadata.get("refs"), trimmed.metadata().get("refs"));
    assertEquals("s3://bucket/t/", trimmed.metadata().path("location").asText());
    assertEquals(fieldNames(metadata), fieldNames(trimmed.metadata()));
    // The table is otherwise the same, and the one it was made from still lists every snapshot.
    assertEquals("s3://bucket/t/v3.json", trimmed.metadataLocation());
    assertEquals(credentials, trimmed.credentials());
    assertEquals(List.of(1L, 2L, MAIN), snapshotIds(table.metadata(), "snapshots"));
    assertEquals(List.of(1L, 2L), snapshotIds(table.metadata(), "statistics"));
  }

  /** The Iceberg spec has the main branch at the current snapshot even when refs is absent. */
  @Test
  void keepsTheCurrentSnapshotWhetherOrNotRefsNamesTheMainBranch() throws Exception {
    // No refs, as in metadata written before branches and tags, and refs without a main branch.
    for (String refs : new String[] {"", "\"refs\": {\"audited\": {\"snapshot-id\": 1}},"}) {
      IcebergTable table =
          table(
              "{\"current-snapshot-id\": 3, "
                  + refs
                  + " \"snapshots\": [{\"snapshot-id\": 1}, {\"snapshot-id\": 2},"
                  + " {\"snapshot-id\": 3}]}");
      List<Long> expected = refs.isEmpty() ? List.of(3L) : List.of(1L, 3L);
      assertEquals(
          expected, snapshotIds(table.withReferencedSnapshotsOnly().metadata(), "snapshots"), refs);
    }

    // No refs and no current snapshot: nothing refers to any snapshot.
    for (String none : new String[] {"\"current-snapshot-id\": -1,", ""}) {
      IcebergTable unset = table("{" + none + " \"snapshots\": [{\"snapshot-id\": 1}]}");
      assertEquals(
          List.of(), snapshotIds(unset.withReferencedSnapshotsOnly().metadata(), "snapshots"));
    }
  }

  @Test
  void returnsTheTableItselfWhenNoSnapshotIsLeftOut() throws Exception {
    // A table whose every snapshot a branch or tag refers to.
    IcebergTable referenced =
        table(
            """
            {"current-snapshot-id": 2,
             "refs": {"main": {"snapshot-id": 2, "type": "branch"},
                      "audited": {"snapshot-id": 1, "type": "tag"}},
             "snapshots": [{"snapshot-id": 1}, {"snapshot-id": 2}]}
            """);
    assertSame(referenced, referenced.withReferencedSnapshotsOnly());

    // A table that has no snapshot yet, with and without a snapshots field.
    for (String empty :
        new String[] {
          "{\"current-snapshot-id\": -1, \"refs\": {}, \"snapshots\": []}",
          "{\"current-snapshot-id\": -1, \"refs\": {}}"
        }) {
      IcebergTable none = table(empty);
      assertSame(none, none.withReferencedSnapshotsOnly());
    }
  }

  @Test
  void keepsWhatItCannotReadOfMalformedMetadata() throws Exception {
    // Refs that are not an object name no snapshot to keep, so every snapshot stays.
    for (String refs : new String[] {"null", "[]", "\"main\""}) {
      IcebergTable unreadable =
          table("{\"refs\": " + refs + ", \"snapshots\": [{\"snapshot-id\": 1}]}");
      assertSame(unreadable, unreadable.withReferencedSnapshotsOnly());
    }

    // An entry without a snapshot id that is a whole number stays; snapshot 2 is still left out.
    IcebergTable table =
        table(
            """
            {"refs": {"main": {"snapshot-id": 1, "type": "branch"}, "broken": {"type": "tag"}},
             "snapshots": [{"snapshot-id": 1}, {"snapshot-id": "2"}, {"snapshot-id": 2}, {}]}
            """);
    JsonNode snapshots = table.withReferencedSnapshotsOnly().metadata().path("snapshots");
    assertEquals(3, snapshots.size());
    assertEquals(1L, snapshots.path(0).path("snapshot-id").asLong());
    assertEquals("2", snapshots.path(1).path("snapshot-id").textValue());
    assertEquals(0, snapshots.path(2).size());
  }

  /** A table with the metadata {@code json} and no credentials. */
  private static IcebergTable table(String json) throws Exception {
    return new IcebergTable("s3://bucket/t/v1.json", metadata(json), List.of());
  }

  private static ObjectNode metadata(String json) throws Exception {
    return (ObjectNode) new ObjectMapper().readTree(json);
  }

  /** The snapshot ids of the entries of {@code metadata}'s array {@code field}, in order. */
  private static List<Long> snapshotIds(JsonNode metadata, String field) {
    List<Long> ids = new ArrayList<>();
    metadata.path(field).forEach(entry -> ids.add(entry.path("snapshot-id").asLong()));
    return ids;
  }

  private static List<String> fieldNames(JsonNode metadata) {
    List<String> names = new ArrayList<>();
    metadata.fieldNames().forEachRemaining(names::add);
    return names;
  }
}
