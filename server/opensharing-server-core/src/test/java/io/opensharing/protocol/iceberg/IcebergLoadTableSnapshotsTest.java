package io.opensharing.protocol.iceberg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.server.ServiceRequestContext;
import io.netty.util.AttributeKey;
import io.opensharing.asset.table.iceberg.IcebergStorageCredential;
import io.opensharing.asset.table.iceberg.IcebergTable;
import io.opensharing.asset.table.iceberg.ProtocolIcebergTables;
import io.opensharing.protocol.RecipientTokenDecorator;
import io.opensharing.recipient.RecipientPrincipal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class IcebergLoadTableSnapshotsTest {

  private static final IcebergStorageCredential CREDENTIAL =
      new IcebergStorageCredential(
          "s3://bucket/table/",
          Map.of("s3.access-key-id", "AKIATEST", "s3.secret-access-key", "secret"));

  /** Whether each catalog lookup asked for referenced snapshots only. */
  private final List<Boolean> askedForReferencedOnly = new ArrayList<>();

  @Test
  void asksForEverySnapshotUnlessTheClientAsksForRefs() {
    // Without the parameter, and with all, the table is loaded with every snapshot.
    load(null, null);
    load("all", null);
    // With refs, it is loaded with only the snapshots a branch or tag refers to.
    load("refs", null);
    assertEquals(List.of(false, false, true), askedForReferencedOnly);
  }

  @Test
  void vendsCredentialsWithTheReferencedSnapshotsToo() {
    // The snapshots asked for don't change the credentials vended with them.
    LoadTableResponse refs = load("refs", "vended-credentials");
    assertEquals(List.of(true), askedForReferencedOnly);
    assertEquals(List.of(CREDENTIAL), refs.storageCredentials());
    assertEquals("AKIATEST", refs.config().get("s3.access-key-id"));
  }

  /** The Iceberg REST spec defines only the values all and refs. */
  @Test
  void rejectsAnyOtherValueBeforeCallingTheCatalog() {
    for (String snapshots : new String[] {"", "none", "REFS", "All", "refs,all"}) {
      IcebergException rejected =
          assertThrows(IcebergException.class, () -> load(snapshots, null), snapshots);
      assertEquals(400, rejected.status(), snapshots);
      assertEquals("BadRequestException", rejected.type(), snapshots);
      assertEquals("the snapshots parameter must be 'all' or 'refs'", rejected.getMessage());
    }
    assertEquals(List.of(), askedForReferencedOnly);
  }

  /** loadTable through the real service, for a stubbed catalog lookup. */
  private LoadTableResponse load(String snapshots, String accessDelegation) {
    ProtocolIcebergTables catalog =
        new ProtocolIcebergTables(null, null, null) {
          @Override
          public IcebergTable loadTable(
              RecipientPrincipal recipient,
              String share,
              String schema,
              String table,
              boolean withCredentials,
              boolean referencedSnapshotsOnly) {
            askedForReferencedOnly.add(referencedSnapshotsOnly);
            return new IcebergTable(
                "s3://bucket/table/metadata.json",
                JsonNodeFactory.instance.objectNode(),
                withCredentials ? List.of(CREDENTIAL) : List.of());
          }
        };
    IcebergRestCatalogService service = new IcebergRestCatalogService(null, null, catalog);
    // A request context with the principal authentication normally attaches.
    ServiceRequestContext ctx = ServiceRequestContext.of(HttpRequest.of(HttpMethod.GET, "/"));
    ctx.setAttr(
        AttributeKey.valueOf(RecipientTokenDecorator.class, "recipient"),
        new RecipientPrincipal(UUID.randomUUID()));
    return service.loadTable(ctx, "share", "lake", "trips", snapshots, accessDelegation);
  }
}
