package io.opensharing.share;

import io.opensharing.ObjectNames;
import io.opensharing.Transactions;
import io.opensharing.auth.Ownership;
import io.opensharing.auth.UserContext;
import io.opensharing.http.ApiException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Storage for shares. Names are stored lowercase and looked up case-insensitively. Each public
 * method runs in its own transaction and returns shares with their properties loaded, so callers
 * can read them after it ends.
 */
public class ShareStore {

  private final Transactions tx;

  public ShareStore(Transactions tx) {
    this.tx = tx;
  }

  /**
   * Creates a share owned by {@code author}. {@code name} must already be validated and lowercase.
   * Fails with already-exists when the name is taken.
   */
  public ShareEntity create(
      UserContext author,
      String name,
      String displayName,
      String comment,
      Map<String, String> properties) {
    return tx.inTransaction(
        false,
        em -> {
          if (exists(em, name)) {
            throw ApiException.alreadyExists("share '" + name + "' already exists");
          }
          ShareEntity share = new ShareEntity();
          share.setName(name);
          share.setDisplayName(displayName);
          share.setComment(comment);
          share.setProperties(properties);
          share.setOwnerId(author.userId());
          em.persist(share);
          return share;
        });
  }

  /**
   * Applies the non-null fields to {@code share}, which must be loaded in the caller's transaction,
   * such as by {@link #getOwnedOrThrow(EntityManager, String, UserContext)}. {@code ownerId}, when
   * set, moves the share to a new owner; the caller has already vetted the user.
   */
  void update(
      ShareEntity share,
      String displayName,
      String comment,
      Map<String, String> properties,
      String ownerId) {
    if (displayName != null) {
      share.setDisplayName(displayName);
    }
    if (comment != null) {
      share.setComment(comment);
    }
    if (properties != null) {
      share.setProperties(properties);
    }
    if (ownerId != null) {
      share.setOwnerId(ownerId);
    }
  }

  /** Looks up a share by name in any case. */
  public Optional<ShareEntity> find(String name) {
    return tx.inTransaction(true, em -> find(em, name, LockModeType.NONE));
  }

  /** Like {@link #find}, but fails with not-found when the share does not exist. */
  public ShareEntity getOrThrow(String name) {
    return tx.inTransaction(true, em -> getOrThrow(em, name, LockModeType.NONE));
  }

  /** Like {@link #getOrThrow}, but also fails unless {@code user} owns the share. */
  public ShareEntity getOwnedOrThrow(String name, UserContext user) {
    return tx.inTransaction(true, em -> checkOwner(getOrThrow(em, name, LockModeType.NONE), user));
  }

  /**
   * Looks up a share by id. A host that embeds OpenSharing and keeps share ids in its own records,
   * such as for authorization, reads the share back through this rather than querying the share
   * tables itself.
   */
  public Optional<ShareEntity> findById(UUID id) {
    return tx.inTransaction(true, em -> Optional.ofNullable(em.find(ShareEntity.class, id)));
  }

  /** Shares of any owner, ordered by name; names are unique, so the order is total. */
  public List<ShareEntity> list(int offset, int limit) {
    return tx.inTransaction(
        true,
        em ->
            em.createQuery("select s from ShareEntity s order by s.name", ShareEntity.class)
                .setFirstResult(offset)
                .setMaxResults(limit)
                .getResultList());
  }

  /** Shares owned by {@code ownerId}, ordered by name. */
  public List<ShareEntity> listOwnedBy(String ownerId, int offset, int limit) {
    return tx.inTransaction(
        true,
        em ->
            em.createQuery(
                    "select s from ShareEntity s where s.ownerId = :ownerId order by s.name",
                    ShareEntity.class)
                .setParameter("ownerId", ownerId)
                .setFirstResult(offset)
                .setMaxResults(limit)
                .getResultList());
  }

  /** Deletes a share, the objects in it and its permissions. Only the owner may delete it. */
  public void delete(String name, UserContext user) {
    tx.inTransaction(
        false,
        em -> {
          ShareEntity share = getOwnedOrThrow(em, name, user);
          em.createQuery("delete from SharedDataObjectEntity o where o.share.id = :shareId")
              .setParameter("shareId", share.getId())
              .executeUpdate();
          em.createQuery("delete from SharePermissionEntity p where p.share.id = :shareId")
              .setParameter("shareId", share.getId())
              .executeUpdate();
          em.remove(share);
          return null;
        });
  }

  private static boolean exists(EntityManager em, String name) {
    return !em.createQuery("select s.id from ShareEntity s where s.name = :name", UUID.class)
        .setParameter("name", name)
        .setMaxResults(1)
        .getResultList()
        .isEmpty();
  }

  private static Optional<ShareEntity> find(EntityManager em, String name, LockModeType lock) {
    Optional<ShareEntity> share =
        em.createQuery("select s from ShareEntity s where s.name = :name", ShareEntity.class)
            .setParameter("name", ObjectNames.normalize(name))
            .setLockMode(lock)
            .getResultStream()
            .findFirst();
    if (lock != LockModeType.NONE) {
      // A host may run several calls in one transaction. The query returns a share that an earlier
      // call read as it was read then, so the share is read again under the lock.
      share.ifPresent(locked -> em.refresh(locked, lock));
    }
    return share;
  }

  private static ShareEntity getOrThrow(EntityManager em, String name, LockModeType lock) {
    return find(em, name, lock)
        .orElseThrow(() -> ApiException.notFound("share '" + name + "' does not exist"));
  }

  /**
   * Like {@link #getOwnedOrThrow(String, UserContext)}, in the caller's transaction. Locks the
   * share's row, so changes to one share run one at a time and each sees what the one before it
   * wrote.
   */
  ShareEntity getOwnedOrThrow(EntityManager em, String name, UserContext user) {
    return checkOwner(getLockedOrThrow(em, name), user);
  }

  /**
   * Like {@link #getOrThrow(String)}, in the caller's transaction with the share's row locked, so
   * changes to one share run one at a time. The caller checks permission.
   */
  ShareEntity getLockedOrThrow(EntityManager em, String name) {
    return getOrThrow(em, name, LockModeType.PESSIMISTIC_WRITE);
  }

  private static ShareEntity checkOwner(ShareEntity share, UserContext user) {
    Ownership.check(user, share.getOwnerId(), "share '" + share.getName() + "'");
    return share;
  }
}
