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

  /**
   * Returns share metadata; missing or inaccessible shares raise {@link OpenSharingException}
   * preserving the server's HTTP status and error code.
   */
  Share getShare(String share);

  /**
   * Returns one page of schemas. Follow {@link Page#nextPageToken()} even when {@link Page#items()}
   * is empty.
   */
  Page<Schema> listSchemas(String share, PageRequest pageRequest);

  /** Call after all operations finish; do not overlap calls to close. */
  @Override
  void close();
}
