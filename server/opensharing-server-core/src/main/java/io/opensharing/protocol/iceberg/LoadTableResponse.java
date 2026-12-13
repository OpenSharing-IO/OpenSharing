package io.opensharing.protocol.iceberg;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.opensharing.asset.table.iceberg.IcebergStorageCredential;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Iceberg REST {@code loadTable}: the table's current metadata, and credentials to read it with
 * when the client asked for them.
 *
 * <pre>{@code
 * {"metadata-location": "<metadata JSON location>", "metadata": {<metadata JSON>},
 *  "config": {"s3.access-key-id": "<key id>", ...},
 *  "storage-credentials": [{"prefix": "<table location>", "config": {...}}]}
 * }</pre>
 *
 * @param config the file IO properties of the table's credentials, for clients that predate {@code
 *     storage-credentials}; null, like {@code storageCredentials}, when none were asked for. See
 *     {@link #legacyConfig}.
 */
public record LoadTableResponse(
    @JsonProperty("metadata-location") String metadataLocation,
    ObjectNode metadata,
    Map<String, String> config,
    @JsonProperty("storage-credentials") List<IcebergStorageCredential> storageCredentials) {
  /**
   * The properties of all {@code credentials}, most specific first, for clients that read only
   * {@code config}. A property two credentials both set, such as S3's single access key, keeps the
   * most specific credential's value. Properties keyed by storage account, such as Azure's {@code
   * adls.sas-token.<account>}, are kept for every account, so such a client also reads the table's
   * files in other accounts.
   */
  public static Map<String, String> legacyConfig(List<IcebergStorageCredential> credentials) {
    Map<String, String> config = new LinkedHashMap<>();
    for (IcebergStorageCredential credential : credentials) {
      credential.config().forEach(config::putIfAbsent);
    }
    return config;
  }

  @Override
  public String toString() {
    return "LoadTableResponse[metadataLocation="
        + metadataLocation
        + ", configKeys="
        + (config == null ? null : new TreeSet<>(config.keySet()))
        + ", credentialPrefixes="
        + (storageCredentials == null
            ? null
            : storageCredentials.stream().map(IcebergStorageCredential::prefix).toList())
        + "]";
  }
}
