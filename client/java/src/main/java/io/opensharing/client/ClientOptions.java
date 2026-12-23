package io.opensharing.client;

/** Per-attempt connect and read inactivity limits, in seconds. */
public record ClientOptions(int connectTimeoutSeconds, int readTimeoutSeconds) {
  public ClientOptions {
    validateTimeout("connectTimeoutSeconds", connectTimeoutSeconds);
    validateTimeout("readTimeoutSeconds", readTimeoutSeconds);
  }

  private static void validateTimeout(String field, int value) {
    if (value < 1 || value > 2147483) {
      throw new OpenSharingException(
          "INVALID_ARGUMENT",
          field + " must be an integer between 1 and 2147483.",
          field,
          null,
          null);
    }
  }

  public static Builder builder() {
    return new Builder();
  }

  public static final class Builder {
    private int connectTimeoutSeconds = 10;
    private int readTimeoutSeconds = 120;

    private Builder() {}

    public Builder connectTimeoutSeconds(int value) {
      connectTimeoutSeconds = value;
      return this;
    }

    public Builder readTimeoutSeconds(int value) {
      readTimeoutSeconds = value;
      return this;
    }

    public ClientOptions build() {
      return new ClientOptions(connectTimeoutSeconds, readTimeoutSeconds);
    }
  }
}
