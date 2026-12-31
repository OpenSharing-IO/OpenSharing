import io.opensharing.client.Asset;
import io.opensharing.client.AssetType;
import io.opensharing.client.OpenSharingClient;
import io.opensharing.client.Page;
import io.opensharing.client.PageRequest;
import io.opensharing.client.Schema;
import io.opensharing.client.Share;
import io.opensharing.client.Table;
import io.opensharing.client.TemporaryCredentials;
import io.opensharing.client.Volume;
import io.opensharing.client.volume.VolumeClient;
import java.nio.file.Files;
import java.util.List;

public final class ClientPackagingSmoke {
  public static void main(String[] args) throws Exception {
    FakeClient fake = new FakeClient();
    if (!shareNames(fake).equals(List.of("shared")) || !fake.closed) {
      throw new AssertionError("Client contract must support independent implementations.");
    }
    var profile = Files.createTempFile("opensharing-client-", ".share");
    try {
      Files.writeString(
          profile,
"""
{"shareCredentialsVersion":1,"endpoint":"http://127.0.0.1:1","bearerToken":"TEST_ONLY_TOKEN"}
""");
      OpenSharingClient.fromProfile(profile).close();
    } finally {
      Files.delete(profile);
    }
  }

  private static List<String> shareNames(OpenSharingClient client) {
    try (client) {
      Share share = client.getShare("shared");
      var schemas = client.listSchemas(share.name(), PageRequest.builder().build());
      if (!schemas.items().equals(List.of(new Schema("raw", "shared")))) {
        throw new AssertionError("Navigation must support independent client implementations.");
      }
      if (!(client.getAsset(AssetType.TABLE, "shared", "raw", "orders") instanceof Table)
          || !(client
                  .listAssets(AssetType.VOLUME, "shared", "raw", PageRequest.builder().build())
                  .items()
                  .get(0)
              instanceof Volume)
          || client
                  .listAllAssets(AssetType.TABLE, "shared", PageRequest.builder().build())
                  .items()
                  .size()
              != 1) {
        throw new AssertionError("Asset discovery must use the public contract.");
      }
      Volume volume = (Volume) client.getAsset(AssetType.VOLUME, "shared", "raw", "orders");
      if (!client
          .volume(volume)
          .generateTemporaryVolumeCredentials()
          .location()
          .equals(volume.storageLocation())) {
        throw new AssertionError("Volume access must support independent client implementations.");
      }
      return client.listShares(PageRequest.builder().build()).items().stream()
          .map(Share::name)
          .toList();
    }
  }

  private static final class FakeClient implements OpenSharingClient {
    private boolean closed;

    @Override
    public Page<Share> listShares(PageRequest pageRequest) {
      return new Page<>(List.of(new Share("shared", null, null, null, null)), null);
    }

    @Override
    public Share getShare(String share) {
      return new Share(share, null, null, null, null);
    }

    @Override
    public Page<Schema> listSchemas(String share, PageRequest pageRequest) {
      return new Page<>(List.of(new Schema("raw", share)), null);
    }

    @Override
    public Asset getAsset(AssetType type, String share, String schema, String name) {
      return switch (type) {
        case TABLE -> new Table(name, share, schema, null, null, null, null, null, null);
        case VOLUME -> new Volume(name, share, schema, "file:///tmp/shared", null, null);
      };
    }

    @Override
    public Page<Asset> listAssets(
        AssetType type, String share, String schema, PageRequest pageRequest) {
      return new Page<>(List.of(getAsset(type, share, schema, "orders")), null);
    }

    @Override
    public Page<Asset> listAllAssets(AssetType type, String share, PageRequest pageRequest) {
      return listAssets(type, share, "raw", pageRequest);
    }

    @Override
    public VolumeClient volume(Volume volume) {
      return () ->
          new TemporaryCredentials(
              volume.storageLocation(),
              null,
              new TemporaryCredentials.AzureUserDelegationSas("TEST_SECRET_SAS"),
              null,
              null,
              0);
    }

    @Override
    public void close() {
      closed = true;
    }
  }
}
