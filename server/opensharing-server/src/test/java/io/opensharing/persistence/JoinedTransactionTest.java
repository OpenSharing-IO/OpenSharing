package io.opensharing.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.opensharing.Transactions;
import io.opensharing.auth.UserContext;
import io.opensharing.catalog.CatalogConnector;
import io.opensharing.http.ApiException;
import io.opensharing.http.ErrorCodes;
import io.opensharing.recipient.AuthenticationType;
import io.opensharing.recipient.RecipientEntity;
import io.opensharing.recipient.RecipientStore;
import io.opensharing.recipient.UpdateRecipientRequest;
import io.opensharing.runtime.OpenSharing;
import io.opensharing.share.ShareEntity;
import io.opensharing.share.ShareStore;
import io.opensharing.share.UpdateShareRequest;
import jakarta.persistence.EntityManager;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.function.Function;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * A host can run several calls in one transaction, to commit them together with records of its
 * own. A change to a share or recipient then locks the row after an earlier call of that
 * transaction read it, and another request may have changed the row in between. The change goes by
 * the row as it is under the lock.
 */
class JoinedTransactionTest {

  private static final UserContext ADMIN = new UserContext("root-id", null, "Root", true);
  private static final UserContext ALICE = UserContext.fromUserIdAndName("alice-id", "Alice");

  private static JpaTransactions jpa;
  private static JoiningTransactions tx;
  private static ShareStore shares;
  private static RecipientStore recipients;
  private static OpenSharing openSharing;

  @BeforeAll
  static void openStore() {
    jpa = new JpaTransactions(OpenSharing.entities());
    tx = new JoiningTransactions(jpa);
    shares = new ShareStore(tx);
    recipients = new RecipientStore(tx);
    // An update that adds no object asks the catalog nothing.
    CatalogConnector unused =
        (CatalogConnector)
            Proxy.newProxyInstance(
                CatalogConnector.class.getClassLoader(),
                new Class<?>[] {CatalogConnector.class},
                (proxy, method, args) -> {
                  throw new AssertionError("unexpected catalog call: " + method.getName());
                });
    openSharing =
        OpenSharing.builder()
            .catalog(unused)
            .transactions(tx)
            .publicUrl("https://sharing.example.com")
            .build();
  }

  @AfterAll
  static void closeStore() {
    jpa.close();
  }

  @Test
  void transferGivesAShareBackToTheOwnerItFirstRead() {
    shares.create(ALICE, "handed-back", null, null, null);

    // Before the transfer back to alice locks the row, another request gives the share to bob.
    tx.beforeTheLock(() -> change("ShareEntity", "handed-back", "bob-id", "theirs"));
    tx.inTransaction(
        false, em -> openSharing.shares().update(ADMIN, "handed-back", transferShare("alice-id")));

    ShareEntity share = shares.getOrThrow("handed-back");
    assertEquals("alice-id", share.getOwnerId());
    assertEquals("theirs", share.getComment());
  }

  @Test
  void transferKeepsWhatAnotherRequestWroteToTheShare() {
    shares.create(ALICE, "commented", null, null, null);

    tx.beforeTheLock(() -> change("ShareEntity", "commented", "bob-id", "theirs"));
    tx.inTransaction(
        false, em -> openSharing.shares().update(ADMIN, "commented", transferShare("carol-id")));

    ShareEntity share = shares.getOrThrow("commented");
    assertEquals("carol-id", share.getOwnerId());
    assertEquals("theirs", share.getComment());
  }

  @Test
  void updateIsRefusedOnceTheShareHasChangedHands() {
    shares.create(ALICE, "lost", null, null, null);

    // Alice owns the share when her update reads it, and no longer when it locks the row.
    tx.beforeTheLock(() -> change("ShareEntity", "lost", "bob-id", null));
    UpdateShareRequest comment = new UpdateShareRequest(null, "mine", null, null, null);
    ApiException refused =
        assertThrows(
            ApiException.class,
            () -> tx.inTransaction(false, em -> openSharing.shares().update(ALICE, "lost", comment)));

    assertEquals(ErrorCodes.PERMISSION_DENIED, refused.getErrorCode());
    ShareEntity share = shares.getOrThrow("lost");
    assertEquals("bob-id", share.getOwnerId());
    assertNull(share.getComment());
  }

  @Test
  void transferGivesARecipientBackToTheOwnerItFirstRead() {
    createRecipient("handed-back");

    tx.beforeTheLock(() -> change("RecipientEntity", "handed-back", "bob-id", "theirs"));
    tx.inTransaction(
        false,
        em ->
            openSharing
                .recipients()
                .update(ADMIN, "handed-back", new UpdateRecipientRequest(null, "alice-id")));

    RecipientEntity recipient = recipients.getOrThrow("handed-back");
    assertEquals("alice-id", recipient.getOwnerId());
    assertEquals("theirs", recipient.getComment());
  }

  @Test
  void updateIsRefusedOnceTheRecipientHasChangedHands() {
    createRecipient("lost");

    tx.beforeTheLock(() -> change("RecipientEntity", "lost", "bob-id", null));
    UpdateRecipientRequest comment = new UpdateRecipientRequest("mine", null);
    ApiException refused =
        assertThrows(
            ApiException.class,
            () ->
                tx.inTransaction(
                    false, em -> openSharing.recipients().update(ALICE, "lost", comment)));

    assertEquals(ErrorCodes.PERMISSION_DENIED, refused.getErrorCode());
    RecipientEntity recipient = recipients.getOrThrow("lost");
    assertEquals("bob-id", recipient.getOwnerId());
    assertNull(recipient.getComment());
  }

  private static UpdateShareRequest transferShare(String ownerId) {
    return new UpdateShareRequest(null, null, null, null, ownerId);
  }

  private static void createRecipient(String name) {
    recipients.create(
        ALICE,
        name,
        null,
        AuthenticationType.TOKEN,
        "activation-code-joined-" + name,
        Instant.now().plusSeconds(60));
  }

  /** Another request's change to a share or recipient, committed in a transaction of its own. */
  private static void change(String entity, String name, String ownerId, String comment) {
    int changed =
        jpa.inTransaction(
            false,
            em ->
                em.createQuery(
                        "update "
                            + entity
                            + " e set e.ownerId = :ownerId, e.comment = :comment"
                            + " where e.name = :name")
                    .setParameter("ownerId", ownerId)
                    .setParameter("comment", comment)
                    .setParameter("name", name)
                    .executeUpdate());
    assertEquals(1, changed);
  }

  /**
   * Runs a call in the transaction its thread is already in, as a host does to commit several
   * calls together, and otherwise in a transaction of its own.
   */
  private static final class JoiningTransactions implements Transactions {

    private final Transactions delegate;
    private final ThreadLocal<EntityManager> joined = new ThreadLocal<>();
    private Runnable beforeTheLock = () -> {};

    private JoiningTransactions(Transactions delegate) {
      this.delegate = delegate;
    }

    /**
     * Runs {@code otherRequest} once, just before the next write that joins a transaction: after
     * the calls before it have read, and before it locks a row.
     */
    private void beforeTheLock(Runnable otherRequest) {
      beforeTheLock = otherRequest;
    }

    @Override
    public <T> T inTransaction(boolean readOnly, Function<EntityManager, T> work) {
      EntityManager outer = joined.get();
      if (outer == null) {
        return delegate.inTransaction(
            readOnly,
            em -> {
              joined.set(em);
              try {
                return work.apply(em);
              } finally {
                joined.remove();
              }
            });
      }
      if (!readOnly) {
        Runnable otherRequest = beforeTheLock;
        beforeTheLock = () -> {};
        otherRequest.run();
      }
      return work.apply(outer);
    }
  }
}
