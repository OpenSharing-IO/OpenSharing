package io.opensharing.protocol;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;

/**
 * Iceberg endpoint tests with temporary catalog tables. The catalog contains Delta tables in {@code
 * main.sales} and {@code main.hr}, and Iceberg tables in {@code main.lake}: {@code trips} and
 * {@code vanishing} have metadata files, {@code stations} and {@code unpointed} have no metadata
 * location, {@code astray} points outside its location, and {@code history} has three snapshots.
 */
abstract class LocalIcebergTableSupport extends ProtocolApiSupport {

  static final String TABLE_UUID = "9c12d441-03fe-4693-9a96-a0705ddf69c1";
  static final String TRIPS_METADATA = "trips/metadata/00001-" + TABLE_UUID + ".metadata.json";
  static final String RESPELLED_METADATA = "respelled/metadata/00001.metadata.json";
  static final String VANISHING_METADATA = "vanishing/metadata/00001.metadata.json";
  static final String HISTORY_METADATA = "history/metadata/00003.metadata.json";

  @TempDir static Path tables;

  @BeforeAll
  static void startLocalIcebergServer() {
    write(TRIPS_METADATA, metadata(location("trips")));
    write("elsewhere/metadata/00001.metadata.json", metadata(location("elsewhere")));
    write(RESPELLED_METADATA, metadata(location("respelled")));
    write(VANISHING_METADATA, metadata(location("vanishing")));
    write(HISTORY_METADATA, metadataWithHistory(location("history")));
    Properties properties = new Properties();
    properties.setProperty("catalog.local.file", write("local-catalog.yml", catalog()).toString());
    restartServer(properties);
  }

  /** The storage location of table {@code name}, with a trailing slash. */
  static String location(String name) {
    return file(name + "/");
  }

  /** The URI of the file at {@code relativePath} under the tables directory. */
  static String file(String relativePath) {
    return tables.toUri() + relativePath;
  }

  /** The metadata JSON of an empty format-version 2 table with one long column, {@code id}. */
  static String metadata(String location) {
    return metadata(
        location,
        """
        "last-sequence-number": 0,
        "current-snapshot-id": -1, "refs": {}, "snapshots": [], "snapshot-log": []\
        """);
  }

  /**
   * The metadata JSON of such a table after three appends: its main branch is at snapshot 3, the
   * tag {@code audited} at snapshot 1, and nothing refers to snapshot 2.
   */
  static String metadataWithHistory(String location) {
    return metadata(
        location,
        """
        "last-sequence-number": 3,
        "current-snapshot-id": 3,
        "refs": {"main": {"snapshot-id": 3, "type": "branch"},
                 "audited": {"snapshot-id": 1, "type": "tag"}},
        "snapshots": [%s, %s, %s],
        "snapshot-log": [{"timestamp-ms": 1704067198000, "snapshot-id": 1},
                         {"timestamp-ms": 1704067199000, "snapshot-id": 2},
                         {"timestamp-ms": 1704067200000, "snapshot-id": 3}]\
        """
            .formatted(snapshot(1, location), snapshot(2, location), snapshot(3, location)));
  }

  /** The {@code id}-th append to the table at {@code location}, a second after the one before. */
  private static String snapshot(int id, String location) {
    return """
        {"snapshot-id": %d, "sequence-number": %d, "timestamp-ms": %d,
         "manifest-list": "%smetadata/snap-%d.avro", "summary": {"operation": "append"},
         "schema-id": 0}\
        """
        .formatted(id, id, 1704067197000L + 1000L * id, location, id);
  }

  /** Table metadata with {@code snapshotFields} as its sequence number and snapshot fields. */
  private static String metadata(String location, String snapshotFields) {
    return """
    {"format-version": 2, "table-uuid": "%s", "location": "%s",
     "last-updated-ms": 1704067200000, "last-column-id": 1,
     "current-schema-id": 0,
     "schemas": [{"type": "struct", "schema-id": 0,
                  "fields": [{"id": 1, "name": "id", "required": false, "type": "long"}]}],
     "default-spec-id": 0, "partition-specs": [{"spec-id": 0, "fields": []}],
     "last-partition-id": 999, "default-sort-order-id": 0,
     "sort-orders": [{"order-id": 0, "fields": []}], "properties": {},
     %s,
     "metadata-log": []}
    """
        .formatted(TABLE_UUID, location, snapshotFields);
  }

  private static String catalog() {
    try (InputStream in =
        LocalIcebergTableSupport.class.getResourceAsStream("/local-catalog-iceberg.yml")) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8)
          .replace("${tables}", tables.toUri().toString())
          .replace("${tablesFileUri}", tables.toFile().toURI().toString())
          .replace("${aliceToken}", ALICE);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Path write(String relativePath, String content) {
    Path path = tables.resolve(relativePath);
    try {
      Files.createDirectories(path.getParent());
      return Files.writeString(path, content, StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
