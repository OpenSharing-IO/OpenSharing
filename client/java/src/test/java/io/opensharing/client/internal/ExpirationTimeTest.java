package io.opensharing.client.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ExpirationTimeTest {
  @ParameterizedTest
  @ValueSource(strings = {"1969-12-31T23:59:59.123456Z", "2030-01-01T00:00:00.123456Z"})
  void comparesBeforeAtAndAfterExpiration(String timestamp) {
    Instant instant = Instant.parse(timestamp);
    ExpirationTime expiration = ExpirationTime.fromInstant(instant);
    assertFalse(expiration.isExpiredAt(instant.minusNanos(1)));
    assertTrue(expiration.isExpiredAt(instant));
    assertTrue(expiration.isExpiredAt(instant.plusNanos(1)));
  }

  @Test
  void preservesDigitsBeyondNativeClockPrecision() {
    Instant now = Instant.parse("2030-01-01T00:00:00.123456789Z");
    ExpirationTime expiration =
        new ExpirationTime(now.getEpochSecond(), new BigDecimal("0.123456789000000001"));
    assertFalse(expiration.isExpiredAt(now));
    assertTrue(expiration.isExpiredAt(now.plusNanos(1)));
  }

  @Test
  void equivalentFractionsHaveTheSameValue() {
    assertEquals(
        new ExpirationTime(1, new BigDecimal("0.1")),
        new ExpirationTime(1, new BigDecimal("0.100000000000")));
  }
}
