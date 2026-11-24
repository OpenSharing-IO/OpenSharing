package io.opensharing.asset.volume;

import io.opensharing.asset.SharedAssetResolver;
import io.opensharing.asset.SharedDataObjectEntity;
import io.opensharing.asset.SharedDataObjectStore;
import io.opensharing.asset.share.ProtocolShares;
import io.opensharing.asset.table.TemporaryCredentials;
import io.opensharing.catalog.AssetLocation;
import io.opensharing.catalog.AssetType;
import io.opensharing.catalog.CatalogConnector;
import io.opensharing.catalog.CredentialRequest;
import io.opensharing.catalog.ResolveOptions;
import io.opensharing.catalog.ResolvedAsset;
import io.opensharing.catalog.StorageOperation;
import io.opensharing.exception.CatalogException;
import io.opensharing.http.ApiException;
import io.opensharing.http.ListResponse;
import io.opensharing.http.Pagination;
import io.opensharing.recipient.RecipientPrincipal;
import io.opensharing.share.ShareEntity;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The volumes a recipient reads through the sharing protocol in a share it holds SELECT on.
 * Listing serves them as the share recorded them; getting a volume or its credentials resolves it
 * in the catalog, as the share's owner.
 *
 * <p>Callers pass the share name, schema alias and volume alias normalized.
 */
public class ProtocolVolumes {

  private static final Logger log = LoggerFactory.getLogger(ProtocolVolumes.class);

  private final CatalogConnector catalog;
  private final String serverId;
  private final ProtocolShares protocolShares;
  private final SharedDataObjectStore sharedObjects;

  public ProtocolVolumes(
      CatalogConnector catalog,
      String serverId,
      ProtocolShares protocolShares,
      SharedDataObjectStore sharedObjects) {
    this.catalog = catalog;
    this.serverId = serverId;
    this.protocolShares = protocolShares;
    this.sharedObjects = sharedObjects;
  }

  /** Lists one page of the volumes under one schema alias of the share, by volume alias. */
  public ListResponse<VolumeResponse> list(
      RecipientPrincipal recipient,
      String shareName,
      String schemaAlias,
      Integer maxResults,
      String pageToken) {
    ShareEntity share = protocolShares.requireGranted(recipient, shareName);
    List<SharedDataObjectEntity> schemaObjects =
        sharedObjects.listInSchema(share, AssetType.VOLUME, schemaAlias);
    if (schemaObjects.isEmpty() && !sharedObjects.hasSchema(share, schemaAlias)) {
      throw ApiException.notFound(
          "schema '" + schemaAlias + "' does not exist in share '" + share.getName() + "'");
    }
    return Pagination.protocolPage(maxResults, pageToken, listVolumes(share, schemaObjects));
  }

  /** Lists one page of all the volumes in the share, by schema alias and then volume alias. */
  public ListResponse<VolumeResponse> listAll(
      RecipientPrincipal recipient, String shareName, Integer maxResults, String pageToken) {
    ShareEntity share = protocolShares.requireGranted(recipient, shareName);
    return Pagination.protocolPage(
        maxResults, pageToken, listVolumes(share, sharedObjects.list(share, AssetType.VOLUME)));
  }

  /** Gets one volume of the share by its schema alias and volume alias. */
  public VolumeResponse get(
      RecipientPrincipal recipient, String shareName, String schemaAlias, String volumeAlias) {
    ShareEntity share = protocolShares.requireGranted(recipient, shareName);
    SharedVolume volume = findVolume(share, schemaAlias, volumeAlias);
    return new VolumeResponse(
        volumeAlias,
        schemaAlias,
        share.getName(),
        share.getId().toString(),
        volume.volumeId(),
        storageLocation(volume.catalogVolume()));
  }

  /**
   * Read credentials for one volume of the share, scoped to its storage location. The catalog
   * vends them to the share owner.
   */
  public TemporaryVolumeCredentialsResponse temporaryCredentials(
      RecipientPrincipal recipient, String shareName, String schemaAlias, String volumeAlias) {
    ShareEntity share = protocolShares.requireGranted(recipient, shareName);
    ResolvedAsset catalogVolume = findVolume(share, schemaAlias, volumeAlias).catalogVolume();
    CredentialRequest credentials =
        new CredentialRequest(
            AssetType.VOLUME,
            catalogVolume.fullName(),
            catalogVolume.catalogAssetId(),
            storageLocation(catalogVolume),
            StorageOperation.READ,
            null);
    return TemporaryVolumeCredentialsResponse.from(
        TemporaryCredentials.mint(
            catalog, credentials, SharedAssetResolver.owner(serverId, share)));
  }

  /** The shared volume under {@code schemaAlias} and {@code volumeAlias}. */
  private SharedVolume findVolume(ShareEntity share, String schemaAlias, String volumeAlias) {
    Optional<SharedDataObjectEntity> sharedVolume =
        sharedObjects.findByAlias(share, AssetType.VOLUME, schemaAlias, volumeAlias);
    if (sharedVolume.isPresent()) {
      Optional<ResolvedAsset> catalogVolume =
          SharedAssetResolver.resolveForRecipient(
              catalog, serverId, share, sharedVolume.get(), ResolveOptions.DEFAULT);
      if (catalogVolume.isPresent()) {
        return new SharedVolume(sharedVolume.get().getSourceAssetId(), catalogVolume.get());
      }
    }
    // Recipients see aliases only, so the catalog's own not-found message must not reach them.
    throw ApiException.notFound(
        "volume '"
            + schemaAlias
            + "."
            + volumeAlias
            + "' does not exist in share '"
            + share.getName()
            + "'");
  }

  /** The volume's storage location, which the catalog must report. */
  private static String storageLocation(ResolvedAsset catalogVolume) {
    AssetLocation location = catalogVolume.location();
    String root = location == null ? null : location.storageLocation();
    if (root == null || root.isBlank()) {
      log.error("Catalog volume '{}' has no storage location", catalogVolume.fullName());
      throw new CatalogException("the catalog reported no storage location for the volume");
    }
    return root;
  }

  /** A volume of the share, with the catalog volume it resolved to. */
  private record SharedVolume(String volumeId, ResolvedAsset catalogVolume) {}

  /** The volumes {@code sharedObjects} puts on the listing, by schema alias and volume alias. */
  private static List<VolumeResponse> listVolumes(
      ShareEntity share, List<SharedDataObjectEntity> sharedObjects) {
    // The share recorded everything listed about a volume, so the catalog isn't called; Get
    // Volume resolves it.
    return sharedObjects.stream()
        .map(
            sharedObject ->
                new VolumeResponse(
                    sharedObject.getSharedAsName(),
                    sharedObject.getSharedAsSchema(),
                    share.getName(),
                    share.getId().toString(),
                    sharedObject.getSourceAssetId(),
                    sharedObject.getStorageLocation()))
        .sorted(Comparator.comparing(VolumeResponse::schema).thenComparing(VolumeResponse::name))
        .toList();
  }
}
