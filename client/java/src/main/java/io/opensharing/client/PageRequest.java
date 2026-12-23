package io.opensharing.client;

public record PageRequest(Integer maxResults, String pageToken) {
  public static Builder builder() {
    return new Builder();
  }

  public static final class Builder {
    private Integer maxResults;
    private String pageToken;

    private Builder() {}

    public Builder maxResults(Integer value) {
      maxResults = value;
      return this;
    }

    public Builder pageToken(String value) {
      pageToken = value;
      return this;
    }

    public PageRequest build() {
      return new PageRequest(maxResults, pageToken);
    }
  }
}
