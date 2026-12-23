package io.opensharing.client.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class ProfileTest {
  @Test
  void retainsConfigurationWithoutRenderingToken() {
    ExpirationTime expiration =
        ExpirationTime.fromInstant(Instant.parse("2026-12-31T12:00:00.123456Z"));
    Profile profile =
        new Profile(
            1,
            "https://provider.example/open-sharing",
            "TEST_ONLY_TOKEN",
            expiration,
            "https://provider.example/open-sharing/iceberg");
    assertEquals(1, profile.shareCredentialsVersion());
    assertEquals("https://provider.example/open-sharing", profile.endpoint());
    assertEquals("TEST_ONLY_TOKEN", profile.bearerToken());
    assertEquals(expiration, profile.expirationTime());
    assertEquals(profile.endpoint() + "/iceberg", profile.icebergEndpoint());
    assertFalse(profile.toString().contains("TEST_ONLY_TOKEN"));
  }

  @Test
  void profilesRetainIndependentState() {
    Profile first = new Profile(1, "https://first.example", "FIRST_TOKEN", null, null);
    Profile second = new Profile(1, "https://second.example", "SECOND_TOKEN", null, null);
    assertEquals("https://first.example", first.endpoint());
    assertEquals("FIRST_TOKEN", first.bearerToken());
    assertEquals("https://second.example", second.endpoint());
    assertEquals("SECOND_TOKEN", second.bearerToken());
    assertNull(first.expirationTime());
    assertNull(first.icebergEndpoint());
  }
}
