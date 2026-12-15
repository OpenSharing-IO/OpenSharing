package io.opensharing.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.opensharing.auth.UserContext;
import io.opensharing.recipient.AuthenticationType;
import io.opensharing.recipient.RecipientEntity;
import io.opensharing.recipient.RecipientStore;
import io.opensharing.runtime.OpenSharing;
import io.opensharing.share.ShareEntity;
import io.opensharing.share.ShareStore;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The share and recipient stores find an entity by its id, for hosts that record ids. */
class StoreFindByIdTest {

  private static final UserContext ALICE = UserContext.fromUserIdAndName("alice", "Alice");

  private static JpaTransactions tx;
  private static ShareStore shares;
  private static RecipientStore recipients;

  @BeforeAll
  static void openStore() {
    tx = new JpaTransactions(OpenSharing.entities());
    shares = new ShareStore(tx);
    recipients = new RecipientStore(tx);
  }

  @AfterAll
  static void closeStore() {
    tx.close();
  }

  @Test
  void findsAShareAndARecipientByTheirIds() {
    ShareEntity share = shares.create(ALICE, "find-by-id", null, null, Map.of("team", "sales"));
    RecipientEntity recipient =
        recipients.create(
            ALICE,
            "find-by-id",
            null,
            AuthenticationType.TOKEN,
            "activation-code-find-by-id",
            Instant.now().plusSeconds(60));

    // The store's transaction has ended by now, so the share's properties must already be loaded.
    ShareEntity found = shares.findById(share.getId()).orElseThrow();
    assertEquals("find-by-id", found.getName());
    assertEquals(Map.of("team", "sales"), found.getProperties());
    assertEquals("find-by-id", recipients.findById(recipient.getId()).orElseThrow().getName());
  }

  @Test
  void findsNothingForAnIdItDoesNotHold() {
    ShareEntity share = shares.create(ALICE, "find-by-id-other", null, null, null);

    assertTrue(shares.findById(UUID.randomUUID()).isEmpty());
    assertTrue(recipients.findById(UUID.randomUUID()).isEmpty());
    // A share's id names no recipient: each store reads only its own table.
    assertTrue(recipients.findById(share.getId()).isEmpty());
  }
}
