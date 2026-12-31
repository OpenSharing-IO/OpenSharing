package io.opensharing.client;

import io.opensharing.client.volume.VolumeClient;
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

  /**
   * Returns one page in the schema, with concrete asset types matching {@code type}.
   * Follow {@link Page#nextPageToken()} even when {@link Page#items()} is empty.
   */
  Page<Asset> listAssets(AssetType type, String share, String schema, PageRequest pageRequest);

  /**
   * Returns one page across schemas in the share, with concrete asset types matching {@code type}.
   * Follow {@link Page#nextPageToken()} even when {@link Page#items()} is empty.
   */
  Page<Asset> listAllAssets(AssetType type, String share, PageRequest pageRequest);

  /**
   * Returns a {@link Table} or {@link Volume}, as selected by {@code type}.
   * Missing or inaccessible assets raise {@link OpenSharingException} with server status and code.
   */
  Asset getAsset(AssetType type, String share, String schema, String name);

  /**
   * Returns a facade without HTTP; rejects null, empty, "." and ".." share/schema/name values.
   * The facade shares this client's transport/lifecycle; closed clients raise {@link IllegalStateException}.
   */
  VolumeClient volume(Volume volume);

  /** Call after all operations finish; do not overlap calls to close. */
  @Override
  void close();
}
