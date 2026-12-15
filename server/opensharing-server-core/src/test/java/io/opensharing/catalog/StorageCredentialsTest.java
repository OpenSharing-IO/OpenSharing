package io.opensharing.catalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.opensharing.exception.CatalogException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StorageCredentialsTest {

  @Test
  void toStringListsKeysButNotSecrets() {
    StorageCredentials credentials =
        new StorageCredentials(
            "s3://bucket/table/",
            CloudProvider.AWS,
            Map.of(
                StorageCredentials.SECRET_ACCESS_KEY, "secret",
                StorageCredentials.ACCESS_KEY_ID, "key-id"),
            Instant.parse("2026-01-01T00:00:00Z"));

    assertEquals(
        "StorageCredentials[prefix=s3://bucket/table/, provider=AWS,"
            + " credentials=[accessKeyId, secretAccessKey], expiration=2026-01-01T00:00:00Z]",
        credentials.toString());
  }

  @Test
  void readsABlankEndpointAsAwsS3() {
    assertNull(aws(Map.of(StorageCredentials.ENDPOINT, " ")).endpoint());
    assertNull(aws(Map.of()).endpoint());
  }

  @Test
  void readsTheAddressingStyleStrictly() {
    assertTrue(aws(Map.of(StorageCredentials.PATH_STYLE_ACCESS, "true")).pathStyleAccess());
    assertFalse(aws(Map.of(StorageCredentials.PATH_STYLE_ACCESS, "false")).pathStyleAccess());
    for (String value : List.of("yes", "1", "TRUE", "")) {
      StorageCredentials credentials = aws(Map.of(StorageCredentials.PATH_STYLE_ACCESS, value));
      assertThrows(CatalogException.class, credentials::pathStyleAccess, value);
    }
    assertThrows(CatalogException.class, aws(Map.of())::pathStyleAccess);
  }

  private static StorageCredentials aws(Map<String, String> values) {
    return new StorageCredentials(
        "s3://bucket/table/", CloudProvider.AWS, values, Instant.parse("2026-01-01T00:00:00Z"));
  }
}
