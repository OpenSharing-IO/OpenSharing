import io.opensharing.client.OpenSharingClient;
import java.nio.file.Files;

public final class ClientPackagingSmoke {
  public static void main(String[] args) throws Exception {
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
}
