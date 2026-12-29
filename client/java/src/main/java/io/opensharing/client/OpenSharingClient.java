package io.opensharing.client;

import java.nio.file.Path;

/** Recipient discovery contract. Construct the REST client with {@link #fromProfile(Path)}. */
public interface OpenSharingClient extends AutoCloseable {
  static OpenSharingClient fromProfile(Path path) {
    return fromProfile(path, null);
  }

  static OpenSharingClient fromProfile(Path path, ClientOptions options) {
    return RestOpenSharingClient.fromProfile(path, options);
  }

  Page<Share> listShares(PageRequest pageRequest);

  Share getShare(String share);

  Page<Schema> listSchemas(String share, PageRequest pageRequest);

  /** Call after all operations finish; do not overlap calls to close. */
  @Override
  void close();
}
