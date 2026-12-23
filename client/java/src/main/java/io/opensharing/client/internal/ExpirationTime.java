package io.opensharing.client.internal;

import java.math.BigDecimal;
import java.time.Instant;

public record ExpirationTime(long epochSecond, BigDecimal fraction) {
  public ExpirationTime {
    fraction = fraction.stripTrailingZeros();
  }

  public static ExpirationTime fromInstant(Instant instant) {
    return new ExpirationTime(instant.getEpochSecond(), BigDecimal.valueOf(instant.getNano(), 9));
  }

  public boolean isExpiredAt(Instant now) {
    int seconds = Long.compare(now.getEpochSecond(), epochSecond);
    return seconds > 0
        || (seconds == 0 && BigDecimal.valueOf(now.getNano(), 9).compareTo(fraction) >= 0);
  }
}
