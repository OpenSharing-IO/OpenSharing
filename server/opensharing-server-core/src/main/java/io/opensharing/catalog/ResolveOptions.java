package io.opensharing.catalog;

/**
 * Options for {@link CatalogConnector#resolveAsset}.
 *
 * @param readCredentials whether to include read credentials for an Iceberg table's storage
 *     location in its {@link TableProperties}
 * @param referencedSnapshotsOnly whether an Iceberg table's metadata needs to list only the
 *     snapshots a branch or tag refers to. A catalog that can produce that metadata for less than
 *     the whole of it may return it; any other returns the metadata whole, as without this option
 */
public record ResolveOptions(boolean readCredentials, boolean referencedSnapshotsOnly) {

  /** No read credentials, and metadata that lists every snapshot. */
  public static final ResolveOptions DEFAULT = new ResolveOptions(false, false);

  /** Read credentials for an Iceberg table's storage location. */
  public static final ResolveOptions WITH_READ_CREDENTIALS = new ResolveOptions(true, false);

  /** Options that ask for metadata listing every snapshot. */
  public ResolveOptions(boolean readCredentials) {
    this(readCredentials, false);
  }
}
