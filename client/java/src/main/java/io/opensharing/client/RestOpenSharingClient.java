package io.opensharing.client;

import io.opensharing.client.internal.DiscoveryResponses;
import io.opensharing.client.internal.ProfileLoader;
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
    Map<String, String> query = pageQuery(pageRequest);
    requireOpen();
    return transport.get(List.of("shares"), query, DiscoveryResponses::shares);
  }

  @Override
  public Share getShare(String share) {
    validateShare(share);
    requireOpen();
    return transport.get(List.of("shares", share), Map.of(), DiscoveryResponses::share);
  }

  @Override
  public Page<Schema> listSchemas(String share, PageRequest pageRequest) {
    validateShare(share);
    Map<String, String> query = pageQuery(pageRequest);
    requireOpen();
    return transport.get(List.of("shares", share, "schemas"), query, DiscoveryResponses::schemas);
  }

  private static void validateShare(String share) {
    Objects.requireNonNull(share, "share must not be null.");
    if (share.isEmpty() || share.equals(".") || share.equals("..")) {
      throw new IllegalArgumentException("share must not be empty, '.' or '..'.");
    }
  }

  private static Map<String, String> pageQuery(PageRequest pageRequest) {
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
    return query;
  }

  private void requireOpen() {
    if (closed) throw new IllegalStateException("OpenSharing client is closed.");
  }

  @Override
  public void close() {
    closed = true;
    transport.close();
  }
}
