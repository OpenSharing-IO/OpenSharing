package io.opensharing;

import jakarta.persistence.EntityManager;
import java.util.function.Function;

/**
 * Runs store work in one database transaction. Each host supplies its own, backed by its own
 * persistence setup; OpenSharing's entities must be registered with it.
 */
public interface Transactions {

  /**
   * Runs {@code work} in a new transaction and commits it, or rolls it back when {@code work}
   * throws. Entities returned from {@code work} are detached once it returns.
   *
   * <p>A host may instead run {@code work} in the transaction its thread is already in, so that
   * several calls commit together with the host's own records. That transaction must roll back
   * when {@code work} throws, even if the host catches the failure.
   *
   * <p>In a transaction that spans several calls, a query returns an entity that an earlier call
   * read as it was first read. The stores therefore read a share or recipient again once they have
   * locked its row. That read replaces changes the entity manager has not written yet, so a host
   * must leave the flush mode at its default, {@code FlushModeType.AUTO}, which writes them before
   * the query that locks the row.
   */
  <T> T inTransaction(boolean readOnly, Function<EntityManager, T> work);
}
