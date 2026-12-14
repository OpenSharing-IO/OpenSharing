package io.opensharing.asset;

import io.opensharing.auth.AuthContext;
import io.opensharing.auth.UserContext;
import io.opensharing.catalog.Asset;
import io.opensharing.catalog.CatalogConnector;
import io.opensharing.catalog.ResolveOptions;
import io.opensharing.catalog.ResolvedAsset;
import io.opensharing.exception.AssetAccessDeniedException;
import io.opensharing.exception.AssetNotFoundException;
import io.opensharing.share.ShareEntity;
import java.util.Locale;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Resolves the objects a share includes, as long as the catalog still has what was shared. */
public final class SharedAssetResolver {

  private static final Logger log = LoggerFactory.getLogger(SharedAssetResolver.class);

  private SharedAssetResolver() {}

  /**
   * The catalog asset behind {@code sharedObject}, resolved as {@code auth} with {@code options},
   * or empty once the catalog has dropped it or replaced it with another asset of the same name.
   * An object shared without a catalog id is matched by name alone.
   */
  public static Optional<ResolvedAsset> resolve(
      CatalogConnector catalog,
      SharedDataObjectEntity sharedObject,
      ResolveOptions options,
      AuthContext auth) {
    Asset catalogAsset = new Asset(sharedObject.getType(), sharedObject.getFullName());
    ResolvedAsset resolvedAsset;
    try {
      resolvedAsset = catalog.resolveAsset(catalogAsset, options, auth);
    } catch (AssetNotFoundException dropped) {
      return Optional.empty();
    }
    String sharedAssetId = sharedObject.getSourceAssetId();
    return sharedAssetId == null || sharedAssetId.equals(resolvedAsset.catalogAssetId())
        ? Optional.of(resolvedAsset)
        : Optional.empty();
  }

  /**
   * Resolves {@code sharedObject} as the share's owner for a recipient with {@code options}, or
   * logs an error and returns empty once the catalog dropped or replaced it, or no longer lets the
   * owner share it.
   */
  public static Optional<ResolvedAsset> resolveForRecipient(
      CatalogConnector catalog,
      String serverId,
      ShareEntity share,
      SharedDataObjectEntity sharedObject,
      ResolveOptions options) {
    String type = sharedObject.getType().name().toLowerCase(Locale.ROOT);
    Optional<ResolvedAsset> catalogAsset;
    try {
      catalogAsset = resolve(catalog, sharedObject, options, owner(serverId, share));
    } catch (AssetAccessDeniedException denied) {
      log.error(
          "Hiding {} '{}' in share '{}': the catalog no longer lets its owner share {} '{}'",
          type,
          sharedObject.getSharedAs(),
          share.getName(),
          type,
          sharedObject.getFullName());
      return Optional.empty();
    }
    if (catalogAsset.isEmpty()) {
      log.error(
          "Hiding {} '{}' in share '{}': catalog {} '{}' was dropped or replaced since it was"
              + " shared",
          type,
          sharedObject.getSharedAs(),
          share.getName(),
          type,
          sharedObject.getFullName());
    }
    return catalogAsset;
  }

  /** The share's owner, whom every catalog call about the share's objects acts as. */
  public static AuthContext owner(String serverId, ShareEntity share) {
    return new AuthContext(serverId, UserContext.fromUserIdAndName(share.getOwnerId(), null));
  }
}
