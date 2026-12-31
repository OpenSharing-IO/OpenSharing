package io.opensharing.auth;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.opensharing.http.ApiException;
import io.opensharing.http.ErrorCodes;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class OwnershipTest {

  private static final UserContext ALICE = UserContext.fromUserIdAndName("alice-id", "alice");
  private static final UserContext ADMIN = new UserContext("admin-id", null, "admin", true);

  /** Alice, as a catalog that checks for an admin only when asked; this test never asks. */
  private static final UserContext ALICE_UNCHECKED =
      UserContext.withAdminCheck(
          "alice-id",
          null,
          "alice",
          () -> {
            throw new AssertionError("checked whether alice is an admin");
          });

  @Test
  void passesForTheOwner() {
    assertDoesNotThrow(() -> Ownership.check(ALICE, "alice-id", "share 's'"));
  }

  @Test
  void deniesAnotherUser() {
    ApiException e =
        assertThrows(ApiException.class, () -> Ownership.check(ALICE, "bob-id", "share 's'"));

    assertEquals(403, e.getStatus());
    assertEquals("user 'alice' does not own share 's'", e.getMessage());
  }

  @Test
  void deniesWhenEitherIdIsMissing() {
    UserContext anonymous = UserContext.fromUserIdAndName(null, "anonymous");

    assertThrows(ApiException.class, () -> Ownership.check(ALICE, null, "share 's'"));
    assertThrows(ApiException.class, () -> Ownership.check(anonymous, "alice-id", "share 's'"));
    assertThrows(ApiException.class, () -> Ownership.check(anonymous, null, "share 's'"));
  }

  @Test
  void checksOwnershipWithoutCheckingForAnAdmin() {
    assertDoesNotThrow(() -> Ownership.check(ALICE_UNCHECKED, "alice-id", "share 's'"));
    assertThrows(ApiException.class, () -> Ownership.check(ALICE_UNCHECKED, "bob-id", "share 's'"));
  }

  @Test
  void rejectsATransferWithOtherChangesBeforeCheckingForAnAdmin() {
    ApiException e =
        assertThrows(
            ApiException.class,
            () -> Ownership.checkAdminTransferOwner(ALICE_UNCHECKED, "share 's'", "bob-id", true));

    assertEquals(400, e.getStatus());
  }

  @Test
  void checksForAnAdminOnTransfer() {
    UserContext admin = UserContext.withAdminCheck("admin-id", null, "admin", () -> true);
    UserContext alice = UserContext.withAdminCheck("alice-id", null, "alice", () -> false);

    assertDoesNotThrow(
        () -> Ownership.checkAdminTransferOwner(admin, "share 's'", "bob-id", false));
    ApiException e =
        assertThrows(
            ApiException.class,
            () -> Ownership.checkAdminTransferOwner(alice, "share 's'", "bob-id", false));
    assertEquals(403, e.getStatus());
  }

  @Test
  void deniesATransferWhenTheAdminCheckFailsAndChecksAgainOnTheNext() {
    AtomicInteger checks = new AtomicInteger();
    UserContext admin =
        UserContext.withAdminCheck(
            "admin-id",
            null,
            "admin",
            () -> {
              if (checks.incrementAndGet() == 1) {
                throw new IllegalStateException("the catalog is down");
              }
              return true;
            });

    assertThrows(
        IllegalStateException.class,
        () -> Ownership.checkAdminTransferOwner(admin, "share 's'", "bob-id", false));
    assertDoesNotThrow(
        () -> Ownership.checkAdminTransferOwner(admin, "share 's'", "bob-id", false));
    assertEquals(2, checks.get());
  }

  @Test
  void adminTransferPasses() {
    assertDoesNotThrow(
        () -> Ownership.checkAdminTransferOwner(ADMIN, "share 's'", "bob-id", false));
  }

  @Test
  void transferDeniedForNonAdmin() {
    ApiException e =
        assertThrows(
            ApiException.class,
            () -> Ownership.checkAdminTransferOwner(ALICE, "share 's'", "bob-id", false));

    assertEquals(403, e.getStatus());
    assertEquals(ErrorCodes.PERMISSION_DENIED, e.getErrorCode());
  }

  @Test
  void transferWithOtherChangesRejectedForAdminAndNonAdmin() {
    for (UserContext user : new UserContext[] {ADMIN, ALICE}) {
      ApiException e =
          assertThrows(
              ApiException.class,
              () -> Ownership.checkAdminTransferOwner(user, "share 's'", "bob-id", true));

      assertEquals(400, e.getStatus());
      assertEquals(ErrorCodes.INVALID_PARAMETER_VALUE, e.getErrorCode());
      assertEquals("ownerId must be changed on its own, without other updates", e.getMessage());
    }
  }

  @Test
  void transferToBlankOwnerRejected() {
    for (String newOwnerId : new String[] {null, "", " "}) {
      ApiException e =
          assertThrows(
              ApiException.class,
              () -> Ownership.checkAdminTransferOwner(ADMIN, "share 's'", newOwnerId, false));

      assertEquals(400, e.getStatus());
      assertEquals(ErrorCodes.INVALID_PARAMETER_VALUE, e.getErrorCode());
      assertEquals("ownerId must not be blank", e.getMessage());
    }
  }

  @Test
  void transferToAnOwnerLongerThanTheColumnRejected() {
    String tooLong = "x".repeat(Ownership.MAX_OWNER_ID_LENGTH + 1);
    ApiException e =
        assertThrows(
            ApiException.class,
            () -> Ownership.checkAdminTransferOwner(ADMIN, "share 's'", tooLong, false));

    assertEquals(400, e.getStatus());
    assertEquals(ErrorCodes.INVALID_PARAMETER_VALUE, e.getErrorCode());
    assertEquals("ownerId must not exceed 255 characters", e.getMessage());
  }
}
