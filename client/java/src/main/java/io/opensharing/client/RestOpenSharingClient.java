package io.opensharing.client;

import io.opensharing.client.internal.ProfileLoader;
import io.opensharing.client.internal.ShareResponses;
import io.opensharing.client.internal.Transport;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

final class RestOpenSharingClient implements OpenSharingClient {
  private final Transport transport;
  private boolean closed;

  RestOpenSharingClient(Transport transport) {
    this.transport = transport;
  }

  static OpenSharingClient fromProfile(Path path, ClientOptions options) {
    Objects.requireNonNull(path, "path must not be null.");
    ClientOptions effective = options == null ? ClientOptions.builder().build() : options;
    return new RestOpenSharingClient(new Transport(ProfileLoader.load(path), effective));
  }

  @Override
  public Page<Share> listShares(PageRequest pageRequest) {
    Objects.requireNonNull(pageRequest, "pageRequest must not be null.");
    Integer size = pageRequest.maxResults();
    if (size != null && size < 0) {
      throw new IllegalArgumentException("maxResults must be between 0 and 2147483647.");
    }
    Map<String, String> query = new LinkedHashMap<>();
    if (size != null) query.put("maxResults", size.toString());
    if (pageRequest.pageToken() != null && !pageRequest.pageToken().isEmpty()) {
      query.put("pageToken", pageRequest.pageToken());
    }
    if (closed) throw new IllegalStateException("OpenSharing client is closed.");
    return transport.get(List.of("shares"), query, ShareResponses::decode);
  }

  @Override
  public void close() {
    closed = true;
    transport.close();
  }
}
