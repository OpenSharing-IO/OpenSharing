package io.opensharing.auth;

import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * End-user identity for a catalog call.
 *
 * <p>A user is known by token or by id, depending on the request. When the user calls OpenSharing
 * directly, the request carries their catalog token; the catalog authenticates it and returns the
 * user's id. OpenSharing keeps only that id, never the token, so later calls made for the same
 * user without them present (such as serving a recipient request) identify the user by id alone.
 *
 * <p>Whether the user is an admin of the catalog is either given or, with {@link #withAdminCheck},
 * checked the first time it is read. Only a transfer of ownership reads it, so a catalog whose
 * check costs calls makes them only for a transfer.
 */
public final class UserContext {

  private final String userId;
  private final String userAuthToken;
  private final String userName;

  /** The admin flag as given, or null when {@link #adminCheck} works it out. */
  private final Boolean givenAdmin;

  private final BooleanSupplier adminCheck;

  /** What {@link #adminCheck} answered, once it has. */
  private volatile Boolean checkedAdmin;

  private final Object adminCheckLock = new Object();

  /**
   * @param userId the catalog's durable id for the user
   * @param userAuthToken the user's catalog token, present only while serving that user's own
   *     request
   * @param userName display name
   * @param admin whether the caller is an admin of the catalog, who may transfer the ownership of
   *     any share or recipient. Trusted as given, like {@code userId}: the standalone server takes
   *     it from {@code CatalogConnector#authorize}, and an embedding host sets it from its own
   *     authorization. It is never taken from a request body or stored data
   */
  public UserContext(String userId, String userAuthToken, String userName, boolean admin) {
    this(userId, userAuthToken, userName, admin, null);
  }

  public UserContext(String userId, String userAuthToken, String userName) {
    this(userId, userAuthToken, userName, false);
  }

  private UserContext(
      String userId,
      String userAuthToken,
      String userName,
      Boolean givenAdmin,
      BooleanSupplier adminCheck) {
    this.userId = userId;
    this.userAuthToken = userAuthToken;
    this.userName = userName;
    this.givenAdmin = givenAdmin;
    this.adminCheck = adminCheck;
  }

  public static UserContext fromUserIdAndName(String userId, String userName) {
    return new UserContext(userId, null, userName);
  }

  /**
   * A user whose admin flag {@code adminCheck} works out the first time {@link #admin} is read. Its
   * answer is kept for this user; a check that fails is tried again on the next read. Other reads
   * of the same user wait while it runs, so it should time out on its own. Trusted like the flag
   * {@link #UserContext(String, String, String, boolean)} takes.
   */
  public static UserContext withAdminCheck(
      String userId, String userAuthToken, String userName, BooleanSupplier adminCheck) {
    return new UserContext(
        userId, userAuthToken, userName, null, Objects.requireNonNull(adminCheck, "adminCheck"));
  }

  public String userId() {
    return userId;
  }

  public String userAuthToken() {
    return userAuthToken;
  }

  public String userName() {
    return userName;
  }

  /**
   * Whether the caller is an admin of the catalog, who may transfer the ownership of any share or
   * recipient. For a user made by {@link #withAdminCheck}, the first read runs the check, which
   * may call the catalog and fails as the check does.
   */
  public boolean admin() {
    return givenAdmin != null ? givenAdmin : checkedAdmin();
  }

  private boolean checkedAdmin() {
    Boolean checked = checkedAdmin;
    return checked != null ? checked : checkAdmin();
  }

  private boolean checkAdmin() {
    synchronized (adminCheckLock) {
      if (checkedAdmin == null) {
        checkedAdmin = adminCheck.getAsBoolean();
      }
      return checkedAdmin;
    }
  }

  /** Users are equal when their fields are, and their admin flag is the same value or check. */
  @Override
  public boolean equals(Object o) {
    return o instanceof UserContext other
        && Objects.equals(userId, other.userId)
        && Objects.equals(userAuthToken, other.userAuthToken)
        && Objects.equals(userName, other.userName)
        && Objects.equals(givenAdmin, other.givenAdmin)
        && adminCheck == other.adminCheck;
  }

  @Override
  public int hashCode() {
    return Objects.hash(
        userId, userAuthToken, userName, givenAdmin, System.identityHashCode(adminCheck));
  }

  /**
   * Hides the token, which is a live catalog credential and must never be logged, and never runs
   * the admin check.
   */
  @Override
  public String toString() {
    Boolean admin = givenAdmin != null ? givenAdmin : checkedAdmin;
    return "UserContext[userId="
        + userId
        + ", userAuthToken="
        + (userAuthToken == null ? null : "***")
        + ", userName="
        + userName
        + ", admin="
        + (admin == null ? "unchecked" : admin)
        + "]";
  }
}
