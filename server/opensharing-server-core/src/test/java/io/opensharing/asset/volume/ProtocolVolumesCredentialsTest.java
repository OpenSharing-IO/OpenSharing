package io.opensharing.asset.volume;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.opensharing.asset.SharedDataObjectEntity;
import io.opensharing.asset.SharedDataObjectStore;
import io.opensharing.asset.share.ProtocolShares;
import io.opensharing.catalog.AssetLocation;
import io.opensharing.catalog.AssetType;
import io.opensharing.catalog.CatalogConnector;
import io.opensharing.catalog.CloudProvider;
import io.opensharing.catalog.ResolvedAsset;
import io.opensharing.catalog.StorageCredentials;
import io.opensharing.exception.CatalogException;
import io.opensharing.recipient.RecipientPrincipal;
import io.opensharing.share.ShareEntity;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ProtocolVolumesCredentialsTest {

  private static final String ROOT = "s3://bucket/vol1/";

  /** The spec keeps volume credentials within the volume's storage location. */
  @Test
  void refusesCredentialsForADirectoryAboveTheVolume() {
    for (String prefix : new String[] {"s3://bucket/", "s3://bucket"}) {
      ProtocolVolumes volumes = volumesVending(credential(prefix));

      assertThrows(
          CatalogException.class,
          () -> volumes.temporaryCredentials(null, "share", "raw", "vol1"),
          prefix);
    }
  }

  @Test
  void returnsTheCredentialsForTheVolumesOwnLocation() {
    // The catalog lists bucket-wide credentials first; the volume's own come after them.
    ProtocolVolumes volumes =
        volumesVending(credential("s3://bucket/"), credential("s3://bucket/vol1"));

    TemporaryVolumeCredentialsResponse vended =
        volumes.temporaryCredentials(null, "share", "raw", "vol1");

    assertEquals("s3://bucket/vol1", vended.location());
    assertEquals("key", vended.awsTempCredentials().accessKeyId());
  }

  /** Volumes whose share holds {@code main.raw.vol1} at {@link #ROOT}, vending {@code vended}. */
  private static ProtocolVolumes volumesVending(StorageCredentials... vended) {
    ShareEntity share = new ShareEntity();
    share.setName("share");
    share.setOwnerId("owner");
    ProtocolShares shares =
        new ProtocolShares(null, null) {
          @Override
          public ShareEntity requireGranted(RecipientPrincipal recipient, String shareName) {
            return share;
          }
        };
    SharedDataObjectEntity shared = new SharedDataObjectEntity();
    shared.setType(AssetType.VOLUME);
    shared.setFullName("main.raw.vol1");
    SharedDataObjectStore objects =
        new SharedDataObjectStore(null) {
          @Override
          public Optional<SharedDataObjectEntity> findByAlias(
              ShareEntity share, AssetType type, String schema, String name) {
            return Optional.of(shared);
          }
        };
    ResolvedAsset volume =
        ResolvedAsset.builder(AssetType.VOLUME, "main.raw.vol1")
            .location(new AssetLocation(ROOT, List.of()))
            .build();
    CatalogConnector catalog =
        (CatalogConnector)
            Proxy.newProxyInstance(
                CatalogConnector.class.getClassLoader(),
                new Class<?>[] {CatalogConnector.class},
                (proxy, method, args) ->
                    switch (method.getName()) {
                      case "resolveAsset" -> volume;
                      case "getStorageCredentials" -> Arrays.asList(vended);
                      default ->
                          throw new AssertionError("unexpected catalog call: " + method.getName());
                    });
    return new ProtocolVolumes(catalog, "server", shares, objects);
  }

  private static StorageCredentials credential(String prefix) {
    return new StorageCredentials(
        prefix,
        CloudProvider.AWS,
        Map.of(
            StorageCredentials.ACCESS_KEY_ID, "key",
            StorageCredentials.SECRET_ACCESS_KEY, "secret",
            StorageCredentials.SESSION_TOKEN, "session"),
        Instant.parse("2026-01-01T00:00:00Z"));
  }
}
