import io.opensharing.client.OpenSharingClient;
import io.opensharing.client.Page;
import io.opensharing.client.PageRequest;
import io.opensharing.client.Share;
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
      try (var client = OpenSharingClient.fromProfile(profile)) {
        client.close();
      }
      for (String excluded :
          new String[] {
            "io.opensharing.OpenSharingServer",
            "org.apache.hadoop.fs.FileSystem",
            "io.netty.channel.Channel"
          }) {
        try {
          Class.forName(excluded);
          throw new AssertionError("Unexpected SDK runtime dependency: " + excluded);
        } catch (ClassNotFoundException expected) {
          // The packaged SDK runs independently of the reference server.
        }
      }
    } finally {
      Files.delete(profile);
    }
  }

  private static List<String> shareNames(OpenSharingClient client) {
    try (client) {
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
    public void close() {
      closed = true;
    }
  }
}
