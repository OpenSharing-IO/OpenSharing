package io.opensharing.catalog.polaris;

/** Bodies of the responses a fake Polaris answers with, as Polaris 1.9 writes them. */
final class PolarisResponses {

  static final String TABLE_UUID = "1e8a2f3c-9b4d-4c3e-8f21-6f0d3a7b9c10";
  static final String LOCATION = "s3://bucket/sales/campaigns";
  static final String METADATA_LOCATION = LOCATION + "/metadata/00002-4b1c.metadata.json";
  static final String EXPIRES_AT_MS = "1767225600000";

  private PolarisResponses() {}

  /** A token endpoint's answer. */
  static String token(String accessToken, long expiresInSeconds) {
    return """
           {"access_token": "%s", "token_type": "bearer",
            "issued_token_type": "urn:ietf:params:oauth:token-type:access_token",
            "expires_in": %d}
           """
        .formatted(accessToken, expiresInSeconds);
  }

  /** A table's Iceberg metadata, at {@code location} and with {@code properties}, a JSON object. */
  static String metadata(String location, String uuid, String properties) {
    return """
           {"format-version": 2, "table-uuid": "%s", "location": "%s",
            "last-sequence-number": 1, "last-updated-ms": 1766000000000, "last-column-id": 2,
            "current-schema-id": 0,
            "schemas": [{"type": "struct", "schema-id": 0, "fields": [
              {"id": 1, "name": "id", "required": true, "type": "long"},
              {"id": 2, "name": "budget", "required": false, "type": "decimal(12, 2)"}]}],
            "default-spec-id": 0, "partition-specs": [{"spec-id": 0, "fields": []}],
            "last-partition-id": 999, "default-sort-order-id": 0,
            "sort-orders": [{"order-id": 0, "fields": []}],
            "properties": %s,
            "current-snapshot-id": 3051729675574597004,
            "refs": {"main": {"snapshot-id": 3051729675574597004, "type": "branch"}},
            "snapshots": [{"sequence-number": 1, "snapshot-id": 3051729675574597004,
              "timestamp-ms": 1766000000000, "summary": {"operation": "append"},
              "manifest-list": "%s/metadata/snap-3051729675574597004.avro", "schema-id": 0}],
            "statistics": [], "partition-statistics": [], "snapshot-log": [], "metadata-log": []}
           """
        .formatted(uuid, location, properties, location);
  }

  /** The table's default metadata. */
  static String metadata() {
    return metadata(LOCATION, TABLE_UUID, "{\"owner\": \"alice\"}");
  }

  /** loadTable's answer without credentials. */
  static String loadTable(String metadata) {
    return """
           {"metadata-location": "%s", "metadata": %s, "config": {}}
           """
        .formatted(METADATA_LOCATION, metadata);
  }

  /**
   * loadTable's answer with S3 credentials whose access key id is {@code accessKeyId}: in {@code
   * storage-credentials} for the table's location, and copied into {@code config} with the region.
   */
  static String loadTableWithCredentials(String metadata, String accessKeyId) {
    return """
           {"metadata-location": "%s", "metadata": %s,
            "config": %s,
            "storage-credentials": [{"prefix": "%s", "config": %s}]}
           """
        .formatted(
            METADATA_LOCATION,
            metadata,
            s3Config(accessKeyId, "\"client.region\": \"us-west-2\", "),
            LOCATION,
            s3Config(accessKeyId, ""));
  }

  /** loadCredentials's answer with S3 credentials whose access key id is {@code accessKeyId}. */
  static String loadCredentials(String accessKeyId) {
    return """
           {"storage-credentials": [{"prefix": "%s", "config": %s}]}
           """
        .formatted(LOCATION, s3Config(accessKeyId, ""));
  }

  private static String s3Config(String accessKeyId, String more) {
    return """
           {%s"s3.access-key-id": "%s", "s3.secret-access-key": "secret-of-%s",
            "s3.session-token": "session-of-%s", "s3.session-token-expires-at-ms": "%s"}
           """
        .formatted(more, accessKeyId, accessKeyId, accessKeyId, EXPIRES_AT_MS);
  }
}
