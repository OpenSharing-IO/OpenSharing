package io.opensharing.client;

import io.opensharing.client.internal.CredentialResponses;
import io.opensharing.client.internal.DiscoveryResponses;
import io.opensharing.client.internal.ProfileLoader;
import io.opensharing.client.internal.Transport;
import io.opensharing.client.volume.VolumeClient;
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
    validateName(share, "share");
    requireOpen();
    return transport.get(List.of("shares", share), Map.of(), DiscoveryResponses::share);
  }

  @Override
  public Page<Schema> listSchemas(String share, PageRequest pageRequest) {
    validateName(share, "share");
    Map<String, String> query = pageQuery(pageRequest);
    requireOpen();
    return transport.get(List.of("shares", share, "schemas"), query, DiscoveryResponses::schemas);
  }

  @Override
  public Page<Asset> listAssets(
      AssetType type, String share, String schema, PageRequest pageRequest) {
    String collection = collection(type);
    validateName(share, "share");
    validateName(schema, "schema");
    Map<String, String> query = pageQuery(pageRequest);
    requireOpen();
    return transport.get(
        List.of("shares", share, "schemas", schema, collection),
        query,
        data -> DiscoveryResponses.assets(type, data));
  }

  @Override
  public Page<Asset> listAllAssets(AssetType type, String share, PageRequest pageRequest) {
    String collection = collection(type);
    validateName(share, "share");
    Map<String, String> query = pageQuery(pageRequest);
    requireOpen();
    return transport.get(
        List.of("shares", share, "all-" + collection),
        query,
        data -> DiscoveryResponses.assets(type, data));
  }

  @Override
  public Asset getAsset(AssetType type, String share, String schema, String name) {
    String collection = collection(type);
    validateName(share, "share");
    validateName(schema, "schema");
    validateName(name, "name");
    requireOpen();
    return transport.get(
        List.of("shares", share, "schemas", schema, collection, name),
        Map.of(),
        data -> DiscoveryResponses.asset(type, data));
  }

  @Override
  public VolumeClient volume(Volume volume) {
    Objects.requireNonNull(volume, "volume must not be null.");
    validateName(volume.share(), "share");
    validateName(volume.schema(), "schema");
    validateName(volume.name(), "name");
    requireOpen();
    var path =
        List.of(
            "shares",
            volume.share(),
            "schemas",
            volume.schema(),
            "volumes",
            volume.name(),
            "temporary-volume-credentials");
    return () -> {
      requireOpen();
      return transport.post(path, CredentialResponses::decode);
    };
  }

  private static String collection(AssetType type) {
    Objects.requireNonNull(type, "type must not be null.");
    return switch (type) {
      case TABLE -> "tables";
      case VOLUME -> "volumes";
    };
  }

  private static void validateName(String value, String argument) {
    Objects.requireNonNull(value, argument + " must not be null.");
    if (value.isEmpty() || value.equals(".") || value.equals("..")) {
      throw new IllegalArgumentException(argument + " must not be empty, '.' or '..'.");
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
