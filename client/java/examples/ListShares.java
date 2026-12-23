import io.opensharing.client.OpenSharingClient;
import io.opensharing.client.PageRequest;
import java.nio.file.Path;

public final class ListShares {
  public static void main(String[] args) {
    if (args.length != 1) {
      System.err.println("Usage: ListShares <recipient-profile>");
      return;
    }
    try (var client = OpenSharingClient.fromProfile(Path.of(args[0]))) {
      for (var share : client.listShares(PageRequest.builder().maxResults(100).build()).items()) {
        System.out.println(share.name());
      }
    }
  }
}
